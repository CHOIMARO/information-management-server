package io.github.qkqnfld.information_management.common.monitoring

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.TimeGauge
import io.micrometer.core.instrument.binder.MeterBinder
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 밀린 일을 주기마다 세고, 그 값을 지표로 내보낸다.
 *
 * 풀려는 문제: 주기 작업의 실행 기록(/actuator/scheduledtasks)은 "작업이 돌았는가"만 알려 준다.
 * 작업이 돌아도 일이 줄지 않을 수 있다 (예: 전달자는 도는데 브로커가 메시지를 받지 않는다).
 * 그래서 작업을 보지 않고 결과를 본다. "가장 오래 기다린 일이 얼마나 기다렸는가"가 계속 커지면 일이 밀리고 있다.
 *
 * 지표는 두 개다. 큐는 queue 태그로 구분한다. 그래서 큐가 늘어도 지표의 이름과 경보 규칙은 그대로다.
 * - backlog.size       : 밀린 일의 수
 * - backlog.oldest.age : 가장 오래 기다린 일이 기다린 시간(초). 밀린 일이 없으면 0이다
 * 값을 모르면 숫자가 아닌 값(NaN)을 낸다. 0과 구분하려는 것이다. 0은 "세어 보니 밀린 일이 없다"는 뜻이다.
 * - 아직 세지 않았을 때
 * - 세지 못했을 때 (예: DB 장애)
 * - 마지막으로 센 뒤 오래 지났을 때 (maxStalenessMs). 세는 작업이 멈추거나 늦어진 경우다.
 *   이 검사가 없으면 세는 작업이 멈춘 동안 마지막 값("밀린 일 없음")이 계속 보인다.
 *
 * 왜 주기마다 세어 두는가: 지표를 읽을 때마다 DB를 읽으면, DB가 느릴 때 지표를 읽는 쪽도 함께 멈춘다.
 * 감시는 장애 때 가장 필요하다. 그래서 세는 일(주기 작업)과 읽는 일(메모리의 값)을 나눈다.
 * 기다린 시간은 읽는 시점에 계산한다. 그래서 세는 주기 사이에도 값이 자란다.
 *
 * 이 주기 작업은 서버마다 실행된다. DB를 읽기만 하므로 안전하다. 서버가 여러 대면 모든 서버가 같은 값을 낸다.
 *
 * 게이지(Gauge): 지금의 값을 보여 주는 지표다. 오르기도 하고 내리기도 한다 (예: 밀린 일의 수).
 * MeterBinder: Spring Boot가 지표 저장소(MeterRegistry)를 만든 뒤에 bindTo를 불러 준다.
 */
@Component
class BacklogMetrics(
    sources: List<BacklogSource>,
    /** 마지막으로 센 값을 믿는 시간. 이 시간이 지나도록 다시 세지 못하면 값을 "모름"으로 낸다. */
    @Value("\${monitoring.backlog.max-staleness-ms:60000}") maxStalenessMs: Long,
) : MeterBinder {

    private val log = LoggerFactory.getLogger(BacklogMetrics::class.java)

    private val probes: List<Probe> = sources.map { Probe(it, TimeUnit.MILLISECONDS.toNanos(maxStalenessMs)) }

    init {
        // 이름이 같으면 지표 저장소가 두 번째 큐를 조용히 버린다. 그 실수를 서버가 시작할 때 잡는다.
        val duplicated = sources.groupBy { it.queue }.filterValues { it.size > 1 }.keys
        require(duplicated.isEmpty()) { "BacklogSource의 queue 이름이 겹칩니다: $duplicated" }
    }

    override fun bindTo(registry: MeterRegistry) {
        for (probe in probes) {
            Gauge.builder(SIZE, probe) { it.size() }
                .tag(QUEUE_TAG, probe.source.queue)
                .description("밀린 일의 수")
                .register(registry)
            // TimeGauge: 시간을 재는 게이지. 값의 단위(초)를 알려 주면 지표 저장소가 자기 단위로 바꿔서 내보낸다.
            TimeGauge.builder(OLDEST_AGE, probe, TimeUnit.SECONDS) { it.oldestAgeSeconds() }
                .tag(QUEUE_TAG, probe.source.queue)
                .description("가장 오래 기다린 일이 기다린 시간. 밀린 일이 없으면 0")
                .register(registry)
        }
    }

    /**
     * 모든 큐의 밀린 일을 센다.
     * 한 큐를 세지 못해도 나머지 큐는 센다. 세지 못한 큐의 값은 "모름"이 된다.
     * 테스트는 initial-delay를 길게 잡아 자동 실행을 막고, 이 메서드를 직접 부른다.
     */
    @Scheduled(
        fixedDelayString = "\${monitoring.backlog.fixed-delay-ms:15000}",
        initialDelayString = "\${monitoring.backlog.initial-delay-ms:5000}",
    )
    fun sample() {
        for (probe in probes) {
            try {
                probe.record(probe.source.measure())
            } catch (e: Exception) {
                // 지난번 값을 남기지 않는다. 남기면 세지 못하는 동안 "밀린 일 없음"으로 보일 수 있다.
                probe.clear()
                log.warn("밀린 일을 세지 못함. 다음 주기에 다시 센다: queue={}, cause={}", probe.source.queue, e.toString())
            }
        }
    }

    /** 한 큐의 마지막 측정 결과. 지표가 이 값을 읽는다. */
    private class Probe(val source: BacklogSource, private val maxStalenessNanos: Long) {

        /** 마지막으로 센 결과와 센 시점. 아직 세지 않았거나 세지 못했으면 null이다. */
        private val latest = AtomicReference<Measured?>(null)

        fun record(backlog: Backlog) = latest.set(Measured(backlog, System.nanoTime()))

        fun clear() = latest.set(null)

        /** 믿을 수 있는 값. 값이 없거나 센 뒤 오래 지났으면 null이다. */
        private fun fresh(): Backlog? {
            val measured = latest.get() ?: return null
            // nanoTime: 흐른 시간을 잰다. 서버의 시계를 고쳐도 영향을 받지 않는다.
            return if (System.nanoTime() - measured.atNanos > maxStalenessNanos) null else measured.backlog
        }

        fun size(): Double = fresh()?.size?.toDouble() ?: Double.NaN

        fun oldestAgeSeconds(now: LocalDateTime = LocalDateTime.now()): Double {
            val backlog = fresh() ?: return Double.NaN
            val oldest = backlog.oldestCreatedAt ?: return 0.0
            // 다른 서버가 방금 넣은 일은 시계 차이로 미래의 시각일 수 있다. 음수를 내지 않는다.
            return Duration.between(oldest, now).toMillis().coerceAtLeast(0) / 1000.0
        }
    }

    private class Measured(val backlog: Backlog, val atNanos: Long)

    companion object {
        /** 밀린 일의 수. */
        const val SIZE = "backlog.size"

        /** 가장 오래 기다린 일이 기다린 시간(초). */
        const val OLDEST_AGE = "backlog.oldest.age"

        /** 큐를 구분하는 태그의 이름. */
        const val QUEUE_TAG = "queue"
    }
}
