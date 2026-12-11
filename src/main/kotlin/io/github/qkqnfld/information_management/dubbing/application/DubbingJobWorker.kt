package io.github.qkqnfld.information_management.dubbing.application

import io.github.qkqnfld.information_management.dubbing.infrastructure.AudioStorage
import io.github.qkqnfld.information_management.dubbing.infrastructure.DubbingQueueConfig
import io.github.qkqnfld.information_management.dubbing.infrastructure.TtsClient
import io.github.qkqnfld.information_management.dubbing.infrastructure.TtsErrorType
import io.github.qkqnfld.information_management.dubbing.infrastructure.TtsException
import org.slf4j.LoggerFactory
import org.springframework.amqp.AmqpRejectAndDontRequeueException
import org.springframework.amqp.rabbit.annotation.RabbitListener
import org.springframework.amqp.support.AmqpHeaders
import org.springframework.messaging.handler.annotation.Header
import org.springframework.messaging.handler.annotation.Payload
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * 더빙 작업 처리기. 작업을 하나씩 가져와 합성하고 S3에 올린다.
 *
 * 작업을 시작하는 신호는 두 가지다 (메시지 큐 실습 3단계).
 * - 메시지: RabbitMQ 큐에서 작업 id를 받으면 그 작업을 처리한다 (onJobMessage). 평소의 처리는 모두 이쪽이다.
 *   일시적인 오류로 실패한 작업도 메시지로 다시 온다. 브로커의 대기 큐가 정해진 시간 뒤에 다시 전달한다.
 * - 폴링: 30초마다 DB를 조회한다 (processNext). 메시지가 빠져서 오래 멈춘 작업만 가져온다 (누락 보정).
 * 둘이 같은 작업을 함께 가져가지 못하게 DubbingJobService가 DB의 행 잠금으로 막는다.
 *
 * 처리 순서와 트랜잭션:
 * 1. 작업 가져오기 (짧은 트랜잭션 1, DubbingJobService.claim 또는 claimNext)
 * 2. Typecast 합성 + S3 업로드 (트랜잭션 밖)
 * 3. 결과 기록 (짧은 트랜잭션 2, complete 또는 recordFailure)
 * 2번을 트랜잭션 밖에서 하는 이유: 트랜잭션은 DB 커넥션을 잡고 있다.
 * 수십 초 걸리는 외부 호출 동안 커넥션을 잡으면, 커넥션 풀(기본 10개)이 바닥나 다른 요청이 멈춘다.
 *
 * 메시지 쪽과 폴링 쪽이 각각 한 번에 한 작업만 처리한다.
 * 그래서 동시 합성은 최대 2건이고, Typecast 동시 요청 한도(Lite 5개)를 넘지 않는다.
 */
@Component
class DubbingJobWorker(
    private val dubbingJobService: DubbingJobService,
    private val ttsClient: TtsClient,
    private val audioStorage: AudioStorage,
) {

    private val log = LoggerFactory.getLogger(DubbingJobWorker::class.java)

    /**
     * 메시지가 빠져서 오래 멈춘 작업을 하나 꺼내 처리한다 (누락 보정).
     * fixedDelay: 이전 실행이 끝난 뒤 지정한 시간(기본 30초)이 지나면 다시 실행한다.
     * 테스트는 initial-delay를 길게 잡아 자동 실행을 막고, 이 메서드를 직접 부른다.
     */
    @Scheduled(
        fixedDelayString = "\${dubbing.worker.fixed-delay-ms:30000}",
        initialDelayString = "\${dubbing.worker.initial-delay-ms:5000}",
    )
    fun processNext() {
        val task = dubbingJobService.claimNext() ?: return
        process(task)
    }

    /**
     * 큐에서 메시지(작업 id)를 받아 그 작업을 처리한다.
     * 큐에 메시지가 오면 Spring이 이 메서드를 부른다.
     *
     * 이 메서드가 어떻게 끝나는지에 따라 브로커가 메시지를 다르게 다룬다.
     * - 정상 종료: Spring이 확인 응답(ack)을 보낸다. 브로커가 메시지를 지운다.
     *   합성이 실패한 경우도 정상 종료다. 실패는 DB에 기록했다.
     *   다시 시도할 작업이면 DubbingJobService가 대기 큐에 새 메시지를 넣었다.
     * - AmqpRejectAndDontRequeueException: Spring이 메시지를 거절한다 (큐에 다시 넣지 않는다).
     *   브로커가 그 메시지를 DLQ로 옮긴다. 이 메시지를 처리할 수 없을 때 쓴다 (작업 id가 아닌 본문, DB 장애 등).
     *   다른 예외를 그대로 내보내면 안 된다. 기본 설정에서는 브로커가 메시지를 곧바로 다시 전달한다.
     *   같은 실패가 끝없이 반복된다.
     * - 끝나기 전에 서버가 멈춤: 확인 응답이 없으므로 브로커가 메시지를 큐에 되돌리고 다시 전달한다.
     *   다시 전달하는 메시지에는 redelivered 표시가 붙는다.
     *
     * @param message 메시지 본문. 작업 id를 문자열로 받는다
     * @param redelivered 브로커가 이 메시지를 다시 전달하는 것이면 true. 먼저 받은 쪽이 확인 응답 없이 끊겼다는 뜻이다
     */
    @RabbitListener(queues = [DubbingQueueConfig.DUBBING_JOB_QUEUE])
    fun onJobMessage(
        @Payload message: String,
        @Header(name = AmqpHeaders.REDELIVERED, required = false) redelivered: Boolean?,
    ) {
        val jobId = message.toLongOrNull()
            ?: throw AmqpRejectAndDontRequeueException("작업 id가 아닌 메시지: ${message.take(MAX_LOGGED_MESSAGE_LENGTH)}")
        try {
            val task = dubbingJobService.claim(jobId, redelivered = redelivered == true)
            if (task == null) {
                // 같은 메시지가 두 번 왔거나, 폴링이 먼저 가져갔거나, 작업이 삭제된 경우다
                log.info("처리할 수 없거나 이미 처리한 작업의 메시지를 버림: jobId={}", jobId)
                return
            }
            process(task)
        } catch (e: Exception) {
            // 작업은 DB에 남아 있다. 폴링이 나중에 그 작업을 찾아 처리한다.
            throw AmqpRejectAndDontRequeueException("메시지 처리 실패: jobId=$jobId", e)
        }
    }

    /** 가져온 작업 하나를 합성하고 올린 뒤 결과를 기록한다. 폴링과 메시지 수신이 함께 쓴다. */
    private fun process(task: DubbingTask) {
        try {
            val audio = ttsClient.synthesize(task.text, task.voice, task.speed)
            val audioKey = "dubbings/${task.memberId}/${task.jobId}.mp3"
            audioStorage.upload(audioKey, audio, AUDIO_CONTENT_TYPE)
            if (!dubbingJobService.complete(task.jobId, audioKey)) {
                // 처리하는 사이에 사용자가 작업을 삭제했다 → 방금 올린 파일도 지운다
                audioStorage.delete(audioKey)
            }
        } catch (e: TtsException) {
            dubbingJobService.recordFailure(task.jobId, e.message ?: "TTS 실패", retryable = e.type == TtsErrorType.TEMPORARY)
        } catch (e: Exception) {
            // S3 업로드 실패처럼 예상하지 못한 오류는 일시적인 문제로 보고 재시도한다
            log.error("더빙 작업 처리 실패: jobId={}", task.jobId, e)
            dubbingJobService.recordFailure(task.jobId, e.message ?: e.javaClass.simpleName, retryable = true)
        }
    }

    companion object {
        private const val AUDIO_CONTENT_TYPE = "audio/mpeg"

        /** 로그에 남기는 메시지 본문의 최대 길이. 잘못된 메시지가 로그를 채우지 않게 한다. */
        private const val MAX_LOGGED_MESSAGE_LENGTH = 50
    }
}
