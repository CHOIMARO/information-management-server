package io.github.qkqnfld.information_management.member

import io.github.qkqnfld.information_management.member.application.AuthService
import io.github.qkqnfld.information_management.member.domain.RefreshToken
import io.github.qkqnfld.information_management.member.infrastructure.RefreshTokenRepository
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * 만료 refresh 토큰 정리 테스트.
 * "언제 도는가"(RefreshTokenCleanupScheduler)와 "무엇을 하는가"(AuthService)는 다른 클래스에 있다.
 * 스케줄(새벽 4시)을 기다릴 수는 없다. 그래서 일의 내용인 AuthService의 메서드를 직접 부른다.
 */
@SpringBootTest
class RefreshTokenCleanupTest {

    @Autowired
    private lateinit var authService: AuthService

    @Autowired
    private lateinit var refreshTokenRepository: RefreshTokenRepository

    @Test
    fun `만료된 토큰만 삭제되고 유효한 토큰은 남는다`() {
        val expired = refreshTokenRepository.save(token(expiresAt = Instant.now().minus(Duration.ofDays(1))))
        val valid = refreshTokenRepository.save(token(expiresAt = Instant.now().plus(Duration.ofDays(30))))

        authService.deleteExpiredRefreshTokens()

        assertNull(refreshTokenRepository.findByTokenHash(expired.tokenHash), "만료된 토큰은 삭제되어야 한다")
        assertNotNull(refreshTokenRepository.findByTokenHash(valid.tokenHash), "유효한 토큰은 남아 있어야 한다")
    }

    private fun token(expiresAt: Instant) = RefreshToken(
        tokenHash = RefreshToken.hash("token-${System.nanoTime()}"),
        memberId = 1L,
        familyId = UUID.randomUUID().toString(),
        expiresAt = expiresAt,
    )
}
