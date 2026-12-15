-- 주기 작업의 잠금 테이블 (ShedLock).
--
-- 풀려는 문제: @Scheduled는 프로그램마다 실행된다. 주기 작업을 담은 프로그램을 2개 띄우면 정리 배치가 2번 돈다.
-- 한 번만 하면 되는 주기 작업은 실행 전에 이 테이블에서 잠금을 잡는다. 잡은 프로그램만 실행하고, 나머지는 그 회차를 건너뛴다.
--
-- 잠금 하나가 행 하나다. 행은 처음 잠글 때 생기고 그 뒤로 계속 남는다. 잠금을 풀어도 행을 지우지 않는다.
-- 잠그는 방법: "lock_until이 지났으면 lock_until을 뒤로 미룬다"는 문장 하나를 보낸다. 바뀐 행이 있으면 잠근 것이다.
-- 그래서 작업이 도는 동안 DB의 트랜잭션이나 행 잠금을 쥐고 있지 않다.
--
-- 테이블과 컬럼의 이름, 타입은 ShedLock이 정한 것이다 (README의 PostgreSQL용 정의). 바꾸지 않는다.
-- 시각은 UTC다 (DB의 시계. SchedulerLockConfig의 usingDbTime). 다른 테이블의 시각(서버의 시간대)과 다르다.
--
-- 주의: 이 테이블의 행을 손으로 지우지 않는다. ShedLock은 행이 있다는 사실을 메모리에 기억한다.
-- 행을 지우면 프로그램을 다시 시작할 때까지 그 잠금을 잡지 못한다. 잠금을 풀려면 lock_until을 과거로 바꾼다.
create table shedlock (
    name       varchar(64)  not null,   -- 잠금의 이름. @SchedulerLock(name)
    lock_until timestamp    not null,   -- 이 시각까지 잠겨 있다
    locked_at  timestamp    not null,   -- 마지막으로 잠근 시각
    locked_by  varchar(255) not null,   -- 마지막으로 잠근 프로그램 (호스트 이름)
    primary key (name)
);
