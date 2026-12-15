package io.github.qkqnfld.information_management.common.cleanup

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration

/**
 * 많은 행을 조각으로 나눠서 지운다. 정리 작업(만료된 refresh 토큰, 보낸 지 오래된 메시지)이 함께 쓴다.
 *
 * 조각: 한 번의 트랜잭션으로 지우는 행들 (최대 cleanup.chunk-size개).
 *
 * 풀려는 문제: 지울 행을 delete 한 문장으로 지우면 트랜잭션의 길이가 행의 수에 비례한다.
 * 긴 트랜잭션은 세 가지가 나쁘다.
 * 1. 중간에 실패하면 전부 되돌아간다. 다음 실행은 더 많은 행으로 처음부터 시작한다.
 * 2. PostgreSQL은 열려 있는 트랜잭션이 볼 수도 있는 옛 행을 청소(vacuum)하지 못한다. 모든 테이블이 영향을 받는다.
 * 3. 실행 시간에 한도가 없다. 주기 작업의 잠금은 "최대 시간이 실제 실행 시간보다 훨씬 길다"는 전제에 기댄다 (SchedulerLockConfig).
 *
 * 해결: 조각마다 트랜잭션을 하나 열고 닫는다. 조각 하나가 실패해도 앞에서 지운 조각은 남는다.
 * 전체 시간은 줄지 않는다. 줄어드는 것은 트랜잭션 하나의 길이다. 행이 늘어도 조각의 길이는 그대로다.
 *
 * 역할의 구분:
 * - 언제 시작하는가, 어느 프로그램이 하는가: ~Scheduler (:worker)
 * - 무엇을 지우는가 (기준 시각, 보관 기간): 부르는 쪽 (AuthService, Outbox)
 * - 어떻게 나누는가 (조각의 크기, 시간 한도, 트랜잭션): 이 클래스
 * - 조각 하나를 지우는 SQL: 리포지토리
 *
 * 트랜잭션을 @Transactional이 아니라 TransactionTemplate으로 연다.
 * TransactionTemplate: 코드로 트랜잭션을 여닫는 도구다. execute { } 안이 트랜잭션 하나다.
 * @Transactional은 메서드 하나가 트랜잭션 하나다. 반복문의 한 바퀴를 트랜잭션으로 만들려면 그 한 바퀴를 다른 빈의 메서드로 빼야 한다
 * (같은 클래스의 메서드를 부르면 프록시를 거치지 않아서 @Transactional이 적용되지 않는다).
 *
 * PROPAGATION_REQUIRES_NEW: 부르는 쪽에 트랜잭션이 있어도 조각은 항상 새 트랜잭션에서 실행한다.
 * 기본값(REQUIRED)이면 부르는 쪽의 트랜잭션에 합쳐진다. 그러면 모든 조각이 한 트랜잭션이 되어 나눈 의미가 없어진다.
 */
@Component
class ChunkedDeleter(
    transactionManager: PlatformTransactionManager,
    /** 조각 하나가 지우는 행의 최대 수. */
    @Value("\${cleanup.chunk-size:1000}") private val chunkSize: Int,
    /** 정리 작업 하나가 쓸 수 있는 시간. 넘으면 멈추고, 남은 행은 다음 실행이 지운다. */
    @Value("\${cleanup.max-duration:10m}") private val maxDuration: Duration,
) {

    private val log = LoggerFactory.getLogger(ChunkedDeleter::class.java)

    private val newTransaction = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    init {
        require(chunkSize > 0) { "cleanup.chunk-size는 1 이상이어야 합니다: $chunkSize" }
    }

    /**
     * 지울 행이 남지 않을 때까지 조각을 반복해서 지운다.
     *
     * 끝나는 경우는 셋이다.
     * 1. 조각이 한도보다 적게 지웠다. 지울 행이 더 없다.
     *    (다른 트랜잭션이 잠근 행을 건너뛴 경우에도 적게 지운다. 그 행은 다음 실행이 지운다.)
     * 2. 시간 한도(cleanup.max-duration)를 넘었다. 멈추고 경고를 남긴다. 남은 행은 다음 실행이 지운다.
     * 3. 조각이 예외를 던졌다. 예외를 그대로 던진다. 그때까지 지운 조각은 이미 커밋되어 남는다.
     *
     * 부르는 쪽은 기준 시각을 한 번만 정하고 모든 조각에 같은 값을 쓴다.
     * 조각마다 "지금"을 다시 읽으면 지우는 동안 조건에 맞는 행이 계속 늘어난다.
     *
     * @param name 로그에 쓰는 이름 (예: refresh-tokens)
     * @param deleteChunk 조각 하나를 지운다. 받은 수(limit)까지만 지우고, 지운 행의 수를 돌려준다
     * @return 지운 행의 수
     */
    fun deleteAll(name: String, deleteChunk: (limit: Int) -> Int): Long {
        val startedAt = System.nanoTime()
        var total = 0L
        var chunks = 0
        while (true) {
            val deleted = newTransaction.execute { deleteChunk(chunkSize) } ?: 0
            total += deleted
            chunks++
            if (deleted < chunkSize) break

            val elapsed = Duration.ofNanos(System.nanoTime() - startedAt)
            if (elapsed >= maxDuration) {
                log.warn(
                    "{}: 시간 한도({})를 넘어서 정리를 멈춤. 남은 행은 다음 실행이 지운다: deleted={}, chunks={}",
                    name, maxDuration, total, chunks,
                )
                break
            }
        }
        log.debug(
            "{}: deleted={}, chunks={}, elapsedMs={}",
            name, total, chunks, Duration.ofNanos(System.nanoTime() - startedAt).toMillis(),
        )
        return total
    }
}
