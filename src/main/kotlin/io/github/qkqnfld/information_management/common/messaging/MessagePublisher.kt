package io.github.qkqnfld.information_management.common.messaging

/**
 * 메시지를 브로커로 보내는 계약. 보내는 쪽은 이 인터페이스에만 의존한다.
 * 브로커를 바꿀 때는 구현체만 교체한다 (현재 구현: RabbitMessagePublisher).
 * 테스트에서는 @MockitoBean으로 가짜 구현을 끼운다.
 *
 * 도메인의 상태를 바꾸면서 보내는 메시지는 이 계약을 직접 쓰지 않는다. 보낼 편지함(Outbox)에 넣는다.
 * 이 계약을 직접 쓰는 곳은 두 종류다.
 * - OutboxRelay: 보낼 편지함의 메시지를 브로커로 옮긴다.
 * - 주기적으로 다시 도는 점검: 상태를 바꾸지 않고 신호만 다시 보낸다 (예: DubbingJobWorker.republishStuckJobs).
 */
interface MessagePublisher {

    /**
     * 메시지를 보낸다. 브로커가 메시지를 받았다고 확인한 뒤에 정상으로 끝난다.
     * 보내지 못했거나 확인을 받지 못하면 예외를 낸다.
     *
     * @param destination 메시지를 받을 곳. RabbitMQ에서는 큐 이름이다
     * @param payload 메시지 본문
     */
    fun publish(destination: String, payload: String)
}
