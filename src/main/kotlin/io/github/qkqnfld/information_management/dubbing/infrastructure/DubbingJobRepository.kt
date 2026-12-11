package io.github.qkqnfld.information_management.dubbing.infrastructure

import io.github.qkqnfld.information_management.dubbing.domain.DubbingJob
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.LocalDateTime

interface DubbingJobRepository : JpaRepository<DubbingJob, Long> {

    /** 소유권 확인을 겸하는 단건 조회: 남의 작업이면 (있어도) null을 돌려준다. */
    fun findByIdAndMemberId(id: Long, memberId: Long): DubbingJob?

    fun findAllByMemberId(memberId: Long, pageable: Pageable): Page<DubbingJob>

    /** 탈퇴한 회원의 작업 전체 (데이터 정리용) */
    fun findAllByMemberId(memberId: Long): List<DubbingJob>

    /**
     * 폴링이 처리할 다음 작업 하나를 가져오고 그 행을 잠근다.
     * 평소의 작업은 메시지가 시작시킨다. 이 쿼리는 메시지가 빠져서 오래 멈춘 작업만 찾는다 (메시지 큐 실습 3단계).
     * 대상:
     * - PENDING인 채로 오래 아무 일도 없던 작업. 마지막 활동은 마지막 시도를 시작한 시각이다 (시도한 적이 없으면 접수 시각).
     * - 처리 도중 서버가 멈춰 PROCESSING에 오래 남은 작업.
     *
     * - for update: 트랜잭션이 끝날 때까지 이 행을 다른 트랜잭션이 바꾸지 못하게 잠근다.
     * - skip locked: 이미 잠긴 행은 기다리지 않고 건너뛴다.
     *   서버를 여러 대로 늘려도 Worker들이 같은 작업을 중복 처리하지 않는다.
     * JPQL에는 skip locked 문법이 없어 PostgreSQL 네이티브 쿼리로 쓴다.
     */
    @Query(
        value = """
            select * from dubbing_jobs
            where (status = 'PENDING' and coalesce(started_at, created_at) <= :pendingIdleBefore)
               or (status = 'PROCESSING' and started_at < :staleBefore)
            order by id
            limit 1
            for update skip locked
        """,
        nativeQuery = true,
    )
    fun findNextForProcessing(
        @Param("pendingIdleBefore") pendingIdleBefore: LocalDateTime,
        @Param("staleBefore") staleBefore: LocalDateTime,
    ): DubbingJob?

    /**
     * 메시지로 받은 작업 id로 대기 중(PENDING)인 작업을 가져오고 그 행을 잠근다 (메시지 큐 실습 2단계).
     * 작업이 없거나, 폴링이나 다른 서버가 이미 가져가서 PENDING이 아니면 null을 돌려준다.
     *
     * 이 쿼리에는 skip locked가 없다. 다른 트랜잭션이 이 행을 잠그고 있으면 그 트랜잭션이 끝날 때까지 기다린다.
     * 기다린 뒤에 PostgreSQL이 조건(status = 'PENDING')을 다시 확인한다.
     * 그 사이에 상태가 바뀌었으면 결과에서 빠진다. 그래서 한 작업을 두 곳이 함께 가져가지 못한다.
     */
    @Query(
        value = "select * from dubbing_jobs where id = :id and status = 'PENDING' for update",
        nativeQuery = true,
    )
    fun findPendingByIdForUpdate(@Param("id") id: Long): DubbingJob?

    /**
     * 메시지로 받은 작업 id로 아직 끝나지 않은(PENDING 또는 PROCESSING) 작업을 가져오고 그 행을 잠근다.
     * 브로커가 다시 전달한 메시지에만 쓴다 (메시지 큐 실습 3단계).
     * 그 메시지를 먼저 받은 서버가 처리 도중 멈췄을 수 있으므로, PROCESSING인 작업도 가져온다.
     */
    @Query(
        value = "select * from dubbing_jobs where id = :id and status in ('PENDING', 'PROCESSING') for update",
        nativeQuery = true,
    )
    fun findUnfinishedByIdForUpdate(@Param("id") id: Long): DubbingJob?
}
