-- 정리 작업이 "지울 행"을 찾는 데 쓰는 인덱스.
--
-- 풀려는 문제: 정리 작업 둘(만료된 refresh 토큰, 보낸 지 오래된 메시지)은 조건에 맞는 인덱스가 없었다.
-- 그래서 실행할 때마다 테이블 전체를 읽었다.
-- 삭제를 조각(최대 1000행)으로 나누면 조각마다 "지울 행 찾기"를 다시 한다.
-- 인덱스가 없으면 조각마다 테이블 전체를 읽는다. 나누지 않을 때보다 훨씬 느려진다.
--
-- 비용: 행을 쓸 때 인덱스도 함께 써야 한다. 그래서 인덱스는 필요한 것만 둔다.

-- 만료된 refresh 토큰 찾기: where expires_at < ? order by expires_at
-- 토큰을 발급할 때마다 이 인덱스에 항목이 하나 생긴다.
create index idx_refresh_tokens_expires_at on refresh_tokens (expires_at);

-- 보낸 지 오래된 메시지 찾기: where published_at < ? order by published_at
-- 부분 인덱스: 보낸 행만 넣는다. 아직 보내지 않은 행(published_at is null)은 이 조건에 맞을 수 없다.
-- 그래서 메시지를 저장할 때는 이 인덱스를 쓰지 않고, 보냈다고 기록할 때 항목이 하나 생긴다.
-- "published_at < ?"가 참이면 published_at은 null이 아니다. PostgreSQL이 이것을 알고 이 인덱스를 쓴다.
create index idx_outbox_messages_published_at on outbox_messages (published_at) where published_at is not null;

-- 주의: create index는 만드는 동안 그 테이블에 쓰는 것을 막는다. 지금은 테이블이 작아서 금방 끝난다.
-- 행이 많은 운영 테이블에 인덱스를 추가할 때는 create index concurrently를 쓴다.
-- 그 문장은 트랜잭션 안에서 실행할 수 없다. 그래서 그 V파일은 Flyway가 트랜잭션 없이 실행하게 설정해야 한다.
