package io.github.qkqnfld.information_management.dubbing.application

import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * 더빙 작업의 점검을 시작한다. 주기마다 DubbingJobWorker.republishStuckJobs()를 부른다.
 *
 * 이 클래스는 "언제 시작하는가"만 안다. 일의 내용(멈춘 작업을 찾아 메시지를 다시 보내기)은 DubbingJobWorker에 있다.
 * OutboxRelayScheduler와 같은 모양이다. 테스트는 DubbingJobWorker.republishStuckJobs()를 직접 부른다.
 *
 * 주의: @Scheduled는 프로그램마다 실행된다. 이 클래스를 담은 프로그램을 여러 개 띄우면 같은 메시지를 프로그램마다 보낸다.
 * 받는 쪽이 DB의 상태를 확인하고 이미 가져간 작업의 메시지는 버린다. 그래서 해가 없다.
 */
@Component
class DubbingStuckJobScheduler(
    private val dubbingJobWorker: DubbingJobWorker,
) {

    /**
     * 오래 멈춘 작업의 메시지를 다시 보낸다.
     * fixedDelay: 이전 실행이 끝난 뒤 지정한 시간(기본 30초)이 지나면 다시 실행한다.
     * 테스트는 initial-delay를 길게 잡아 자동 실행을 막는다.
     */
    @Scheduled(
        fixedDelayString = "\${dubbing.worker.fixed-delay-ms:30000}",
        initialDelayString = "\${dubbing.worker.initial-delay-ms:5000}",
    )
    fun republishStuckJobs() {
        dubbingJobWorker.republishStuckJobs()
    }
}
