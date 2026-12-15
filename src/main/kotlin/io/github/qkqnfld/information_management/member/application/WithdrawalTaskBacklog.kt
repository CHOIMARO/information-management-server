package io.github.qkqnfld.information_management.member.application

import io.github.qkqnfld.information_management.common.monitoring.Backlog
import io.github.qkqnfld.information_management.common.monitoring.BacklogSource
import io.github.qkqnfld.information_management.member.domain.WithdrawalTaskStatus
import io.github.qkqnfld.information_management.member.infrastructure.WithdrawalTaskRepository
import org.springframework.stereotype.Component

/**
 * 탈퇴 후처리의 밀린 일: 아직 끝나지 않은 작업 (PENDING, PROCESSING).
 *
 * 가장 오래 기다린 시간은 탈퇴한 회원의 데이터가 지워지지 않고 남아 있는 시간이다.
 * 실패한 작업은 간격을 늘려 가며 다시 시도한다 (1, 2, 4 ... 분). 그래서 이 값은 몇 시간까지 커질 수 있다.
 *
 * 재시도 한도를 넘어 FAILED가 된 작업은 세지 않는다. 그 작업은 더 기다리지 않는다. 운영자가 직접 확인해야 한다.
 */
@Component
class WithdrawalTaskBacklog(
    private val withdrawalTaskRepository: WithdrawalTaskRepository,
) : BacklogSource {

    override val queue: String = "withdrawal-tasks"

    override fun measure(): Backlog = withdrawalTaskRepository.measureBacklog(UNFINISHED)

    private companion object {
        val UNFINISHED = listOf(WithdrawalTaskStatus.PENDING, WithdrawalTaskStatus.PROCESSING)
    }
}
