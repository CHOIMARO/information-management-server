package io.github.qkqnfld.information_management.dubbing.application

import io.github.qkqnfld.information_management.dubbing.infrastructure.AudioStorage
import io.github.qkqnfld.information_management.dubbing.infrastructure.DubbingQueueConfig
import io.github.qkqnfld.information_management.dubbing.infrastructure.TtsClient
import io.github.qkqnfld.information_management.dubbing.infrastructure.TtsErrorType
import io.github.qkqnfld.information_management.dubbing.infrastructure.TtsException
import org.slf4j.LoggerFactory
import org.springframework.amqp.rabbit.annotation.RabbitListener
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * 더빙 작업 처리기. PENDING 작업을 하나씩 가져와 합성하고 S3에 올린다.
 *
 * 작업을 시작하는 신호는 두 가지다 (메시지 큐 실습 2단계).
 * - 메시지: RabbitMQ 큐에서 작업 id를 받으면 그 작업을 바로 처리한다 (onJobMessage).
 * - 폴링: 1초마다 DB를 조회한다 (processNext). 재시도할 작업과 처리 도중 멈춘 작업을 맡는다.
 * 둘이 같은 작업을 함께 가져가지 못하게 DubbingJobService가 DB의 행 잠금으로 막는다.
 *
 * 처리 순서와 트랜잭션:
 * 1. 작업 가져오기 (짧은 트랜잭션 1, DubbingJobService.claimNext)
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
     * 처리할 작업을 하나 꺼내 처리한다.
     * fixedDelay: 이전 실행이 끝난 뒤 지정한 시간(기본 1초)이 지나면 다시 실행한다.
     * 테스트는 initial-delay를 길게 잡아 자동 실행을 막고, 이 메서드를 직접 부른다.
     */
    @Scheduled(
        fixedDelayString = "\${dubbing.worker.fixed-delay-ms:1000}",
        initialDelayString = "\${dubbing.worker.initial-delay-ms:5000}",
    )
    fun processNext() {
        val task = dubbingJobService.claimNext() ?: return
        process(task)
    }

    /**
     * 큐에서 메시지(작업 id)를 받아 그 작업을 처리한다 (메시지 큐 실습 2단계).
     * 큐에 메시지가 오면 Spring이 이 메서드를 부른다.
     *
     * 확인 응답(ack): 이 메서드가 정상적으로 끝나면 Spring이 브로커에 "처리했다"고 알린다.
     * 그때 브로커가 메시지를 큐에서 지운다.
     *
     * 예외를 밖으로 내보내지 않는다. 내보내면 브로커가 메시지를 곧바로 다시 전달한다 (기본 설정).
     * 같은 실패가 끝없이 반복될 수 있다. 2단계에서는 로그만 남기고 메시지를 버린다.
     * 작업은 DB에 남아 있으므로 폴링이 나중에 처리한다. 재시도를 브로커에 맡기는 일은 3단계에서 한다.
     *
     * @param message 메시지 본문. 작업 id를 문자열로 받는다
     */
    @RabbitListener(queues = [DubbingQueueConfig.DUBBING_JOB_QUEUE])
    fun onJobMessage(message: String) {
        try {
            val jobId = message.toLongOrNull()
            if (jobId == null) {
                log.warn("작업 id가 아닌 메시지를 버림: {}", message.take(MAX_LOGGED_MESSAGE_LENGTH))
                return
            }
            // 같은 메시지가 두 번 오거나, 폴링이 먼저 가져갔거나, 작업이 삭제된 경우에는 null이다
            val task = dubbingJobService.claim(jobId)
            if (task == null) {
                log.info("이미 처리했거나 없는 작업의 메시지를 버림: jobId={}", jobId)
                return
            }
            process(task)
        } catch (e: Exception) {
            log.error("메시지 처리 실패. 메시지를 버리고 폴링에 맡김: message={}", message.take(MAX_LOGGED_MESSAGE_LENGTH), e)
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
