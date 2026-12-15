package io.github.qkqnfld.information_management.common.messaging

/**
 * 메시지를 브로커로 보내는 계약. 보내는 쪽은 이 인터페이스에만 의존한다.
 * 브로커를 바꿀 때는 구현체만 교체한다 (현재 구현: RabbitMessagePublisher).
 * 테스트에서는 @MockitoBean으로 가짜 구현을 끼운다.
 *
 * 도메인의 상태를 바꾸면서 보내는 메시지는 이 계약을 직접 쓰지 않는다. 보낼 편지함(Outbox)에 넣는다.
 * 이 계약을 직접 쓰는 곳은 두 종류다.
 * - Outbox: 보낼 편지함의 메시지를 브로커로 옮긴다 (publishAll).
 * - 주기적으로 다시 도는 점검: 멈춘 작업의 신호만 다시 보낸다. 그 작업의 상태는 바꾸지 않는다 (publish, 예: DubbingJobWorker.checkStuckJobs).
 */
interface MessagePublisher {

    /**
     * 메시지 하나를 보낸다. 브로커가 메시지를 큐에 넣은 뒤에 정상으로 끝난다.
     * 보내지 못했거나 브로커가 큐에 넣지 못하면 예외를 낸다.
     *
     * @param destination 메시지를 받을 곳. RabbitMQ에서는 큐 이름이다
     * @param payload 메시지 본문
     */
    fun publish(destination: String, payload: String)

    /**
     * 메시지 여러 개를 한 번에 보낸다. 메시지를 모두 내보낸 뒤에 결과를 한꺼번에 기다린다.
     * 메시지를 하나 보내고 결과를 기다리는 일을 반복하는 것보다 빠르다. 브로커와 주고받는 횟수가 줄기 때문이다.
     *
     * 결과는 메시지마다 따로 돌려준다. 한 메시지가 실패해도 다른 메시지는 그대로 나간다.
     * 브로커는 messages의 순서대로 메시지를 받는다.
     *
     * @return 메시지마다의 결과. 순서는 messages와 같다.
     *   브로커가 큐에 넣은 메시지는 성공이고, 넣지 못한 메시지는 실패다 (실패에는 원인 예외가 들어 있다)
     * @throws Exception 묶음을 브로커로 내보내지 못했다 (예: 브로커에 접속할 수 없다).
     *   메시지의 문제가 아니다. 어느 메시지도 성공으로 보지 않는다
     */
    fun publishAll(messages: List<OutgoingMessage>): List<Result<Unit>>
}

/**
 * 브로커로 보낼 메시지 하나.
 *
 * @property destination 메시지를 받을 곳. RabbitMQ에서는 큐 이름이다
 * @property payload 메시지 본문
 */
data class OutgoingMessage(
    val destination: String,
    val payload: String,
)
