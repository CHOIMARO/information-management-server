package io.github.qkqnfld.information_management.common

import io.github.qkqnfld.information_management.common.messaging.MessagePublisher
import io.github.qkqnfld.information_management.common.messaging.Outbox
import io.github.qkqnfld.information_management.common.messaging.OutboxMessageRepository
import io.github.qkqnfld.information_management.common.messaging.OutboxRelay
import org.junit.jupiter.api.BeforeEach
import org.mockito.kotlin.any
import org.mockito.kotlin.doNothing
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * 보낼 편지함(Outbox)과 전달자(OutboxRelay) 테스트.
 *
 * 브로커 발행(MessagePublisher)만 가짜로 바꾼다. 그래서 브로커 장애를 흉내 낼 수 있다.
 * 전달자의 자동 실행은 테스트 설정에서 꺼 두었다. 테스트가 relay()를 직접 불러 전달 시점을 통제한다.
 * 진짜 브로커까지 가는 흐름은 DubbingJobMessagingTest가 검증한다.
 */
@SpringBootTest
class OutboxTest {

    @Autowired
    private lateinit var outbox: Outbox

    @Autowired
    private lateinit var outboxRelay: OutboxRelay

    @Autowired
    private lateinit var outboxMessageRepository: OutboxMessageRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @MockitoBean
    private lateinit var messagePublisher: MessagePublisher

    /** 전달자는 아직 보내지 않은 메시지를 모두 보낸다. 다른 테스트가 남긴 메시지가 섞이지 않게 테이블을 비운다. */
    @BeforeEach
    fun setUp() {
        outboxMessageRepository.deleteAll()
    }

    @Test
    fun `트랜잭션 안에서 넣은 메시지는 전달자가 브로커로 보내고 보냄으로 표시한다`() {
        addInTransaction("첫 번째")

        // 넣기만 해서는 브로커로 나가지 않는다
        verify(messagePublisher, never()).publish(any(), any())
        assertEquals(listOf("첫 번째"), unpublishedPayloads())

        outboxRelay.relay()

        verify(messagePublisher).publish(QUEUE, "첫 번째")
        assertEquals(emptyList(), unpublishedPayloads())
    }

    @Test
    fun `트랜잭션이 롤백되면 메시지도 남지 않는다`() {
        assertFailsWith<IllegalStateException> {
            inTransaction {
                outbox.add(QUEUE, "롤백될 메시지")
                throw IllegalStateException("메시지를 넣은 뒤에 도메인의 변경이 실패했다")
            }
        }

        assertEquals(0, outboxMessageRepository.count())
        outboxRelay.relay()
        verify(messagePublisher, never()).publish(any(), any())
    }

    @Test
    fun `트랜잭션 밖에서는 메시지를 넣을 수 없다`() {
        // 트랜잭션 없이 넣으면 도메인의 변경과 따로 저장된다. 그 실수를 예외로 막는다 (Propagation.MANDATORY).
        assertFailsWith<IllegalTransactionStateException> {
            outbox.add(QUEUE, "트랜잭션 없음")
        }

        assertEquals(0, outboxMessageRepository.count())
    }

    @Test
    fun `브로커로 보내지 못한 메시지는 남아 있다가 다음 전달에서 나간다`() {
        addInTransaction("브로커 장애 중")
        doThrow(RuntimeException("broker down")).whenever(messagePublisher).publish(any(), any())

        outboxRelay.relay()
        assertEquals(listOf("브로커 장애 중"), unpublishedPayloads())

        // 브로커가 돌아왔다
        doNothing().whenever(messagePublisher).publish(any(), any())
        outboxRelay.relay()

        verify(messagePublisher, times(2)).publish(QUEUE, "브로커 장애 중")
        assertEquals(emptyList(), unpublishedPayloads())
    }

    @Test
    fun `보내다가 실패하면 앞에서 보낸 메시지만 표시하고 나머지는 다음에 보낸다`() {
        addInTransaction("1번", "2번", "3번")
        // 1번은 나가고, 2번을 보낼 때 브로커가 끊긴다
        doNothing().doThrow(RuntimeException("broker down")).whenever(messagePublisher).publish(any(), any())

        outboxRelay.relay()
        assertEquals(listOf("2번", "3번"), unpublishedPayloads())

        doNothing().whenever(messagePublisher).publish(any(), any())
        outboxRelay.relay()

        assertEquals(emptyList(), unpublishedPayloads())
        // 넣은 순서대로 나간다. 1번은 한 번만 나간다.
        inOrder(messagePublisher) {
            verify(messagePublisher).publish(QUEUE, "1번")
            verify(messagePublisher, times(2)).publish(QUEUE, "2번")
            verify(messagePublisher).publish(QUEUE, "3번")
        }
        verify(messagePublisher, times(1)).publish(QUEUE, "1번")
    }

    @Test
    fun `이미 보낸 메시지는 다시 보내지 않는다`() {
        addInTransaction("한 번만")

        outboxRelay.relay()
        outboxRelay.relay()

        verify(messagePublisher, times(1)).publish(QUEUE, "한 번만")
    }

    @Test
    fun `한 묶음보다 많은 메시지도 한 번의 전달로 모두 보낸다`() {
        val count = Outbox.BATCH_SIZE + 5
        addInTransaction(*Array(count) { "메시지 $it" })

        outboxRelay.relay()

        verify(messagePublisher, times(count)).publish(eq(QUEUE), any())
        assertEquals(emptyList(), unpublishedPayloads())
    }

    // ==================== 도우미 ====================

    /** 도메인의 Service가 하는 것처럼, 하나의 트랜잭션 안에서 메시지를 넣는다. */
    private fun addInTransaction(vararg payloads: String) {
        inTransaction { payloads.forEach { outbox.add(QUEUE, it) } }
    }

    private fun inTransaction(block: () -> Unit) {
        TransactionTemplate(transactionManager).executeWithoutResult { block() }
    }

    /** 아직 보내지 않은 메시지의 본문. 넣은 순서대로 돌려준다. */
    private fun unpublishedPayloads(): List<String> {
        return outboxMessageRepository.findAll()
            .filter { it.publishedAt == null }
            .sortedBy { it.id }
            .map { it.payload }
    }

    companion object {
        private const val QUEUE = "test.queue"
    }
}
