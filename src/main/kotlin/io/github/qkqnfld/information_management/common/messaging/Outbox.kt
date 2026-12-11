package io.github.qkqnfld.information_management.common.messaging

import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime

/**
 * 보낼 편지함 (아웃박스 패턴, 메시지 큐 실습 5단계).
 *
 * 풀려는 문제: DB와 브로커는 한 트랜잭션으로 묶을 수 없다 (이중 쓰기 문제).
 * "변경은 DB에 저장했는데 메시지는 보내지 못한" 경우가 생길 수 있다.
 *
 * 해결: 메시지를 브로커로 바로 보내지 않는다. "보낼 메시지"를 DB의 행으로 저장한다 (add).
 * 이 저장은 도메인의 변경과 같은 트랜잭션에서 한다. 그래서 둘 다 저장되거나, 둘 다 저장되지 않는다.
 * 저장한 메시지는 전달자(OutboxRelay)가 브로커로 보낸다 (publishPending).
 *
 * 이 클래스는 여러 도메인의 Service가 함께 쓰는 공용 부품이다 (TokenCipher와 같은 위치).
 * 유스케이스를 가진 Service가 아니다. 그래서 "Service끼리 서로 호출하지 않는다"는 규칙의 대상이 아니다.
 */
@Component
class Outbox(
    private val outboxMessageRepository: OutboxMessageRepository,
    private val messagePublisher: MessagePublisher,
    private val eventPublisher: ApplicationEventPublisher,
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
     * 아직 보내지 않은 메시지를 오래된 것부터 한 묶음 보내고, 보낸 메시지에 표시한다. OutboxRelay가 부른다.
     *
     * 브로커 호출을 트랜잭션 안에서 한다. 메시지 행을 잠근 채로 보내야 다른 서버가 같은 메시지를 보내지 않는다.
     * 더빙 합성(수십 초)과 달리 발행은 짧게 끝난다. 그래서 DB 연결을 오래 쥐지 않는다.
     *
     * 보내다가 실패하면 그만둔다. 앞에서 보낸 메시지의 표시는 커밋한다. 실패한 메시지와 그 뒤의 메시지는 남는다.
     * 한 메시지가 계속 실패하면 그 뒤의 메시지도 나가지 못한다. 그런 메시지를 건너뛰는 기능은 아직 없다.
     *
     * 브로커로 보낸 뒤 커밋하기 전에 서버가 멈추면, 표시가 남지 않는다. 그 메시지는 다음에 한 번 더 나간다.
     *
     * @return 보낸 메시지 수. BATCH_SIZE와 같으면 아직 남은 메시지가 있을 수 있다
     */
    @Transactional
    fun publishPending(now: LocalDateTime = LocalDateTime.now()): Int {
        val messages = outboxMessageRepository.findUnpublishedForUpdate(BATCH_SIZE)
        var published = 0
        for (message in messages) {
            try {
                messagePublisher.publish(message.destination, message.payload)
            } catch (e: Exception) {
                // 브로커에 접속할 수 없으면 남은 메시지도 실패한다
                log.warn(
                    "메시지를 보내지 못함. 다음 전달에서 다시 시도: id={}, destination={}, cause={}",
                    message.id, message.destination, e.toString(),
                )
                break
            }
            message.markPublished(now)
            published++
        }
        return published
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
