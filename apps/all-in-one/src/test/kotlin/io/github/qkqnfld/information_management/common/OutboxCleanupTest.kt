package io.github.qkqnfld.information_management.common

import io.github.qkqnfld.information_management.common.messaging.Outbox
import io.github.qkqnfld.information_management.common.messaging.OutboxMessage
import io.github.qkqnfld.information_management.common.messaging.OutboxMessageRepository
import org.junit.jupiter.api.AfterEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.repository.findByIdOrNull
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * 보낼 편지함 정리 테스트.
 * "언제 도는가"(OutboxCleanupScheduler)와 "무엇을 하는가"(Outbox)는 다른 클래스에 있다.
 * 스케줄(새벽 4시 30분)을 기다릴 수는 없다. 그래서 일의 내용인 Outbox의 메서드를 직접 부른다.
 * 보관 기간은 기본값(7일)이다.
 */
@SpringBootTest
class OutboxCleanupTest {

    @Autowired
    private lateinit var outbox: Outbox

    @Autowired
    private lateinit var outboxMessageRepository: OutboxMessageRepository

    private val savedIds = mutableListOf<Long>()

    /** 이 테스트가 만든 행을 지운다. 남겨 두면 다른 테스트의 전달자가 그 메시지를 보낸다. */
    @AfterEach
    fun tearDown() {
        outboxMessageRepository.deleteAllByIdInBatch(savedIds)
    }

    @Test
    fun `보낸 지 보관 기간이 지난 메시지만 지운다`() {
        val now = Instant.now()
        val publishedLongAgo = save(createdAt = now.minus(Duration.ofDays(8)), publishedAt = now.minus(Duration.ofDays(8)))
        val publishedRecently = save(createdAt = now.minus(Duration.ofDays(6)), publishedAt = now.minus(Duration.ofDays(6)))

        outbox.deleteOldPublished()

        assertNull(outboxMessageRepository.findByIdOrNull(publishedLongAgo.id), "보낸 지 8일이 지난 메시지는 지워야 한다")
        assertNotNull(outboxMessageRepository.findByIdOrNull(publishedRecently.id), "보낸 지 6일인 메시지는 남아야 한다")
    }

    @Test
    fun `아직 보내지 않은 메시지는 오래되어도 지우지 않는다`() {
        // 브로커가 오래 꺼져 있어서 30일 동안 나가지 못한 메시지다. 전달자가 보내야 하므로 지우면 안 된다.
        val unpublished = save(createdAt = Instant.now().minus(Duration.ofDays(30)), publishedAt = null)

        outbox.deleteOldPublished()

        assertNotNull(outboxMessageRepository.findByIdOrNull(unpublished.id), "보내지 않은 메시지는 남아야 한다")
    }

    @Test
    fun `오래전에 만들었어도 최근에 보낸 메시지는 지우지 않는다`() {
        // 기준은 만든 시각이 아니라 보낸 시각이다
        val now = Instant.now()
        val publishedLate = save(createdAt = now.minus(Duration.ofDays(30)), publishedAt = now.minus(Duration.ofDays(1)))

        outbox.deleteOldPublished()

        assertNotNull(outboxMessageRepository.findByIdOrNull(publishedLate.id), "보낸 지 1일인 메시지는 남아야 한다")
    }

    private fun save(createdAt: Instant, publishedAt: Instant?): OutboxMessage {
        val message = OutboxMessage(destination = "test.cleanup", payload = "정리 테스트", createdAt = createdAt)
        publishedAt?.let { message.markPublished(it) }
        return outboxMessageRepository.save(message).also { savedIds += it.id }
    }
}
