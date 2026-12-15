package io.github.qkqnfld.information_management.member.infrastructure

import io.github.qkqnfld.information_management.member.domain.RefreshToken
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.LocalDateTime

/**
 * refresh 토큰 리포지토리. 토큰은 원문이 아니라 해시(RefreshToken.hash)로 조회한다.
 */
interface RefreshTokenRepository : JpaRepository<RefreshToken, Long> {

    fun findByTokenHash(tokenHash: String): RefreshToken?

    /** 로그아웃·재사용 감지: 같은 로그인에서 이어진 토큰을 모두 삭제한다. 다른 기기의 로그인은 남는다. */
    fun deleteByFamilyId(familyId: String): Long

    /**
     * 만료 시각이 기준 시각보다 앞선 토큰을 가장 오래된 것부터 limit개까지 지우고, 지운 행의 수를 돌려준다.
     * 정리 작업의 조각 하나다 (ChunkedDeleter가 트랜잭션을 열고 반복해서 부른다).
     *
     * PostgreSQL의 delete에는 limit이 없다. 그래서 지울 id를 하위 쿼리로 먼저 고른다.
     *
     * for update skip locked: 다른 트랜잭션이 잠근 행은 기다리지 않고 건너뛴다.
     * 예: 만료된 토큰으로 온 재발급 요청, 그 로그인을 끊는 로그아웃. 정리는 그 요청을 기다리지 않는다.
     * 건너뛴 행은 다음 실행이 지운다.
     *
     * id = any(array(...)): 하위 쿼리를 먼저 한 번 실행해서 id의 배열을 만들고, 그 id를 기본 키 인덱스로 찾는다.
     * "id in (하위 쿼리)"로 쓰면 PostgreSQL이 limit의 값을 모르는 채로 계획을 세울 때 테이블 전체를 읽을 수 있다
     * (100만 행에서 조각 하나가 0.4ms가 아니라 37ms였다).
     *
     * 하위 쿼리는 idx_refresh_tokens_expires_at 인덱스로 찾는다 (V10).
     *
     * 메서드 이름으로 만드는 삭제(deleteBy...)를 쓰지 않는다. 그 방식은 행을 모두 메모리로 읽은 뒤에 하나씩 지운다.
     */
    @Modifying
    @Query(
        value = """
            delete from refresh_tokens
            where id = any(array(
                select id from refresh_tokens
                where expires_at < :cutoff
                order by expires_at
                limit :limit
                for update skip locked
            ))
        """,
        nativeQuery = true,
    )
    fun deleteExpiredChunk(@Param("cutoff") cutoff: LocalDateTime, @Param("limit") limit: Int): Int

    /** 탈퇴: 이 회원의 refresh 토큰을 모두 삭제한다. 다른 기기의 로그인도 함께 끊긴다. */
    fun deleteByMemberId(memberId: Long): Long
}
