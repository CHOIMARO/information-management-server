package io.github.qkqnfld.information_management.member.application

import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * 만료된 refresh 토큰 정리 배치를 시작한다.
 *
 * 이 클래스는 "언제 시작하는가"만 안다. 일의 내용(삭제와 트랜잭션)은 AuthService(:core)에 있다.
 * 테스트는 AuthService.deleteExpiredRefreshTokens()를 직접 부른다.
 *
 * 주의: @Scheduled는 프로그램마다 실행된다. 이 클래스를 담은 프로그램을 여러 개 띄우면 같은 삭제를 프로그램마다 실행한다.
 * 삭제는 여러 번 해도 결과가 같으므로 해가 없다.
 */
@Component
class RefreshTokenCleanupScheduler(
    private val authService: AuthService,
) {

    private val log = LoggerFactory.getLogger(RefreshTokenCleanupScheduler::class.java)

    /**
     * 매일 새벽 4시(트래픽이 가장 적은 시간대)에 만료된 refresh 토큰을 삭제한다.
     * zone을 명시하는 이유: 서버의 시스템 시간대는 보통 UTC다. 명시하지 않으면 한국 시간 낮 1시에 돈다.
     */
    @Scheduled(cron = "0 0 4 * * *", zone = "Asia/Seoul")
    fun deleteExpiredTokens() {
        val deleted = authService.deleteExpiredRefreshTokens()
        log.info("만료된 refresh 토큰 {}건 정리 완료", deleted)
    }
}
