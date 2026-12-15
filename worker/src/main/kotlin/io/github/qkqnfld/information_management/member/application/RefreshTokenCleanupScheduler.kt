package io.github.qkqnfld.information_management.member.application

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * 만료된 refresh 토큰 정리 배치를 시작한다.
 *
 * 이 클래스는 "언제 시작하는가"와 "어느 프로그램이 하는가"만 안다. 일의 내용(삭제와 트랜잭션)은 AuthService(:core)에 있다.
 * 테스트는 AuthService.deleteExpiredRefreshTokens()를 직접 부른다.
 *
 * @Scheduled는 프로그램마다 실행된다. 이 클래스를 담은 프로그램을 여러 개 띄우면 모두 새벽 4시에 시작한다.
 * 그래서 잠금을 건다 (@SchedulerLock, SchedulerLockConfig 참고). 잠금을 잡은 프로그램 하나만 삭제를 실행한다.
 * 삭제는 여러 번 해도 결과가 같다. 그래서 잠금이 실패해서 두 번 실행되어도 해가 없다.
 */
@Component
class RefreshTokenCleanupScheduler(
    private val authService: AuthService,
) {

    private val log = LoggerFactory.getLogger(RefreshTokenCleanupScheduler::class.java)

    /**
     * 매일 새벽 4시(트래픽이 가장 적은 시간대)에 만료된 refresh 토큰을 삭제한다.
     * zone을 명시하는 이유: 서버의 시스템 시간대는 보통 UTC다. 명시하지 않으면 한국 시간 낮 1시에 돈다.
     *
     * 잠금의 시간:
     * - lockAtMostFor(최대 1시간): 실행 중에 프로그램이 멈춰도 이 시간이 지나면 잠금이 풀린다.
     *   실제 실행 시간보다 훨씬 길게 잡는다. 하루에 한 번 도는 작업이라 길어도 다음 실행을 막지 않는다.
     * - lockAtLeastFor(최소 5분): 삭제가 금방 끝나도 이 시간 동안은 잠금을 쥔다.
     *   프로그램의 시계가 서로 조금 다르다. 시계가 늦은 프로그램은 몇 초 뒤에 "4시"가 된다.
     *   그때 잠금이 이미 풀려 있으면 그 프로그램이 한 번 더 실행한다. 최소 시간이 그것을 막는다.
     *
     * 잠금의 이름은 한 번 정하면 바꾸지 않는다. 이름이 다르면 다른 잠금이다.
     * 배포 도중에 옛 프로그램과 새 프로그램이 다른 이름을 쓰면 둘 다 실행한다.
     */
    @Scheduled(cron = "0 0 4 * * *", zone = "Asia/Seoul")
    @SchedulerLock(name = "refresh-token-cleanup", lockAtMostFor = "1h", lockAtLeastFor = "5m")
    fun deleteExpiredTokens() {
        val deleted = authService.deleteExpiredRefreshTokens()
        log.info("만료된 refresh 토큰 {}건 정리 완료", deleted)
    }
}
