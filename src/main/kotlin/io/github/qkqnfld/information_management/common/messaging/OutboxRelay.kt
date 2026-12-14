package io.github.qkqnfld.information_management.common.messaging

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.task.TaskExecutor
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener

/**
 * 보낼 편지함의 전달자. 저장된 메시지를 브로커로 보낸다.
 *
 * 메시지를 보내는 계기는 두 가지다.
 * - 커밋 직후(onMessageAdded): 메시지를 저장한 트랜잭션이 커밋되면 바로 보낸다. 평소에는 이 길로 나간다.
 * - 주기 실행(relay): 바로 보내지 못한 메시지를 다시 보낸다.
 *   브로커가 꺼져 있었거나, 커밋 직후에 서버가 멈췄거나, 브로커가 그 메시지를 큐에 넣지 못한 경우다.
 *
 * 서버가 여러 대여도 같은 메시지를 함께 보내지 않는다. 메시지를 읽을 때 행을 잠근다 (for update skip locked).
 *
 * 전달 보장은 "최소 한 번"이다. 드물게 같은 메시지가 두 번 나간다 (Outbox.publishPending 참고).
 * 그래서 받는 쪽은 같은 메시지를 두 번 받아도 한 번만 처리해야 한다 (예: DubbingJobService.claim).
 */
@Component
class OutboxRelay(
    private val outbox: Outbox,
    // Spring Boot가 기본으로 만들어 주는 범용 스레드 풀이다
    @Qualifier("applicationTaskExecutor") private val taskExecutor: TaskExecutor,
    @Value("\${outbox.relay.immediate:true}") private val immediate: Boolean,
) {

    private val log = LoggerFactory.getLogger(OutboxRelay::class.java)

    /**
     * 보낼 때가 된 메시지를 모두 보낸다.
     * fixedDelay: 이전 실행이 끝난 뒤 지정한 시간(기본 10초)이 지나면 다시 실행한다.
     * 테스트는 initial-delay를 길게 잡아 자동 실행을 막고, 필요할 때 이 메서드를 직접 부른다.
     */
    @Scheduled(
        fixedDelayString = "\${outbox.relay.fixed-delay-ms:10000}",
        initialDelayString = "\${outbox.relay.initial-delay-ms:5000}",
    )
    fun relay() {
        try {
            // 한 묶음을 가득 채웠으면 메시지가 더 남았을 수 있다. 남은 것이 없을 때까지 반복한다.
            while (outbox.publishPending()) {
                // 반복 조건이 일을 한다
            }
        } catch (e: Exception) {
            // DB 장애 등. 메시지는 DB에 남아 있으므로 다음 실행에서 다시 보낸다.
            log.warn("보낼 편지함을 전달하지 못함. 다음 실행에서 다시 시도: cause={}", e.toString())
        }
    }

    /**
     * 메시지를 저장한 트랜잭션이 커밋되면 바로 전달을 시작한다.
     *
     * @TransactionalEventListener(AFTER_COMMIT): 이벤트를 낸 트랜잭션이 커밋된 뒤에 이 메서드를 부른다.
     * 롤백되면 부르지 않는다.
     *
     * 전달은 다른 스레드에 맡긴다. 이 메서드는 커밋한 스레드(요청 스레드)에서 실행된다.
     * 그 스레드는 방금 커밋한 트랜잭션의 DB 연결을 아직 쥐고 있다. 연결은 이 메서드가 끝난 뒤에 반납한다.
     * 여기서 새 트랜잭션을 시작하면 한 요청이 연결을 두 개 쥔다.
     * 요청이 몰리면 모든 요청이 두 번째 연결을 기다리고, 연결 풀(기본 10개)이 바닥나 서버가 멈춘다.
     *
     * 다른 스레드에 맡기지 못해도 괜찮다. 메시지는 DB에 있으므로 주기 실행이 보낸다.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onMessageAdded(event: OutboxMessageAdded) {
        if (!immediate) return
        try {
            taskExecutor.execute { relay() }
        } catch (e: Exception) {
            log.warn("전달을 바로 시작하지 못함. 주기 실행이 보낸다: cause={}", e.toString())
        }
    }
}
