-- 시각 컬럼의 타입을 timestamp에서 timestamptz(timestamp with time zone)로 바꾼다.
--
-- 풀려는 문제: timestamp는 벽시계의 숫자만 저장한다 (예: "15:40"). 어느 시간대의 숫자인지는 저장하지 않는다.
-- 서버는 그 숫자를 프로그램의 시간대로 적고 읽었다. 프로그램은 둘이다 (api-server, worker-server).
-- 두 프로그램의 시간대가 다르면 같은 행의 시각을 9시간 다르게 읽는다 (예: 한 프로그램에서 환경변수 TZ가 빠졌다).
-- 그러면 방금 접수한 작업이 기한(2분)이 지난 작업으로 보이거나, 멈춘 작업을 9시간 동안 찾지 못한다.
--
-- timestamptz는 순간을 저장한다. 순간은 전 세계에서 같은 한 시점이다 (내부 값은 UTC 기준이다).
-- 엔티티의 타입도 Instant로 바꾼다. 저장과 비교는 순간으로 한다.
-- 사람에게 보여 줄 때만 한국 시간으로 바꾼다 (응답 DTO).
--
-- 기존 값의 변환: 지금까지 저장한 값은 한국 시간의 벽시계 숫자다 (프로그램의 시간대가 Asia/Seoul이었다).
-- "at time zone 'Asia/Seoul'"은 그 숫자를 한국 시간으로 읽어서 순간으로 바꾼다.
-- using을 빼면 PostgreSQL이 접속의 시간대(TimeZone 설정)로 읽는다. 접속마다 결과가 달라진다. 그래서 반드시 적는다.
--
-- shedlock 테이블은 바꾸지 않는다. 그 테이블은 ShedLock이 DB의 시계(UTC)로 직접 읽고 쓴다.
--
-- 주의: 컬럼의 타입을 바꾸면 PostgreSQL이 테이블과 인덱스를 다시 쓴다.
-- 그동안 그 테이블을 읽지도 쓰지도 못한다 (ACCESS EXCLUSIVE 잠금). 지금은 테이블이 작아서 금방 끝난다.
-- 행이 많은 운영 테이블은 한 번에 바꾸지 않는다. 새 컬럼 추가, 값 복사, 컬럼 교체로 나눠서 한다.
-- 한 테이블의 컬럼은 한 문장으로 바꾼다. 그러면 테이블을 한 번만 다시 쓴다.

alter table members
    alter column created_at type timestamp(6) with time zone using created_at at time zone 'Asia/Seoul';

alter table auth_credentials
    alter column created_at type timestamp(6) with time zone using created_at at time zone 'Asia/Seoul';

alter table refresh_tokens
    alter column expires_at type timestamp(6) with time zone using expires_at at time zone 'Asia/Seoul',
    alter column rotated_at type timestamp(6) with time zone using rotated_at at time zone 'Asia/Seoul';

alter table memos
    alter column created_at type timestamp(6) with time zone using created_at at time zone 'Asia/Seoul';

alter table custom_voices
    alter column consented_at type timestamp(6) with time zone using consented_at at time zone 'Asia/Seoul',
    alter column created_at   type timestamp(6) with time zone using created_at at time zone 'Asia/Seoul';

alter table dubbing_jobs
    alter column created_at      type timestamp(6) with time zone using created_at at time zone 'Asia/Seoul',
    alter column started_at      type timestamp(6) with time zone using started_at at time zone 'Asia/Seoul',
    alter column completed_at    type timestamp(6) with time zone using completed_at at time zone 'Asia/Seoul',
    alter column next_attempt_at type timestamp(6) with time zone using next_attempt_at at time zone 'Asia/Seoul';

alter table withdrawal_tasks
    alter column next_attempt_at type timestamp(6) with time zone using next_attempt_at at time zone 'Asia/Seoul',
    alter column created_at      type timestamp(6) with time zone using created_at at time zone 'Asia/Seoul',
    alter column started_at      type timestamp(6) with time zone using started_at at time zone 'Asia/Seoul',
    alter column completed_at    type timestamp(6) with time zone using completed_at at time zone 'Asia/Seoul';

alter table outbox_messages
    alter column created_at      type timestamp(6) with time zone using created_at at time zone 'Asia/Seoul',
    alter column published_at    type timestamp(6) with time zone using published_at at time zone 'Asia/Seoul',
    alter column next_attempt_at type timestamp(6) with time zone using next_attempt_at at time zone 'Asia/Seoul';
