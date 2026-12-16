package io.github.qkqnfld.information_management.common

import io.github.qkqnfld.information_management.common.messaging.MessagePublisher
import io.github.qkqnfld.information_management.common.messaging.Outbox
import io.github.qkqnfld.information_management.common.messaging.OutboxMessage
import io.github.qkqnfld.information_management.common.messaging.OutboxMessageRepository
import io.github.qkqnfld.information_management.common.messaging.OutboxRelay
import io.github.qkqnfld.information_management.common.messaging.OutgoingMessage
import org.junit.jupiter.api.BeforeEach
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * 보낼 편지함(Outbox)과 전달자(OutboxRelay) 테스트.
 *
 * 브로커 발행(MessagePublisher)만 가짜로 바꾼다. 그래서 브로커 장애와 메시지별 실패를 흉내 낼 수 있다.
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

    /** 가짜 브로커가 큐에 넣지 못하는 메시지의 본문. */
    private val rejectedPayloads = mutableSetOf<String>()

    /** 가짜 브로커가 받은 메시지의 본문. 받은 순서대로 쌓인다. 큐에 넣지 못한 메시지도 포함한다. */
    private val sentPayloads = mutableListOf<String>()

    /**
     * 전달자는 보낼 때가 된 메시지를 모두 보낸다. 다른 테스트가 남긴 메시지가 섞이지 않게 테이블을 비운다.
     * 가짜 브로커는 rejectedPayloads에 든 메시지만 실패로 답하고, 나머지는 성공으로 답한다.
     */
    @BeforeEach
    fun setUp() {
        outboxMessageRepository.deleteAll()
        brokerIsUp()
    }

    // ==================== 메시지 넣기 ====================

    @Test
    fun `트랜잭션 안에서 넣은 메시지는 전달자가 브로커로 보내고 보냄으로 표시한다`() {
        addInTransaction("첫 번째")

        // 넣기만 해서는 브로커로 나가지 않는다
        verify(messagePublisher, never()).publishAll(any())
        assertEquals(listOf("첫 번째"), unpublishedPayloads())

        outboxRelay.relay()

        verify(messagePublisher).publishAll(listOf(OutgoingMessage(QUEUE, "첫 번째")))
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
        verify(messagePublisher, never()).publishAll(any())
    }

    @Test
    fun `트랜잭션 밖에서는 메시지를 넣을 수 없다`() {
        // 트랜잭션 없이 넣으면 도메인의 변경과 따로 저장된다. 그 실수를 예외로 막는다 (Propagation.MANDATORY).
        assertFailsWith<IllegalTransactionStateException> {
            outbox.add(QUEUE, "트랜잭션 없음")
        }

        assertEquals(0, outboxMessageRepository.count())
    }

    // ==================== 전달 ====================

    @Test
    fun `넣은 순서대로 한 번에 보낸다`() {
        addInTransaction("1번", "2번", "3번")

        outboxRelay.relay()

        assertEquals(listOf("1번", "2번", "3번"), sentPayloads)
        // 세 메시지를 한 번의 호출로 보낸다
        verify(messagePublisher).publishAll(any())
    }

    @Test
    fun `이미 보낸 메시지는 다시 보내지 않는다`() {
        addInTransaction("한 번만")

        outboxRelay.relay()
        outboxRelay.relay()

        assertEquals(listOf("한 번만"), sentPayloads)
    }

    @Test
    fun `한 묶음보다 많은 메시지도 한 번의 전달로 모두 보낸다`() {
        val count = Outbox.BATCH_SIZE + 5
        addInTransaction(*Array(count) { "메시지 $it" })

        outboxRelay.relay()

        assertEquals(count, sentPayloads.size)
        assertEquals(emptyList(), unpublishedPayloads())
    }

    // ==================== 브로커에 접속할 수 없는 경우 ====================

    @Test
    fun `브로커에 접속할 수 없으면 메시지가 그대로 남고 다음 전달에서 바로 나간다`() {
        addInTransaction("브로커 장애 중")
        doThrow(RuntimeException("broker down")).whenever(messagePublisher).publishAll(any())

        outboxRelay.relay()
        assertEquals(listOf("브로커 장애 중"), unpublishedPayloads())
        // 메시지의 문제가 아니다. 실패 횟수를 세지 않고 다음 시도 시각도 미루지 않는다.
        assertEquals(0, onlyMessage().attempts)

        brokerIsUp()
        outboxRelay.relay()

        assertEquals(listOf("브로커 장애 중"), sentPayloads)
        assertEquals(emptyList(), unpublishedPayloads())
    }

    // ==================== 브로커가 큐에 넣지 못한 메시지 ====================

    @Test
    fun `한 메시지를 보내지 못해도 뒤의 메시지는 나간다`() {
        addInTransaction("1번", "2번", "3번")
        rejectedPayloads += "2번"

        outboxRelay.relay()

        // 2번만 남는다. 2번이 3번을 막지 않는다.
        assertEquals(listOf("2번"), unpublishedPayloads())
        assertEquals(listOf("1번", "2번", "3번"), sentPayloads)
    }

    @Test
    fun `보내지 못한 메시지는 다음 시도 시각 전에는 다시 보내지 않고 그 시각이 지나면 다시 보낸다`() {
        addInTransaction("큐가 없는 메시지")
        rejectedPayloads += "큐가 없는 메시지"
        outboxRelay.relay()

        // 바로 다시 전달해도 이 메시지는 읽지 않는다
        outboxRelay.relay()
        assertEquals(listOf("큐가 없는 메시지"), sentPayloads)

        // 원인을 고쳤고(예: 큐를 만들었다) 다음 시도 시각이 지났다
        rejectedPayloads.clear()
        outbox.publishPending(now = Instant.now().plus(Duration.ofMinutes(1)))

        assertEquals(listOf("큐가 없는 메시지", "큐가 없는 메시지"), sentPayloads)
        assertEquals(emptyList(), unpublishedPayloads())
    }

    @Test
    fun `보내지 못하는 메시지가 한 묶음을 가득 채워도 뒤의 메시지는 나간다`() {
        // 보낼 수 없는 메시지가 앞에 한 묶음만큼 있다. 이 메시지들이 매번 먼저 읽히면 뒤의 메시지는 영원히 나가지 못한다.
        val rejected = Array(Outbox.BATCH_SIZE) { "보낼 수 없는 메시지 $it" }
        rejectedPayloads += rejected
        addInTransaction(*rejected)
        addInTransaction("뒤에 온 메시지")

        outboxRelay.relay()

        assertEquals(rejected.toList(), unpublishedPayloads())
        assertEquals("뒤에 온 메시지", sentPayloads.last())
    }

    @Test
    fun `실패가 이어지면 다시 보내는 간격을 두 배씩 늘리고 5분을 넘기지 않는다`() {
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val message = OutboxMessage(destination = QUEUE, payload = "계속 실패", createdAt = now)

        val delays = List(8) {
            message.markFailed(now)
            Duration.between(now, message.nextAttemptAt).seconds
        }

        assertEquals(listOf(10L, 20L, 40L, 80L, 160L, 300L, 300L, 300L), delays)
        assertEquals(8, message.attempts)
    }

    // ==================== 도우미 ====================

    /** 가짜 브로커를 정상 상태로 만든다. 받은 메시지를 기록하고, rejectedPayloads에 든 메시지만 실패로 답한다. */
    private fun brokerIsUp() {
        doAnswer { invocation ->
            invocation.getArgument<List<OutgoingMessage>>(0).map { message ->
                sentPayloads += message.payload
                if (message.payload in rejectedPayloads) {
                    Result.failure(RuntimeException("NO_ROUTE"))
                } else {
                    Result.success(Unit)
                }
            }
        }.whenever(messagePublisher).publishAll(any())
    }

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

    private fun onlyMessage(): OutboxMessage = outboxMessageRepository.findAll().single()

    companion object {
        private const val QUEUE = "test.queue"
    }
}
