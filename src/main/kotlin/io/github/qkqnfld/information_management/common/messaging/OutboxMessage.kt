package io.github.qkqnfld.information_management.common.messaging

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.LocalDateTime

/**
 * 보낼 편지함에 든 메시지 하나. 브로커로 보낼 메시지를 DB에 기록한 것이다.
 *
 * Outbox.add가 도메인의 변경과 같은 트랜잭션에서 이 행을 만든다.
 * OutboxRelay가 이 행을 읽어 브로커로 보내고 markPublished로 표시한다.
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

    /** 브로커로 보낸 메시지에 표시한다. 표시한 메시지는 전달자가 다시 읽지 않는다. */
    fun markPublished(now: LocalDateTime = LocalDateTime.now()) {
        publishedAt = now
    }
}
