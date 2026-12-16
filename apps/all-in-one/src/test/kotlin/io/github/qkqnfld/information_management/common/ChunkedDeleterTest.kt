package io.github.qkqnfld.information_management.common

import io.github.qkqnfld.information_management.common.cleanup.ChunkedDeleter
import io.github.qkqnfld.information_management.common.messaging.Outbox
import io.github.qkqnfld.information_management.common.messaging.OutboxMessage
import io.github.qkqnfld.information_management.common.messaging.OutboxMessageRepository
import io.github.qkqnfld.information_management.member.application.AuthService
import io.github.qkqnfld.information_management.member.domain.RefreshToken
import io.github.qkqnfld.information_management.member.infrastructure.RefreshTokenRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 정리 작업의 삭제를 조각으로 나누는 부품(ChunkedDeleter)과 조각 하나를 지우는 쿼리의 테스트.
 *
 * 조각: 한 번의 트랜잭션으로 지우는 행들.
 * 실제 설정의 조각은 1000행이다. 테스트는 조각의 크기를 2로 잡은 ChunkedDeleter를 직접 만든다.
 * 그래야 행 몇 개로 "여러 조각"을 만들 수 있다.
 *
 * 정리의 결과(무엇이 지워지고 무엇이 남는가)는 RefreshTokenCleanupTest와 OutboxCleanupTest가 검증한다.
 */
@SpringBootTest
class ChunkedDeleterTest {

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @Autowired
    private lateinit var refreshTokenRepository: RefreshTokenRepository

    @Autowired
    private lateinit var outboxMessageRepository: OutboxMessageRepository

    @Autowired
    private lateinit var authService: AuthService

    @Autowired
    private lateinit var outbox: Outbox

    @Autowired
    private lateinit var jdbcTemplate: JdbcTemplate

    private val savedMessageIds = mutableListOf<Long>()

    /**
     * 다른 테스트가 남긴 "지울 행"을 먼저 지운다. 남아 있으면 조각의 수가 달라진다.
     * expires_at은 순간(timestamptz)이다. 그래서 DB의 시계(now())와 바로 비교한다.
     */
    @BeforeEach
    fun deleteLeftovers() {
        jdbcTemplate.update("delete from refresh_tokens where expires_at < now()")
        outbox.deleteOldPublished()
    }

    @AfterEach
    fun tearDown() {
        outboxMessageRepository.deleteAllByIdInBatch(savedMessageIds)
    }

    @Test
    fun `조각의 크기보다 많은 행을 여러 조각으로 나눠서 모두 지운다`() {
        val tokens = saveExpiredTokens(5)
        val now = Instant.now()
        val chunks = mutableListOf<Int>()

        val deleted = deleter(chunkSize = 2).deleteAll("test") { limit ->
            refreshTokenRepository.deleteExpiredChunk(now, limit).also { chunks += it }
        }

        assertEquals(5, deleted)
        // 마지막 조각이 한도(2)보다 적게 지웠다. 그래서 더 확인하지 않고 끝낸다
        assertEquals(listOf(2, 2, 1), chunks)
        assertEquals(0, remaining(tokens))
    }

    @Test
    fun `지울 행의 수가 조각의 크기로 나누어떨어지면 빈 조각을 한 번 더 확인하고 끝낸다`() {
        val tokens = saveExpiredTokens(4)
        val now = Instant.now()
        val chunks = mutableListOf<Int>()

        deleter(chunkSize = 2).deleteAll("test") { limit ->
            refreshTokenRepository.deleteExpiredChunk(now, limit).also { chunks += it }
        }

        // 두 번째 조각이 한도를 가득 채웠다. 행이 더 남았는지는 한 번 더 지워 봐야 안다
        assertEquals(listOf(2, 2, 0), chunks)
        assertEquals(0, remaining(tokens))
    }

    @Test
    fun `조각 하나가 실패해도 앞에서 지운 조각은 남는다`() {
        val tokens = saveExpiredTokens(5)
        val now = Instant.now()
        var calls = 0

        assertFailsWith<IllegalStateException> {
            deleter(chunkSize = 2).deleteAll("test") { limit ->
                val deleted = refreshTokenRepository.deleteExpiredChunk(now, limit)
                // 두 번째 조각은 행을 지운 뒤에 실패한다
                if (++calls == 2) error("두 번째 조각에서 실패")
                deleted
            }
        }

        // 첫 조각(2행)은 커밋되어 남는다. 실패한 조각(2행)만 되돌아간다.
        // delete 한 문장이었다면 5행이 모두 되돌아간다
        assertEquals(3, remaining(tokens))
    }

    @Test
    fun `시간 한도를 넘으면 멈추고 다시 부르면 가장 오래된 것부터 이어서 지운다`() {
        // tokens[0]이 가장 오래전에 만료된 토큰이다
        val tokens = saveExpiredTokens(5)
        val now = Instant.now()
        // 시간 한도가 0이다. 조각 하나를 지우면 한도를 넘는다
        val limited = deleter(chunkSize = 2, maxDuration = Duration.ZERO)
        val deleteChunk = { limit: Int -> refreshTokenRepository.deleteExpiredChunk(now, limit) }

        assertEquals(2, limited.deleteAll("test", deleteChunk))
        assertEquals(tokens.drop(2).map { it.id }.toSet(), remainingIds(tokens), "가장 오래된 둘을 먼저 지워야 한다")

        assertEquals(2, limited.deleteAll("test", deleteChunk))
        assertEquals(tokens.drop(4).map { it.id }.toSet(), remainingIds(tokens))

        assertEquals(1, limited.deleteAll("test", deleteChunk))
        assertEquals(0, remaining(tokens))
    }

    @Test
    fun `부르는 쪽에 트랜잭션이 있어도 조각은 따로 커밋된다`() {
        val tokens = saveExpiredTokens(3)
        val now = Instant.now()

        TransactionTemplate(transactionManager).execute { outer ->
            deleter(chunkSize = 2).deleteAll("test") { limit -> refreshTokenRepository.deleteExpiredChunk(now, limit) }
            // 바깥 트랜잭션을 되돌린다. 조각이 바깥 트랜잭션에 합쳐졌다면 삭제도 되돌아간다
            outer.setRollbackOnly()
        }

        assertEquals(0, remaining(tokens))
    }

    @Test
    fun `정리 메서드는 트랜잭션 없이 실행하고 부르는 쪽의 트랜잭션과 따로 커밋된다`() {
        val tokens = saveExpiredTokens(3)

        TransactionTemplate(transactionManager).execute { outer ->
            authService.deleteExpiredRefreshTokens()
            outer.setRollbackOnly()
        }
        assertEquals(0, remaining(tokens))

        // 정리 메서드에 트랜잭션이 걸려 있으면 정리가 도는 내내 그 트랜잭션이 열려 있다. 조각으로 나눈 목적과 반대다.
        // 이것은 밖에서 관찰하기 어렵다. 그래서 선언을 확인한다
        for (method in listOf(
            AuthService::class.java.getMethod("deleteExpiredRefreshTokens", Instant::class.java),
            Outbox::class.java.getMethod("deleteOldPublished", Instant::class.java),
        )) {
            assertEquals(
                Propagation.NOT_SUPPORTED,
                method.getAnnotation(Transactional::class.java)?.propagation,
                "${method.declaringClass.simpleName}.${method.name}",
            )
        }
    }

    @Test
    fun `다른 트랜잭션이 잠근 행은 기다리지 않고 건너뛰고 다음 실행이 지운다`() {
        val tokens = saveExpiredTokens(3)
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        // 다른 요청이 토큰 하나를 잠그고 있다 (예: 그 토큰으로 온 재발급 요청)
        val holder = thread {
            TransactionTemplate(transactionManager).execute {
                jdbcTemplate.queryForObject("select id from refresh_tokens where id = ? for update", Long::class.java, tokens[0].id)
                locked.countDown()
                release.await(30, TimeUnit.SECONDS)
            }
        }
        try {
            assertTrue(locked.await(10, TimeUnit.SECONDS), "행을 잠그지 못했다")

            // 잠금을 기다린다면 여기서 시간 안에 끝나지 않는다
            val deleted = CompletableFuture.supplyAsync { authService.deleteExpiredRefreshTokens() }.get(10, TimeUnit.SECONDS)

            assertEquals(2, deleted)
            assertEquals(setOf(tokens[0].id), remainingIds(tokens), "잠긴 행만 남아야 한다")
        } finally {
            release.countDown()
            holder.join()
        }

        assertEquals(1, authService.deleteExpiredRefreshTokens())
        assertEquals(0, remaining(tokens))
    }

    @Test
    fun `보낸 지 오래된 메시지를 오래된 것부터 조각으로 지우고 보내지 않은 메시지는 남긴다`() {
        val now = Instant.now()
        val before = now.minus(Duration.ofDays(7))
        val old10 = saveMessage(createdAt = now.minus(Duration.ofDays(10)), publishedAt = now.minus(Duration.ofDays(10)))
        val old8 = saveMessage(createdAt = now.minus(Duration.ofDays(8)), publishedAt = now.minus(Duration.ofDays(8)))
        val old9 = saveMessage(createdAt = now.minus(Duration.ofDays(9)), publishedAt = now.minus(Duration.ofDays(9)))
        val recent = saveMessage(createdAt = now.minus(Duration.ofDays(1)), publishedAt = now.minus(Duration.ofDays(1)))
        val unpublished = saveMessage(createdAt = now.minus(Duration.ofDays(30)), publishedAt = null)
        val chunk = { TransactionTemplate(transactionManager).execute { outboxMessageRepository.deletePublishedChunk(before, 2) } }

        assertEquals(2, chunk())
        assertNotNull(outboxMessageRepository.findByIdOrNull(old8.id), "가장 오래된 둘(10일, 9일)을 먼저 지워야 한다")
        assertEquals(0, countMessages(old10, old9))

        assertEquals(1, chunk())
        assertEquals(0, chunk())
        assertEquals(0, countMessages(old8))
        assertEquals(2, countMessages(recent, unpublished), "최근에 보낸 메시지와 보내지 않은 메시지는 남아야 한다")
    }

    private fun deleter(chunkSize: Int, maxDuration: Duration = Duration.ofMinutes(10)) =
        ChunkedDeleter(transactionManager, chunkSize, maxDuration)

    /**
     * 만료된 토큰을 만든다. 돌려주는 목록은 만료된 순서다. 앞의 토큰일수록 더 오래전에 만료되었다.
     * 저장은 그 반대 순서로 한다. 저장한 순서와 만료된 순서가 같으면 "오래된 것부터 지운다"를 확인할 수 없다
     * (정렬하지 않아도 저장한 순서대로 읽히기 때문이다).
     */
    private fun saveExpiredTokens(count: Int): List<RefreshToken> {
        val now = Instant.now()
        return (0 until count).reversed().map { index ->
            refreshTokenRepository.save(
                RefreshToken(
                    tokenHash = RefreshToken.hash("chunk-test-${System.nanoTime()}-$index"),
                    memberId = 1L,
                    familyId = UUID.randomUUID().toString(),
                    expiresAt = now.minus(Duration.ofDays((count - index).toLong())),
                ),
            )
        }.sortedBy { it.expiresAt }
    }

    private fun remainingIds(tokens: List<RefreshToken>): Set<Long> =
        refreshTokenRepository.findAllById(tokens.map { it.id }).map { it.id }.toSet()

    private fun remaining(tokens: List<RefreshToken>): Int = remainingIds(tokens).size

    private fun saveMessage(createdAt: Instant, publishedAt: Instant?): OutboxMessage {
        val message = OutboxMessage(destination = "test.cleanup", payload = "조각 삭제 테스트", createdAt = createdAt)
        publishedAt?.let { message.markPublished(it) }
        return outboxMessageRepository.save(message).also { savedMessageIds += it.id }
    }

    private fun countMessages(vararg messages: OutboxMessage): Int =
        outboxMessageRepository.findAllById(messages.map { it.id }).size
}
