package io.github.qkqnfld.information_management.dubbing.application

import io.github.qkqnfld.information_management.common.monitoring.Backlog
import io.github.qkqnfld.information_management.common.monitoring.BacklogSource
import io.github.qkqnfld.information_management.dubbing.domain.DubbingJobStatus
import io.github.qkqnfld.information_management.dubbing.infrastructure.DubbingJobRepository
import org.springframework.stereotype.Component

/**
 * 더빙의 밀린 일: 접수했지만 아직 끝나지 않은 작업 (PENDING, PROCESSING).
 * 다시 시도하려고 기다리는 작업도 PENDING이라서 포함한다.
 *
 * 가장 오래 기다린 시간은 사용자가 결과를 기다린 시간이다.
 * 이 값이 계속 커지면 작업이 처리되지 않고 있다. 예: 리스너가 메시지를 받지 못한다, TTS 업체가 계속 실패한다.
 */
@Component
class DubbingJobBacklog(
    private val dubbingJobRepository: DubbingJobRepository,
) : BacklogSource {

    override val queue: String = "dubbing-jobs"

    override fun measure(): Backlog = dubbingJobRepository.measureBacklog(UNFINISHED)

    private companion object {
        val UNFINISHED = listOf(DubbingJobStatus.PENDING, DubbingJobStatus.PROCESSING)
    }
}
