package io.github.qkqnfld.information_management.dubbing.application

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * 더빙 작업의 점검을 시작한다. 주기마다 DubbingJobWorker.checkStuckJobs()를 부른다.
 *
 * 이 클래스는 "언제 시작하는가"와 "어느 프로그램이 하는가"만 안다.
 * 일의 내용(기한이 지난 작업을 끝내고, 멈춘 작업의 메시지를 다시 보내기)은 DubbingJobWorker에 있다.
 * 테스트는 DubbingJobWorker.checkStuckJobs()를 직접 부른다.
 *
 * @Scheduled는 프로그램마다 실행된다. 잠금이 없으면 프로그램의 수만큼 같은 메시지가 나간다.
 * 받는 쪽이 DB의 상태를 확인하고 이미 가져간 작업의 메시지는 버린다. 그래서 결과는 틀리지 않는다.
 * 하지만 큐가 밀려 있을 때 메시지가 더 쌓인다. 그래서 잠금을 건다 (@SchedulerLock, SchedulerLockConfig 참고).
 */
@Component
class DubbingStuckJobScheduler(
    private val dubbingJobWorker: DubbingJobWorker,
) {

    /**
     * 멈춘 작업을 점검한다. 기한이 지난 작업은 끝내고, 아직 기한 안인 작업은 메시지를 다시 보낸다.
     * fixedDelay: 이전 실행이 끝난 뒤 지정한 시간(기본 30초)이 지나면 다시 실행한다.
     * 테스트는 initial-delay를 길게 잡아 자동 실행을 막는다.
     *
     * 잠금의 시간:
     * - lockAtLeastFor(최소 25초): 점검이 금방 끝나도 이 시간 동안은 잠금을 쥔다.
     *   이 작업은 시각이 아니라 간격(30초)으로 돈다. 프로그램마다 시작한 시각이 달라서 박자가 어긋나 있다.
     *   예: A는 0초, 30초, ... 에 돌고 B는 7초, 37초, ... 에 돈다. 둘은 겹치지 않으므로 잠금만으로는 둘 다 실행한다.
     *   최소 시간을 주기에 가깝게 잡으면, A가 0초에 잡은 잠금이 25초까지 남아서 B의 7초 실행이 건너뛰어진다.
     *   주기(30초)보다 조금 짧게 잡는다. 주기와 같으면 잠금을 잡았던 프로그램의 다음 실행이 자기 잠금에 걸릴 수 있다.
     *   주기(dubbing.worker.fixed-delay-ms)를 바꾸면 이 값도 함께 바꾼다.
     * - lockAtMostFor(최대 2분): 실행 중에 프로그램이 멈춰도 이 시간이 지나면 잠금이 풀린다.
     *   점검은 가장 오래 걸릴 때 100초쯤이다 (메시지 20개, 발행 확인을 최대 5초씩 기다린다).
     *   기한이 지난 작업을 끝내는 일은 짧은 트랜잭션 하나다 (한 번에 100건까지).
     *
     * 잠금의 이름은 한 번 정하면 바꾸지 않는다 (RefreshTokenCleanupScheduler 참고).
     */
    @Scheduled(
        fixedDelayString = "\${dubbing.worker.fixed-delay-ms:30000}",
        initialDelayString = "\${dubbing.worker.initial-delay-ms:5000}",
    )
    @SchedulerLock(name = "dubbing-stuck-job-check", lockAtMostFor = "2m", lockAtLeastFor = "25s")
    fun checkStuckJobs() {
        dubbingJobWorker.checkStuckJobs()
    }
}
