package io.github.qkqnfld.information_management.common.messaging

import io.github.qkqnfld.information_management.common.monitoring.Backlog
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.LocalDateTime

interface OutboxMessageRepository : JpaRepository<OutboxMessage, Long> {

    /**
     * 보낼 때가 된 메시지를 오래된 것부터 가져오고 그 행들을 잠근다.
     * 보낼 때가 된 메시지: 아직 보내지 않았고, 다음 시도 시각이 지난 메시지.
     * 보내지 못해서 다음 시도 시각을 미룬 메시지는 그 시각까지 빠진다. 그래서 뒤의 메시지를 막지 않는다.
     *
     * for update: 트랜잭션이 끝날 때까지 이 행들을 다른 트랜잭션이 가져가지 못하게 잠근다.
     * skip locked: 다른 트랜잭션이 이미 잠근 행은 기다리지 않고 건너뛴다.
     * 그래서 서버가 여러 대여도 같은 메시지를 함께 보내지 않고, 서로 기다리지도 않는다.
     */
    @Query(
        value = """
            select * from outbox_messages
            where published_at is null
              and next_attempt_at <= :now
            order by id
            limit :limit
            for update skip locked
        """,
        nativeQuery = true,
    )
    fun findDueForUpdate(@Param("now") now: LocalDateTime, @Param("limit") limit: Int): List<OutboxMessage>

    /**
     * 기준 시각보다 먼저 보낸 메시지를 가장 오래된 것부터 limit개까지 지우고, 지운 행의 수를 돌려준다.
     * 정리 작업의 조각 하나다 (ChunkedDeleter가 트랜잭션을 열고 반복해서 부른다).
     * 아직 보내지 않은 메시지는 지우지 않는다. published_at이 null이면 이 조건에 맞지 않는다.
     *
     * @Modifying: 이 쿼리가 조회가 아니라 변경임을 Spring Data에 알린다.
     * 메서드 이름으로 만드는 삭제(deleteBy...)는 쓰지 않았다. 그 방식은 행을 모두 읽어 온 뒤에 하나씩 지운다.
     * 이 테이블은 메시지마다 행이 생겨서 지울 행이 많다.
     *
     * SQL의 꼴(하위 쿼리, for update skip locked, id = any(array(...)))은 RefreshTokenRepository.deleteExpiredChunk와 같다.
     * 그곳에 이유를 적었다. 하위 쿼리는 idx_outbox_messages_published_at 인덱스로 찾는다 (V10).
     */
    @Modifying
    @Query(
        value = """
            delete from outbox_messages
            where id = any(array(
                select id from outbox_messages
                where published_at < :before
                order by published_at
                limit :limit
                for update skip locked
            ))
        """,
        nativeQuery = true,
    )
    fun deletePublishedChunk(@Param("before") before: LocalDateTime, @Param("limit") limit: Int): Int

    /**
     * 아직 보내지 않은 메시지의 수와 그 가운데 가장 먼저 저장한 시각 (지표용, OutboxBacklog).
     * 다음 시도 시각을 미룬 메시지도 센다. 그 메시지도 아직 나가지 못했다.
     *
     * select new: 조회한 값으로 Backlog를 바로 만든다. 엔티티를 읽어 오지 않는다.
     * 보내지 않은 메시지만 든 인덱스(idx_outbox_messages_unpublished)로 찾는다.
     */
    @Query(
        """
            select new io.github.qkqnfld.information_management.common.monitoring.Backlog(count(m), min(m.createdAt))
            from OutboxMessage m
            where m.publishedAt is null
        """,
    )
    fun measureBacklog(): Backlog
}
