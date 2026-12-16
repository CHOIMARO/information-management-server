package io.github.qkqnfld.information_management.common

import io.github.qkqnfld.information_management.common.config.SchedulerLockConfig
import io.github.qkqnfld.information_management.common.messaging.MessagePublisher
import io.github.qkqnfld.information_management.common.messaging.OutboxCleanupScheduler
import io.github.qkqnfld.information_management.dubbing.application.DubbingStuckJobScheduler
import io.github.qkqnfld.information_management.dubbing.infrastructure.DubbingJobRepository
import io.github.qkqnfld.information_management.dubbing.infrastructure.DubbingQueueConfig
import io.github.qkqnfld.information_management.member.application.RefreshTokenCleanupScheduler
import io.github.qkqnfld.information_management.member.domain.RefreshToken
import io.github.qkqnfld.information_management.member.infrastructure.RefreshTokenRepository
import io.github.qkqnfld.information_management.support.TestMembers
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.springframework.aop.support.AopUtils
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.lang.reflect.Method
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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

    @Autowired
    private lateinit var meterRegistry: MeterRegistry

    @Autowired
    private lateinit var applicationContext: ApplicationContext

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
                    dubbingStuckJobScheduler.checkStuckJobs()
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
        dubbingStuckJobScheduler.checkStuckJobs()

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
    fun `모든 주기 작업의 종류가 정해져 있고 한 번만 하면 되는 작업에만 잠금이 걸려 있다`() {
        // 주기 작업마다 잠금의 이름을 적는다. 잠금을 걸지 않는 작업은 null이다.
        // @Scheduled 메서드를 추가하면 이 테스트가 실패한다. 그 작업의 종류를 정하고 여기에 추가한다.
        val expected = mapOf(
            // 한 번만 하면 되는 일
            "DubbingStuckJobScheduler.checkStuckJobs" to "dubbing-stuck-job-check",
            "RefreshTokenCleanupScheduler.deleteExpiredTokens" to "refresh-token-cleanup",
            "OutboxCleanupScheduler.deleteOldPublishedMessages" to "outbox-cleanup",
            // 나눠서 하는 일: 프로그램을 늘리면 처리량이 늘어야 한다. 잠금을 걸면 한 프로그램만 일한다
            "WithdrawalTaskWorker.processNext" to null,
            "OutboxRelayScheduler.relayPending" to null,
            // 프로그램마다 해야 하는 일: 센 값이 그 프로그램의 메모리에 있다. 잠금을 걸면 다른 프로그램의 지표가 NaN이 된다
            "BacklogMetrics.sample" to null,
        )
        assertEquals(expected, scheduledMethods().mapValues { lockNameOf(it.value) })
    }

    @Test
    fun `잠금을 잡은 횟수와 잡지 못한 횟수를 지표로 낸다`() {
        val before = lockCounts("refresh-token-cleanup")

        refreshTokenCleanupScheduler.deleteExpiredTokens() // 잠금을 잡고 실행한다
        refreshTokenCleanupScheduler.deleteExpiredTokens() // 최소 시간이 남아 있어서 건너뛴다

        val after = lockCounts("refresh-token-cleanup")
        assertEquals(2.0, after.getValue("attempts") - before.getValue("attempts"), "시도한 횟수")
        assertEquals(1.0, after.getValue("acquired") - before.getValue("acquired"), "잡은 횟수")
        assertEquals(1.0, after.getValue("not.acquired") - before.getValue("not.acquired"), "잡지 못한 횟수")
    }

    @Test
    fun `잠금의 이름마다 지표가 미리 만들어져 있다`() {
        // 지표를 미리 만드는 목록(SchedulerLockConfig.LOCK_NAMES)에서 잠금이 빠지면 여기서 실패한다
        val declared = scheduledMethods().values.mapNotNull { lockNameOf(it) }.toSet()
        assertEquals(declared, SchedulerLockConfig.LOCK_NAMES.toSet())

        for (name in SchedulerLockConfig.LOCK_NAMES) {
            for (meter in listOf("shedlock.lock.attempts", "shedlock.lock.acquired", "shedlock.lock.not.acquired")) {
                assertNotNull(meterRegistry.find(meter).tag("lock.name", name).counter(), "$meter{lock.name=$name} 지표가 없다")
            }
        }
    }

    private fun expiredToken() = RefreshToken(
        tokenHash = RefreshToken.hash("lock-test-${System.nanoTime()}"),
        memberId = 1L,
        familyId = UUID.randomUUID().toString(),
        expiresAt = Instant.now().minus(Duration.ofDays(1)),
    )

    /** 접수한 지 30초가 지났는데 아무도 처리하지 않은 작업을 만든다 (점검의 기준은 20초, 작업의 기한은 2분). */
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
            Timestamp.from(Instant.now().minusSeconds(30)),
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
     * 이 프로젝트의 모든 주기 작업. 키는 "클래스.메서드"다.
     * 빈에서 직접 찾는다. 손으로 적은 목록은 새 주기 작업을 놓친다.
     * AopUtils.getTargetClass: 잠금이 걸린 빈은 프록시다. 어노테이션은 원래 클래스에 있다.
     */
    private fun scheduledMethods(): Map<String, Method> =
        applicationContext.getBeansWithAnnotation(Component::class.java).values
            .map { AopUtils.getTargetClass(it) }
            .filter { it.name.startsWith("io.github.qkqnfld.information_management.") }
            .flatMap { type ->
                type.declaredMethods
                    .filter { AnnotatedElementUtils.hasAnnotation(it, Scheduled::class.java) }
                    .map { "${type.simpleName}.${it.name}" to it }
            }
            .toMap()

    /**
     * 메서드에 붙은 @SchedulerLock의 이름. 붙어 있지 않으면 null.
     * 어노테이션을 이름으로 찾는다. ShedLock은 :worker만 쓰는 라이브러리라서 이 모듈의 코드에서는 그 클래스가 보이지 않는다.
     */
    private fun lockNameOf(method: Method): String? {
        val annotation = method.annotations
            .firstOrNull { it.annotationClass.qualifiedName == "net.javacrumbs.shedlock.spring.annotation.SchedulerLock" }
            ?: return null
        return annotation.annotationClass.java.getMethod("name").invoke(annotation) as String
    }

    /** 이 프로그램이 센 잠금의 횟수: 시도(attempts), 잡음(acquired), 잡지 못함(not.acquired). */
    private fun lockCounts(name: String): Map<String, Double> =
        listOf("attempts", "acquired", "not.acquired").associateWith {
            meterRegistry.counter("shedlock.lock.$it", "lock.name", name).count()
        }
}
