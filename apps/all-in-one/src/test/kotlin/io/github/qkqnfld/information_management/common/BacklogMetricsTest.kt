package io.github.qkqnfld.information_management.common

import io.github.qkqnfld.information_management.common.messaging.OutboxMessage
import io.github.qkqnfld.information_management.common.messaging.OutboxMessageRepository
import io.github.qkqnfld.information_management.common.monitoring.Backlog
import io.github.qkqnfld.information_management.common.monitoring.BacklogMetrics
import io.github.qkqnfld.information_management.common.monitoring.BacklogSource
import io.github.qkqnfld.information_management.dubbing.domain.DubbingJob
import io.github.qkqnfld.information_management.dubbing.domain.PresetVoice
import io.github.qkqnfld.information_management.dubbing.infrastructure.DubbingJobRepository
import io.github.qkqnfld.information_management.member.domain.WithdrawalTask
import io.github.qkqnfld.information_management.member.domain.WithdrawalTaskType
import io.github.qkqnfld.information_management.member.infrastructure.WithdrawalTaskRepository
import io.github.qkqnfld.information_management.support.TestMembers
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 밀린 일의 지표(BacklogMetrics) 테스트.
 *
 * 두 가지를 검증한다.
 * - 큐마다 무엇을 밀린 일로 세는가 (진짜 DB, 진짜 지표 저장소)
 * - 측정기가 값을 모를 때 어떻게 내보내는가 (가짜 큐)
 *
 * 측정기의 자동 실행은 테스트 설정에서 꺼 두었다. 테스트가 sample()을 직접 불러 세는 시점을 통제한다.
 */
@SpringBootTest
class BacklogMetricsTest {

    @Autowired
    private lateinit var backlogMetrics: BacklogMetrics

    /** 서버의 지표 저장소. 관리 포트의 /actuator/metrics가 이 저장소를 읽는다. */
    @Autowired
    private lateinit var meterRegistry: MeterRegistry

    @Autowired
    private lateinit var outboxMessageRepository: OutboxMessageRepository

    @Autowired
    private lateinit var dubbingJobRepository: DubbingJobRepository

    @Autowired
    private lateinit var withdrawalTaskRepository: WithdrawalTaskRepository

    @Autowired
    private lateinit var testMembers: TestMembers

    /** 다른 테스트가 남긴 행이 섞이지 않게 세 큐를 비운다. */
    @BeforeEach
    fun setUp() {
        outboxMessageRepository.deleteAll()
        dubbingJobRepository.deleteAll()
        withdrawalTaskRepository.deleteAll()
    }

    // ==================== 큐마다 세는 규칙 ====================

    @Test
    fun `밀린 일이 없으면 수와 기다린 시간은 0이다`() {
        backlogMetrics.sample()

        for (queue in listOf("outbox", "dubbing-jobs", "withdrawal-tasks")) {
            assertEquals(0.0, size(meterRegistry, queue), queue)
            assertEquals(0.0, oldestAgeSeconds(meterRegistry, queue), queue)
        }
    }

    @Test
    fun `보낼 편지함은 아직 보내지 않은 메시지를 센다`() {
        val now = Instant.now()
        // 10분 전에 저장했고 아직 나가지 못했다
        outboxMessageRepository.save(OutboxMessage("some.queue", "오래 기다린 메시지", createdAt = now.minus(Duration.ofMinutes(10))))
        // 보내지 못해서 다음 시도 시각을 미뤘다. 이 메시지도 아직 나가지 못했다
        outboxMessageRepository.save(OutboxMessage("some.queue", "다시 보낼 메시지").apply { markFailed() })
        // 이미 보냈다. 세지 않는다
        outboxMessageRepository.save(
            OutboxMessage("some.queue", "보낸 메시지", createdAt = now.minus(Duration.ofHours(1))).apply { markPublished() },
        )

        backlogMetrics.sample()

        assertEquals(2.0, size(meterRegistry, "outbox"))
        assertAgeAbout(10 * 60, oldestAgeSeconds(meterRegistry, "outbox"))
    }

    @Test
    fun `더빙은 끝나지 않은 작업을 센다`() {
        val now = Instant.now()
        val memberId = testMembers.newMemberId()
        fun job(createdAt: Instant) =
            DubbingJob(memberId = memberId, text = "안녕하세요", presetVoice = PresetVoice.SEOHYEON, createdAt = createdAt)

        // 대기 중 (5분 전에 접수)
        dubbingJobRepository.save(job(now.minus(Duration.ofMinutes(5))))
        // 처리 중
        dubbingJobRepository.save(job(now.minus(Duration.ofMinutes(1))).apply { start() })
        // 끝난 작업은 세지 않는다 (완료, 실패)
        dubbingJobRepository.save(job(now.minus(Duration.ofHours(1))).apply { start(); complete("audio/key.mp3") })
        dubbingJobRepository.save(job(now.minus(Duration.ofHours(2))).apply { fail("다시 시도해도 소용없는 실패") })

        backlogMetrics.sample()

        assertEquals(2.0, size(meterRegistry, "dubbing-jobs"))
        assertAgeAbout(5 * 60, oldestAgeSeconds(meterRegistry, "dubbing-jobs"))
    }

    @Test
    fun `탈퇴 후처리는 끝나지 않은 작업을 센다`() {
        val now = Instant.now()
        fun task(createdAt: Instant) =
            WithdrawalTask(memberId = 1, type = WithdrawalTaskType.DATA_CLEANUP, target = "dubbing", createdAt = createdAt)

        // 대기 중 (3분 전에 만듦)
        withdrawalTaskRepository.save(task(now.minus(Duration.ofMinutes(3))))
        // 끝난 작업은 세지 않는다 (완료, 재시도 한도를 넘은 실패)
        withdrawalTaskRepository.save(task(now.minus(Duration.ofHours(1))).apply { start(); complete() })
        withdrawalTaskRepository.save(task(now.minus(Duration.ofHours(2))).apply { fail("재시도 한도를 넘었습니다") })

        backlogMetrics.sample()

        assertEquals(1.0, size(meterRegistry, "withdrawal-tasks"))
        assertAgeAbout(3 * 60, oldestAgeSeconds(meterRegistry, "withdrawal-tasks"))
    }

    @Test
    fun `일이 끝나면 다음에 셀 때 값이 줄어든다`() {
        val message = outboxMessageRepository.save(
            OutboxMessage("some.queue", "곧 나갈 메시지", createdAt = Instant.now().minus(Duration.ofMinutes(10))),
        )
        backlogMetrics.sample()
        assertEquals(1.0, size(meterRegistry, "outbox"))

        outboxMessageRepository.save(message.apply { markPublished() })
        backlogMetrics.sample()

        assertEquals(0.0, size(meterRegistry, "outbox"))
        assertEquals(0.0, oldestAgeSeconds(meterRegistry, "outbox"))
    }

    // ==================== 측정기 (가짜 큐) ====================

    @Test
    fun `아직 세지 않은 큐의 값은 숫자가 아니다`() {
        val registry = SimpleMeterRegistry()
        metricsOf(FakeSource("fake") { Backlog(3, Instant.now()) }).bindTo(registry)

        // 0과 구분한다. 0은 "세어 보니 밀린 일이 없다"는 뜻이다
        assertTrue(size(registry, "fake").isNaN())
        assertTrue(oldestAgeSeconds(registry, "fake").isNaN())
    }

    @Test
    fun `세지 못한 큐의 값은 숫자가 아니게 되고 다른 큐는 그대로 센다`() {
        var databaseIsDown = false
        val broken = FakeSource("broken") {
            if (databaseIsDown) throw IllegalStateException("DB에 접속할 수 없음")
            Backlog(7, Instant.now().minus(Duration.ofMinutes(1)))
        }
        val healthy = FakeSource("healthy") { Backlog(2, Instant.now().minus(Duration.ofMinutes(2))) }
        val registry = SimpleMeterRegistry()
        val metrics = metricsOf(broken, healthy).apply { bindTo(registry) }

        metrics.sample()
        assertEquals(7.0, size(registry, "broken"))

        databaseIsDown = true
        metrics.sample()

        // 지난번 값(7)을 남기지 않는다
        assertTrue(size(registry, "broken").isNaN())
        assertTrue(oldestAgeSeconds(registry, "broken").isNaN())
        // 앞의 큐가 실패해도 뒤의 큐는 센다
        assertEquals(2.0, size(registry, "healthy"))
        assertAgeAbout(2 * 60, oldestAgeSeconds(registry, "healthy"))

        // 다시 셀 수 있게 되면 값이 돌아온다
        databaseIsDown = false
        metrics.sample()
        assertEquals(7.0, size(registry, "broken"))
    }

    @Test
    fun `큐의 이름이 겹치면 측정기를 만들 수 없다`() {
        assertFailsWith<IllegalArgumentException> {
            metricsOf(FakeSource("same") { Backlog(0, null) }, FakeSource("same") { Backlog(0, null) })
        }
    }

    @Test
    fun `센 뒤 오래 지난 값은 숫자가 아니게 된다`() {
        val registry = SimpleMeterRegistry()
        // 센 값을 0.1초만 믿는 측정기
        val metrics = BacklogMetrics(listOf(FakeSource("fake") { Backlog(0, null) }), maxStalenessMs = 100)
            .apply { bindTo(registry) }

        metrics.sample()
        assertEquals(0.0, size(registry, "fake"))

        // 세는 작업이 멈췄다. 그대로 두면 "밀린 일 없음"(0)이 계속 보인다
        Thread.sleep(300)
        assertTrue(size(registry, "fake").isNaN())
        assertTrue(oldestAgeSeconds(registry, "fake").isNaN())

        // 다시 세면 값이 돌아온다
        metrics.sample()
        assertEquals(0.0, size(registry, "fake"))
    }

    /** 가짜 큐로 측정기를 만든다. 센 값은 넉넉히(1분) 믿는다. */
    private fun metricsOf(vararg sources: BacklogSource) = BacklogMetrics(sources.toList(), maxStalenessMs = 60_000)

    private class FakeSource(override val queue: String, private val measurement: () -> Backlog) : BacklogSource {
        override fun measure(): Backlog = measurement()
    }

    private fun size(registry: MeterRegistry, queue: String): Double =
        registry.get(BacklogMetrics.SIZE).tag(BacklogMetrics.QUEUE_TAG, queue).gauge().value()

    private fun oldestAgeSeconds(registry: MeterRegistry, queue: String): Double =
        registry.get(BacklogMetrics.OLDEST_AGE).tag(BacklogMetrics.QUEUE_TAG, queue).timeGauge().value(TimeUnit.SECONDS)

    /** 기다린 시간은 읽는 시점에 계산한다. 그래서 테스트가 도는 동안 조금 자란다. 그 폭(30초)만큼 허용한다. */
    private fun assertAgeAbout(expectedSeconds: Int, actualSeconds: Double) {
        assertTrue(
            actualSeconds >= expectedSeconds && actualSeconds < expectedSeconds + 30,
            "기다린 시간이 ${expectedSeconds}초 근처가 아니다: $actualSeconds",
        )
    }
}
