package io.github.qkqnfld.information_management.common.messaging

import io.github.qkqnfld.information_management.common.cleanup.ChunkedDeleter
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.Instant

/**
 * 보낼 편지함 (아웃박스 패턴, 메시지 큐 실습 5단계).
 *
 * 풀려는 문제: DB와 브로커는 한 트랜잭션으로 묶을 수 없다 (이중 쓰기 문제).
 * "변경은 DB에 저장했는데 메시지는 보내지 못한" 경우가 생길 수 있다.
 *
 * 해결: 메시지를 브로커로 바로 보내지 않는다. "보낼 메시지"를 DB의 행으로 저장한다 (add).
 * 이 저장은 도메인의 변경과 같은 트랜잭션에서 한다. 그래서 둘 다 저장되거나, 둘 다 저장되지 않는다.
 * 저장한 메시지는 전달자(OutboxRelay)가 브로커로 보낸다 (publishPending).
 * 보내지 못한 메시지는 간격을 늘려 가며 다시 보낸다. 다른 메시지를 막지 않는다.
 * 보낸 메시지의 행은 보관 기간이 지나면 지운다 (deleteOldPublished).
 *
 * 이 클래스는 여러 도메인의 Service가 함께 쓰는 공용 부품이다 (TokenCipher와 같은 위치).
 * 유스케이스를 가진 Service가 아니다. 그래서 "Service끼리 서로 호출하지 않는다"는 규칙의 대상이 아니다.
 */
@Component
class Outbox(
    private val outboxMessageRepository: OutboxMessageRepository,
    private val messagePublisher: MessagePublisher,
    private val eventPublisher: ApplicationEventPublisher,
    private val chunkedDeleter: ChunkedDeleter,
    @Value("\${outbox.cleanup.retention-days:7}") private val retentionDays: Long,
) {

    private val log = LoggerFactory.getLogger(Outbox::class.java)

    /**
     * 보낼 메시지를 저장한다. 부르는 쪽의 트랜잭션에 참여한다.
     *
     * Propagation.MANDATORY: 이미 진행 중인 트랜잭션이 있어야 한다. 없으면 예외를 낸다.
     * 트랜잭션 없이 부르면 메시지만 따로 저장된다. 그러면 이 패턴을 쓰는 이유가 없어진다. 그 실수를 막는다.
     *
     * 저장한 뒤에 이벤트를 낸다. 트랜잭션이 커밋되면 OutboxRelay가 그 이벤트를 받아 메시지를 바로 보낸다.
     * 트랜잭션이 롤백되면 메시지 행이 사라지고, 이벤트도 전달되지 않는다.
     *
     * @param destination 메시지를 받을 곳. RabbitMQ에서는 큐 이름이다
     * @param payload 메시지 본문
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun add(destination: String, payload: String) {
        outboxMessageRepository.save(OutboxMessage(destination = destination, payload = payload))
        eventPublisher.publishEvent(OutboxMessageAdded)
    }

    /**
     * 보낼 때가 된 메시지를 오래된 것부터 한 묶음 보내고, 메시지마다 결과를 기록한다. OutboxRelay가 부른다.
     *
     * 묶음의 메시지를 한 번에 내보내고 결과를 한꺼번에 받는다 (MessagePublisher.publishAll, 메시지 큐 실습 8단계).
     * 메시지를 하나 보내고 결과를 기다리는 일을 반복하지 않는다. 그래서 행을 잠그고 있는 시간이 짧다.
     *
     * 결과는 메시지마다 따로 기록한다.
     * - 브로커가 큐에 넣은 메시지: 보냄으로 표시한다.
     * - 큐에 넣지 못한 메시지: 다음 시도 시각을 뒤로 미룬다 (OutboxMessage.markFailed). 뒤의 메시지는 그대로 나간다.
     *   그래서 보낼 수 없는 메시지 하나(예: 큐 이름이 틀림)가 다른 메시지를 막지 않는다.
     * - 브로커에 접속할 수 없는 경우: 아무것도 기록하지 않는다. 메시지의 문제가 아니므로 다음 시도 시각도 미루지 않는다.
     *   브로커가 돌아오면 다음 전달에서 모두 나간다.
     *
     * 순서: 넣은 순서대로 내보낸다. 다만 보내지 못한 메시지는 나중에 다시 나가므로 뒤의 메시지보다 늦게 도착한다.
     * 받는 쪽은 메시지가 도착한 순서에 기대지 않는다. 기준은 DB의 상태다 (예: DubbingJobService.claim).
     *
     * 브로커 호출을 트랜잭션 안에서 한다. 메시지 행을 잠근 채로 보내야 다른 서버가 같은 메시지를 보내지 않는다.
     * 더빙 합성(수십 초)과 달리 발행은 짧게 끝난다. 그래서 DB 연결을 오래 쥐지 않는다.
     *
     * 브로커로 보낸 뒤 커밋하기 전에 서버가 멈추면, 표시가 남지 않는다. 그 메시지는 다음에 한 번 더 나간다.
     *
     * @return 보낼 때가 된 메시지가 더 남았을 수 있으면 true
     */
    @Transactional
    fun publishPending(now: Instant = Instant.now()): Boolean {
        val messages = outboxMessageRepository.findDueForUpdate(now, BATCH_SIZE)
        if (messages.isEmpty()) return false

        val results = try {
            messagePublisher.publishAll(messages.map { OutgoingMessage(it.destination, it.payload) })
        } catch (e: Exception) {
            log.warn("브로커로 보내지 못함. 다음 전달에서 다시 시도: count={}, cause={}", messages.size, e.toString())
            return false
        }
        check(results.size == messages.size) { "결과의 수가 메시지의 수와 다릅니다: ${results.size} != ${messages.size}" }

        messages.zip(results).forEach { (message, result) ->
            val failure = result.exceptionOrNull()
            if (failure == null) {
                message.markPublished(now)
            } else {
                message.markFailed(now)
                log.warn(
                    "메시지를 보내지 못함. {} 뒤에 다시 시도: id={}, destination={}, attempts={}, cause={}",
                    message.nextAttemptAt, message.id, message.destination, message.attempts, failure.toString(),
                )
            }
        }
        // 묶음을 가득 채웠으면 더 남았을 수 있다. 보내지 못한 메시지는 다음 시도 시각이 미뤄져서 다시 읽히지 않는다.
        return messages.size == BATCH_SIZE
    }

    /**
     * 보낸 지 보관 기간(outbox.cleanup.retention-days, 기본 7일)이 지난 메시지를 지운다.
     * 정리 배치(OutboxCleanupScheduler, :worker)가 부른다.
     *
     * 전달자는 보낸 행을 지우지 않고 보낸 시각만 기록한다. 그래서 메시지를 보낼 때마다 행이 하나씩 쌓인다.
     * 이 정리가 없으면 테이블이 끝없이 커진다.
     * 보낸 행을 바로 지우지 않고 며칠 보관하는 이유: 문제가 생겼을 때 "그 메시지가 언제 나갔는지"를 확인하기 위해서다.
     *
     * 아직 보내지 않은 메시지는 아무리 오래되어도 지우지 않는다. 그 메시지는 전달자가 보내야 한다.
     * 여러 번 실행해도 결과가 같다. 그래서 두 프로그램이 함께 실행해도 안전하다.
     *
     * 조각으로 나눠서 지운다 (ChunkedDeleter). 조각마다 트랜잭션이 하나다.
     * 이 테이블은 메시지마다 행이 생긴다. 하루치가 한 번에 지워지므로 지울 행이 많다.
     *
     * NOT_SUPPORTED = 이 메서드는 트랜잭션 없이 실행한다. 부르는 쪽에 트랜잭션이 있으면 잠시 멈춰 둔다.
     * 정리가 도는 내내 열려 있는 트랜잭션을 만들지 않는다.
     *
     * @param now 기준 시각. 보낸 시각이 (이 시각 - 보관 기간)보다 앞선 메시지를 지운다. 모든 조각이 같은 기준을 쓴다
     * @return 지운 메시지의 수
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun deleteOldPublished(now: Instant = Instant.now()): Long {
        val before = now.minus(Duration.ofDays(retentionDays))
        return chunkedDeleter.deleteAll("outbox-messages") { limit ->
            outboxMessageRepository.deletePublishedChunk(before, limit)
        }
    }

    companion object {
        /** 한 번에 읽어서 보내는 메시지의 최대 개수. */
        const val BATCH_SIZE = 50
    }
}

/**
 * 보낼 편지함에 메시지가 추가되었음을 알리는 이벤트.
 * 메시지를 저장한 트랜잭션이 커밋된 뒤에 OutboxRelay가 받는다.
 */
object OutboxMessageAdded
