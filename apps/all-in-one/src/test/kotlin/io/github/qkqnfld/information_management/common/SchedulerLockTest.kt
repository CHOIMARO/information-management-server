package io.github.qkqnfld.information_management.common

import io.github.qkqnfld.information_management.common.messaging.MessagePublisher
import io.github.qkqnfld.information_management.common.messaging.OutboxCleanupScheduler
import io.github.qkqnfld.information_management.common.messaging.OutboxRelayScheduler
import io.github.qkqnfld.information_management.common.monitoring.BacklogMetrics
import io.github.qkqnfld.information_management.dubbing.application.DubbingStuckJobScheduler
import io.github.qkqnfld.information_management.dubbing.infrastructure.DubbingJobRepository
import io.github.qkqnfld.information_management.dubbing.infrastructure.DubbingQueueConfig
import io.github.qkqnfld.information_management.member.application.RefreshTokenCleanupScheduler
import io.github.qkqnfld.information_management.member.application.WithdrawalTaskWorker
import io.github.qkqnfld.information_management.member.domain.RefreshToken
import io.github.qkqnfld.information_management.member.infrastructure.RefreshTokenRepository
import io.github.qkqnfld.information_management.support.TestMembers
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.sql.Timestamp
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 주기 작업의 잠금(ShedLock) 테스트.
 * 한 번만 하면 되는 주기 작업을 한 프로그램만 실행하는지 검증한다 (SchedulerLockConfig 참고).
 *
 * 다른 테스트는 일의 내용(Service)을 직접 부른다. 이 테스트만 "시작하는 쪽"(~Scheduler)의 메서드를 부른다.
 * 그 메서드에 @SchedulerLock이 붙어 있다. 메서드를 직접 불러도 잠금이 걸린다.
 *
 * 프로그램 둘을 띄우는 대신, 같은 메서드를 두 번 부르거나 여러 스레드로 함께 부른다.
 * 잠금은 DB의 행이다. 그래서 다른 프로그램이 부른 것과 같은 스레드가 다시 부른 것은 잠금에게 같은 상황이다.
 */
@SpringBootTest
class SchedulerLockTest {

    @Autowired
    private lateinit var refreshTokenCleanupScheduler: RefreshTokenCleanupScheduler

    @Autowired
    private lateinit var outboxCleanupScheduler: OutboxCleanupScheduler

    @Autowired
    private lateinit var dubbingStuckJobScheduler: DubbingStuckJobScheduler

    @Autowired
    private lateinit var refreshTokenRepository: RefreshTokenRepository

    @Autowired
    private lateinit var dubbingJobRepository: DubbingJobRepository

    @Autowired
    private lateinit var testMembers: TestMembers

    @Autowired
    private lateinit var jdbcTemplate: JdbcTemplate

    /** 점검이 보낸 메시지의 수를 센다. 브로커로 실제로 보내지 않는다. */
    @MockitoBean
    private lateinit var messagePublisher: MessagePublisher

    /**
     * 모든 잠금을 푼다. 앞의 테스트가 잡은 잠금이 최소 시간 동안 남아 있기 때문이다.
     * 행을 지우지 않고 lock_until을 과거로 바꾼다. ShedLock은 행이 있다는 사실을 메모리에 기억한다 (V9의 주의).
     * 잠금의 시각은 UTC다 (usingDbTime).
     */
    @BeforeEach
    fun releaseAllLocks() {
        jdbcTemplate.update("update shedlock set lock_until = timezone('utc', now()) - interval '1 second'")
    }

    @AfterEach
    fun tearDown() {
        dubbingJobRepository.deleteAll()
    }

    @Test
    fun `잠금이 남아 있는 동안에는 다시 실행하지 않고 잠금 시간이 지나면 실행한다`() {
        val first = refreshTokenRepository.save(expiredToken())
        refreshTokenCleanupScheduler.deleteExpiredTokens()
        assertNull(refreshTokenRepository.findByTokenHash(first.tokenHash), "첫 실행은 잠금을 잡고 삭제해야 한다")

        // 다른 프로그램이 조금 늦게 같은 작업을 시작한 상황이다. 삭제는 이미 끝났지만 잠금은 최소 시간(5분) 동안 남아 있다
        val second = refreshTokenRepository.save(expiredToken())
        refreshTokenCleanupScheduler.deleteExpiredTokens()
        assertNotNull(refreshTokenRepository.findByTokenHash(second.tokenHash), "잠금이 남아 있으면 실행하지 않고 건너뛰어야 한다")

        // 잠금 시간이 지난 상황을 만든다 (다음 날의 실행)
        expireLock("refresh-token-cleanup")
        refreshTokenCleanupScheduler.deleteExpiredTokens()
        assertNull(refreshTokenRepository.findByTokenHash(second.tokenHash), "잠금 시간이 지나면 다시 실행해야 한다")
    }

    @Test
    fun `여러 곳에서 동시에 시작해도 한 곳만 실행한다`() {
        val jobId = insertStuckJob()
        val threads = 8
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val runs = (1..threads).map {
                pool.submit {
                    start.await()
                    dubbingStuckJobScheduler.republishStuckJobs()
                }
            }
            start.countDown()
            runs.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        // 잠금이 없으면 메시지가 8번 나간다
        verify(messagePublisher, times(1)).publish(DubbingQueueConfig.DUBBING_JOB_QUEUE, jobId.toString())
    }

    @Test
    fun `잠금 행에 이름과 남은 시간과 잠근 프로그램이 남는다`() {
        refreshTokenCleanupScheduler.deleteExpiredTokens()
        outboxCleanupScheduler.deleteOldPublishedMessages()
        dubbingStuckJobScheduler.republishStuckJobs()

        val locks = jdbcTemplate.queryForList(
            """
            select name, extract(epoch from (lock_until - timezone('utc', now())))::float8 as remaining_seconds, locked_by
            from shedlock order by name
            """,
        ).associateBy { it["name"] as String }

        // 잠금의 이름은 한 번 정하면 바꾸지 않는다. 이름을 바꾸면 이 테스트가 실패한다
        assertEquals(setOf("dubbing-stuck-job-check", "outbox-cleanup", "refresh-token-cleanup"), locks.keys)
        // 작업은 금방 끝났다. 남은 시간은 최소 시간(lockAtLeastFor)에서 온다
        assertRemaining(locks, "dubbing-stuck-job-check", 10.0..25.0)
        assertRemaining(locks, "outbox-cleanup", 240.0..300.0)
        assertRemaining(locks, "refresh-token-cleanup", 240.0..300.0)
        for ((name, lock) in locks) {
            assertTrue((lock["locked_by"] as String).isNotBlank(), "$name: 잠근 프로그램의 이름이 비어 있다")
        }
    }

    @Test
    fun `한 번만 하면 되는 주기 작업에만 잠금이 걸려 있다`() {
        assertEquals("refresh-token-cleanup", lockNameOf(RefreshTokenCleanupScheduler::class, "deleteExpiredTokens"))
        assertEquals("outbox-cleanup", lockNameOf(OutboxCleanupScheduler::class, "deleteOldPublishedMessages"))
        assertEquals("dubbing-stuck-job-check", lockNameOf(DubbingStuckJobScheduler::class, "republishStuckJobs"))

        // 나눠서 하는 일: 프로그램을 늘리면 처리량이 늘어야 한다. 잠금을 걸면 한 프로그램만 일한다
        assertNull(lockNameOf(WithdrawalTaskWorker::class, "processNext"))
        assertNull(lockNameOf(OutboxRelayScheduler::class, "relayPending"))
        // 프로그램마다 해야 하는 일: 센 값이 그 프로그램의 메모리에 있다. 잠금을 걸면 다른 프로그램의 지표가 NaN이 된다
        assertNull(lockNameOf(BacklogMetrics::class, "sample"))
    }

    private fun expiredToken() = RefreshToken(
        tokenHash = RefreshToken.hash("lock-test-${System.nanoTime()}"),
        memberId = 1L,
        familyId = UUID.randomUUID().toString(),
        expiresAt = LocalDateTime.now().minusDays(1),
    )

    /** 접수한 지 6분이 지났는데 아무도 처리하지 않은 작업을 만든다 (점검의 기준은 5분). */
    private fun insertStuckJob(): Long {
        dubbingJobRepository.deleteAll()
        return jdbcTemplate.queryForObject(
            """
            insert into dubbing_jobs (member_id, text, preset_voice, status, attempts, created_at, speed)
            values (?, '잠금 테스트', 'SEOHYEON', 'PENDING', 0, ?, 1.0)
            returning id
            """,
            Long::class.java,
            testMembers.newMemberId(),
            Timestamp.valueOf(LocalDateTime.now().minusMinutes(6)),
        )!!
    }

    private fun expireLock(name: String) {
        val updated = jdbcTemplate.update(
            "update shedlock set lock_until = timezone('utc', now()) - interval '1 second' where name = ?",
            name,
        )
        assertEquals(1, updated, "$name 잠금의 행이 없다")
    }

    private fun assertRemaining(locks: Map<String, Map<String, Any?>>, name: String, expected: ClosedFloatingPointRange<Double>) {
        val remaining = (locks.getValue(name)["remaining_seconds"] as Number).toDouble()
        assertTrue(remaining in expected, "$name: 잠금이 남은 시간 ${remaining}초가 $expected 밖이다")
    }

    /**
     * 메서드에 붙은 @SchedulerLock의 이름. 붙어 있지 않으면 null.
     * 어노테이션을 이름으로 찾는다. ShedLock은 :worker만 쓰는 라이브러리라서 이 모듈의 코드에서는 그 클래스가 보이지 않는다.
     */
    private fun lockNameOf(type: KClass<*>, method: String): String? {
        val annotation = type.java.getMethod(method).annotations
            .firstOrNull { it.annotationClass.qualifiedName == "net.javacrumbs.shedlock.spring.annotation.SchedulerLock" }
            ?: return null
        return annotation.annotationClass.java.getMethod("name").invoke(annotation) as String
    }
}
