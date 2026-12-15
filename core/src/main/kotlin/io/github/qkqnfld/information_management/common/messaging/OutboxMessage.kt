package io.github.qkqnfld.information_management.common.messaging

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Duration
import java.time.LocalDateTime

/**
 * 보낼 편지함에 든 메시지 하나. 브로커로 보낼 메시지를 DB에 기록한 것이다.
 *
 * Outbox.add가 도메인의 변경과 같은 트랜잭션에서 이 행을 만든다.
 * Outbox.publishPending이 이 행을 읽어 브로커로 보내고 결과를 기록한다 (markPublished 또는 markFailed).
 * 보낸 행은 바로 지우지 않고 기록으로 남긴다. 보관 기간이 지나면 OutboxCleanupScheduler가 지운다.
 */
@Entity
@Table(name = "outbox_messages")
class OutboxMessage(
    /** 메시지를 받을 곳. RabbitMQ에서는 큐 이름이다. */
    @Column(nullable = false, length = 100)
    val destination: String,

    /** 메시지 본문. */
    @Column(nullable = false, length = 1000)
    val payload: String,

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,

    @Column(nullable = false)
    val createdAt: LocalDateTime = LocalDateTime.now(),
) {

    /** 브로커로 보낸 시각. 아직 보내지 않았으면 null이다. */
    @Column
    var publishedAt: LocalDateTime? = null
        protected set

    /** 보내지 못한 횟수. 재시도 간격을 정할 때 쓴다. */
    @Column(nullable = false)
    var attempts: Int = 0
        protected set

    /**
     * 이 시각이 지나야 보낸다. 처음에는 저장한 시각이라서 바로 보낼 수 있다.
     * 보내지 못하면 뒤로 미룬다. 그동안 전달자는 이 메시지를 읽지 않고 다른 메시지를 보낸다.
     */
    @Column(nullable = false)
    var nextAttemptAt: LocalDateTime = createdAt
        protected set

    /** 브로커로 보낸 메시지에 표시한다. 표시한 메시지는 전달자가 다시 읽지 않는다. */
    fun markPublished(now: LocalDateTime = LocalDateTime.now()) {
        publishedAt = now
    }

    /**
     * 브로커가 이 메시지를 큐에 넣지 못했다. 다음 시도 시각을 뒤로 미룬다.
     * 실패가 이어지면 간격을 두 배씩 늘린다 (지수 백오프). 10초, 20초, 40초, ... 한도는 5분이다.
     * 보낼 수 없는 메시지(예: 큐 이름이 틀림)가 브로커와 로그를 계속 두드리지 않게 한다.
     *
     * 포기하지는 않는다. 메시지를 버리면 "저장한 메시지는 반드시 나간다"는 약속이 깨진다.
     * 원인을 고치면(예: 큐를 만든다) 다음 시도에서 나간다.
     */
    fun markFailed(now: LocalDateTime = LocalDateTime.now()) {
        attempts += 1
        nextAttemptAt = now.plus(backoff(attempts))
    }

    companion object {
        private val BASE_BACKOFF: Duration = Duration.ofSeconds(10)
        private val MAX_BACKOFF: Duration = Duration.ofMinutes(5)

        /** attempts번 실패한 뒤에 기다리는 시간. 1번 → 10초, 2번 → 20초, 3번 → 40초, ... */
        private fun backoff(attempts: Int): Duration {
            val multiplier = 1L shl (attempts - 1).coerceIn(0, 20)
            return BASE_BACKOFF.multipliedBy(multiplier).coerceAtMost(MAX_BACKOFF)
        }
    }
}
