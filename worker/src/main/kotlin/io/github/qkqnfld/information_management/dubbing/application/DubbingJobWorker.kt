package io.github.qkqnfld.information_management.dubbing.application

import io.github.qkqnfld.information_management.common.messaging.MessagePublisher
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
import org.springframework.stereotype.Component

/**
 * 더빙 작업 처리기. 작업을 하나씩 가져와 합성하고 S3에 올린다.
 *
 * 처리는 모두 메시지가 시작시킨다.
 * - onJobMessage: RabbitMQ 큐에서 작업 id를 받으면 그 작업을 처리한다.
 *   새 작업, 다시 시도할 작업, 서버가 멈춰서 되돌아온 작업이 모두 메시지로 온다.
 * - checkStuckJobs: DB를 확인하는 점검이다. 작업을 직접 처리하지 않는다.
 *   기한이 지난 작업을 FAILED로 끝내고, 아직 기한 안인데 멈춘 작업의 id를 큐에 다시 넣는다.
 *   30초마다 DubbingStuckJobScheduler가 이 메서드를 부른다.
 *
 * 메시지를 보내는 일은 보낼 편지함(Outbox)이 맡는다 (메시지 큐 실습 5단계).
 * DubbingJobService가 작업을 저장하거나 되돌릴 때 메시지를 같은 트랜잭션으로 저장한다.
 * 그래서 "작업은 DB에 저장했는데 메시지는 보내지 못한" 경우가 생기지 않는다.
 * 점검은 그 뒤에 생기는 문제의 마지막 안전망으로 남는다.
 *
 * 처리 순서와 트랜잭션:
 * 1. 작업 가져오기 (짧은 트랜잭션 1, DubbingJobService.claim)
 * 2. Typecast 합성 + S3 업로드 (트랜잭션 밖)
 * 3. 결과 기록 (짧은 트랜잭션 2, complete 또는 recordFailure)
 * 2번을 트랜잭션 밖에서 하는 이유: 트랜잭션은 DB 커넥션을 잡고 있다.
 * 수십 초 걸리는 외부 호출 동안 커넥션을 잡으면, 커넥션 풀(기본 10개)이 바닥나 다른 요청이 멈춘다.
 *
 * 한 서버는 한 번에 한 작업만 처리한다 (리스너의 소비자가 1개다).
 * 그래서 Typecast 동시 요청 한도(Lite 5개)를 넘지 않는다.
 */
@Component
class DubbingJobWorker(
    private val dubbingJobService: DubbingJobService,
    private val messagePublisher: MessagePublisher,
    private val ttsClient: TtsClient,
    private val audioStorage: AudioStorage,
) {

    private val log = LoggerFactory.getLogger(DubbingJobWorker::class.java)

    /**
     * 점검: 멈춘 작업을 찾아 정리한다. 작업을 직접 처리하지 않는다.
     * 주기마다 DubbingStuckJobScheduler가 부른다. 테스트는 이 메서드를 직접 부른다.
     *
     * 멈춘 작업을 기한으로 나눠서 다룬다.
     * 1. 기한이 지난 작업: FAILED로 끝낸다 (DubbingJobService.failExpiredJobs). 더는 시도하지 않는다.
     * 2. 아직 기한 안인 작업: 메시지를 다시 보낸다. 받는 쪽이 그 작업을 시작한다.
     * 순서가 중요하다. 먼저 끝내야 기한이 지난 작업의 메시지를 다시 보내지 않는다.
     */
    fun checkStuckJobs() {
        dubbingJobService.failExpiredJobs()
        republishStuckJobs()
    }

    /**
     * 오래 멈춘 작업을 찾아 그 id를 큐에 다시 넣는다.
     *
     * 보낼 편지함을 거치지 않고 브로커로 바로 보낸다. 다시 보내는 일은 DB의 상태를 바꾸지 않는다.
     * 그래서 메시지와 함께 저장할 변경이 없다. 보내지 못해도 다음 점검이 다시 보낸다.
     *
     * "메시지가 사라진 작업"과 "큐에서 차례를 기다리는 작업"은 구분하지 못한다.
     * 큐가 기준 시간보다 오래 밀리면, 이미 메시지가 있는 작업의 id도 한 번 더 넣는다.
     * 그래도 안전하다. 받는 쪽이 DB의 상태를 확인하고, 이미 가져간 작업의 메시지는 버린다.
     */
    private fun republishStuckJobs() {
        val jobIds = dubbingJobService.findStuckJobIds()
        if (jobIds.isEmpty()) return
        log.warn("오래 멈춘 작업의 메시지를 다시 보냄: jobIds={}", jobIds)
        for (jobId in jobIds) {
            try {
                messagePublisher.publish(DubbingQueueConfig.DUBBING_JOB_QUEUE, jobId.toString())
            } catch (e: Exception) {
                // 브로커에 접속할 수 없으면 남은 작업도 실패한다. 이번에는 그만두고 다음 점검에서 다시 보낸다.
                log.warn("메시지를 다시 보내지 못함. 다음 점검에서 다시 시도: jobId={}, cause={}", jobId, e.toString())
                return
            }
        }
    }

    /**
     * 큐에서 메시지(작업 id)를 받아 그 작업을 처리한다.
     * 큐에 메시지가 오면 Spring이 이 메서드를 부른다.
     *
     * 이 메서드가 어떻게 끝나는지에 따라 브로커가 메시지를 다르게 다룬다.
     * - 정상 종료: Spring이 확인 응답(ack)을 보낸다. 브로커가 메시지를 지운다.
     *   합성이 실패한 경우도 정상 종료다. 실패는 DB에 기록했다.
     *   다시 시도할 작업이면 DubbingJobService가 대기 큐로 갈 새 메시지를 보낼 편지함에 넣었다.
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
                // 같은 메시지가 두 번 왔거나, 다른 서버가 처리하는 중이거나, 작업이 삭제된 경우다.
                // 아직 다음 시도 시각이 아닌 경우도 여기로 온다. 그때는 claim이 메시지를 대기 큐로 돌려보냈다.
                log.info("이 메시지로 시작할 작업이 없음: jobId={}", jobId)
                return
            }
            process(task)
        } catch (e: Exception) {
            // 작업은 DB에 남아 있다. 점검이 나중에 그 작업의 메시지를 다시 보낸다.
            throw AmqpRejectAndDontRequeueException("메시지 처리 실패: jobId=$jobId", e)
        }
    }

    /**
     * 가져온 작업 하나를 합성하고 올린 뒤 결과를 기록한다.
     *
     * 같은 작업을 두 실행이 함께 처리할 수 있다 (최소 한 번 실행).
     * 예: 합성하는 동안 브로커와의 연결이 끊겨서, 브로커가 메시지를 다른 서버에 다시 전달했다.
     * 두 실행이 서로의 결과를 망가뜨리지 않게 하는 장치가 둘이다.
     * 1. 결과를 기록할 때 시도 번호를 넘긴다. 작업을 이어받은 실행이 있으면 옛 실행의 기록은 거절된다.
     * 2. 파일 키에 시도 번호를 넣는다. 실행마다 파일이 다르다. 그래서 자기 파일을 지워도 다른 실행의 파일은 남는다.
     */
    private fun process(task: DubbingTask) {
        val audioKey = audioKeyOf(task, task.attempt)
        try {
            val audio = ttsClient.synthesize(task.text, task.voice, task.speed)
            audioStorage.upload(audioKey, audio, AUDIO_CONTENT_TYPE)
            if (dubbingJobService.complete(task.jobId, task.attempt, audioKey)) {
                deleteEarlierAttemptFiles(task)
            } else {
                // 작업이 삭제되었거나, 이미 끝났거나, 다른 실행이 이어받았다. 이 실행이 올린 파일은 쓰이지 않는다.
                deleteUnusedFile(audioKey)
            }
        } catch (e: TtsException) {
            dubbingJobService.recordFailure(
                task.jobId, task.attempt, e.message ?: "TTS 실패", retryable = e.type == TtsErrorType.TEMPORARY,
            )
        } catch (e: Exception) {
            // S3 업로드 실패처럼 예상하지 못한 오류는 일시적인 문제로 보고 재시도한다
            log.error("더빙 작업 처리 실패: jobId={}, attempt={}", task.jobId, task.attempt, e)
            dubbingJobService.recordFailure(
                task.jobId, task.attempt, e.message ?: e.javaClass.simpleName, retryable = true,
            )
        }
    }

    /**
     * 결과 파일의 S3 키. 시도마다 다르다.
     * 키가 같으면 늦게 끝난 실행이 자기 파일을 지울 때 완료된 작업의 파일이 지워진다.
     */
    private fun audioKeyOf(task: DubbingTask, attempt: Int): String {
        return "dubbings/${task.memberId}/${task.jobId}-$attempt.mp3"
    }

    /**
     * 앞의 시도가 남긴 파일을 지운다. 완료한 실행이 부른다.
     *
     * 앞의 시도가 파일을 올린 뒤에 결과를 기록하지 못하고 끝났으면 그 파일이 남는다 (예: 올린 직후에 서버가 멈췄다).
     * 시도마다 키가 달라서 다음 시도가 그 파일을 덮어쓰지 않는다. 그래서 여기서 지운다.
     * 없는 키를 지워도 S3는 오류를 내지 않는다.
     */
    private fun deleteEarlierAttemptFiles(task: DubbingTask) {
        for (attempt in 1 until task.attempt) {
            deleteUnusedFile(audioKeyOf(task, attempt))
        }
    }

    /** 쓰이지 않는 파일을 지운다. 지우지 못해도 작업의 결과는 바뀌지 않는다. 그래서 예외를 밖으로 내지 않는다. */
    private fun deleteUnusedFile(audioKey: String) {
        try {
            audioStorage.delete(audioKey)
        } catch (e: Exception) {
            log.warn("쓰이지 않는 파일을 지우지 못함: audioKey={}, cause={}", audioKey, e.toString())
        }
    }

    companion object {
        private const val AUDIO_CONTENT_TYPE = "audio/mpeg"

        /** 로그에 남기는 메시지 본문의 최대 길이. 잘못된 메시지가 로그를 채우지 않게 한다. */
        private const val MAX_LOGGED_MESSAGE_LENGTH = 50
    }
}
