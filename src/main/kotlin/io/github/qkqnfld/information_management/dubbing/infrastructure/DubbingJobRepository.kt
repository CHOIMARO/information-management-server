package io.github.qkqnfld.information_management.dubbing.infrastructure

import io.github.qkqnfld.information_management.common.monitoring.Backlog
import io.github.qkqnfld.information_management.dubbing.domain.DubbingJob
import io.github.qkqnfld.information_management.dubbing.domain.DubbingJobStatus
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
     * 점검용. 메시지가 빠져서 오래 멈춘 작업의 id를 오래된 것부터 찾는다 (메시지 큐 실습 4단계).
     * 대상:
     * - PENDING인 채로 오래 아무 일도 없던 작업. 마지막 활동은 마지막 시도를 시작한 시각이다 (시도한 적이 없으면 접수 시각).
     * - 처리 도중 서버가 멈춰 PROCESSING에 오래 남은 작업.
     *
     * 행을 잠그지 않는다. 여기서는 작업을 가져가지 않고 id만 읽는다.
     * 작업을 가져갈 때의 잠금은 메시지를 받은 쪽이 건다 (findClaimableByIdForUpdate).
     */
    @Query(
        value = """
            select id from dubbing_jobs
            where (status = 'PENDING' and coalesce(started_at, created_at) <= :pendingIdleBefore)
               or (status = 'PROCESSING' and started_at < :staleBefore)
            order by id
            limit :limit
        """,
        nativeQuery = true,
    )
    fun findStuckJobIds(
        @Param("pendingIdleBefore") pendingIdleBefore: LocalDateTime,
        @Param("staleBefore") staleBefore: LocalDateTime,
        @Param("limit") limit: Int,
    ): List<Long>

    /**
     * 메시지로 받은 작업 id로 지금 가져갈 수 있는 작업을 찾고 그 행을 잠근다.
     * 가져갈 수 있는 작업: 대기 중(PENDING)인 작업, 또는 처리 도중 서버가 멈춰 PROCESSING에 오래 남은 작업.
     * 작업이 없거나 다른 서버가 처리하는 중이면 null을 돌려준다.
     *
     * for update: 트랜잭션이 끝날 때까지 이 행을 다른 트랜잭션이 바꾸지 못하게 잠근다.
     * 다른 트랜잭션이 이 행을 잠그고 있으면 그 트랜잭션이 끝날 때까지 기다린다.
     * 기다린 뒤에 PostgreSQL이 조건을 다시 확인한다. 그 사이에 상태가 바뀌었으면 결과에서 빠진다.
     * 그래서 같은 작업의 메시지를 두 서버가 함께 받아도 한 서버만 작업을 가져간다.
     */
    @Query(
        value = """
            select * from dubbing_jobs
            where id = :id
              and (status = 'PENDING' or (status = 'PROCESSING' and started_at < :staleBefore))
            for update
        """,
        nativeQuery = true,
    )
    fun findClaimableByIdForUpdate(
        @Param("id") id: Long,
        @Param("staleBefore") staleBefore: LocalDateTime,
    ): DubbingJob?

    /**
     * 메시지로 받은 작업 id로 아직 끝나지 않은(PENDING 또는 PROCESSING) 작업을 가져오고 그 행을 잠근다.
     * 브로커가 다시 전달한 메시지에만 쓴다 (메시지 큐 실습 3단계).
     * 그 메시지를 먼저 받은 서버가 처리 도중 멈췄을 수 있으므로, 방금 PROCESSING이 된 작업도 가져온다.
     */
    @Query(
        value = "select * from dubbing_jobs where id = :id and status in ('PENDING', 'PROCESSING') for update",
        nativeQuery = true,
    )
    fun findUnfinishedByIdForUpdate(@Param("id") id: Long): DubbingJob?

    /**
     * 주어진 상태에 있는 작업의 수와 그 가운데 가장 먼저 접수한 시각 (지표용, DubbingJobBacklog).
     * select new: 조회한 값으로 Backlog를 바로 만든다. 엔티티를 읽어 오지 않는다.
     */
    @Query(
        """
            select new io.github.qkqnfld.information_management.common.monitoring.Backlog(count(j), min(j.createdAt))
            from DubbingJob j
            where j.status in :statuses
        """,
    )
    fun measureBacklog(@Param("statuses") statuses: Collection<DubbingJobStatus>): Backlog
}
