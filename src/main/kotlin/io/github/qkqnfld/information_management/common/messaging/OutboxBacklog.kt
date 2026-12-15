package io.github.qkqnfld.information_management.common.messaging

import io.github.qkqnfld.information_management.common.monitoring.Backlog
import io.github.qkqnfld.information_management.common.monitoring.BacklogSource
import org.springframework.stereotype.Component

/**
 * 보낼 편지함의 밀린 일: 저장했지만 아직 브로커로 나가지 못한 메시지.
 *
 * 이 값이 계속 커지면 전달자(OutboxRelay)가 메시지를 내보내지 못하고 있다.
 * 예: 브로커가 내려가 있다, 받을 큐가 없다, 전달자가 멈췄다.
 * 전달자는 실패를 직접 잡고 다음 실행에서 다시 시도한다. 그래서 주기 작업의 실행 기록에는 성공으로 남는다.
 * 실패가 이어지는지는 이 값으로 안다.
 */
@Component
class OutboxBacklog(
    private val outboxMessageRepository: OutboxMessageRepository,
) : BacklogSource {

    override val queue: String = "outbox"

    override fun measure(): Backlog = outboxMessageRepository.measureBacklog()
}
