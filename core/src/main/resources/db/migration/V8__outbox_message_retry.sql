-- 보내지 못한 메시지의 재시도 정보 (메시지 큐 실습 8단계).
--
-- 풀려는 문제: 전달자는 메시지를 id 순서로 보내다가 실패하면 거기서 멈췄다.
-- 그래서 보낼 수 없는 메시지 하나(예: 큐 이름이 틀림)가 뒤의 메시지를 모두 막았다.
--
-- 이제 메시지마다 결과를 따로 기록한다.
-- 보내지 못한 메시지는 다음 시도 시각을 뒤로 미루고, 전달자는 뒤의 메시지를 계속 보낸다.
alter table outbox_messages add column attempts integer not null default 0;  -- 보내지 못한 횟수
alter table outbox_messages add column next_attempt_at timestamp(6);         -- 이 시각이 지나야 보낸다

-- 이미 있는 행은 저장한 시각부터 보낼 수 있다
update outbox_messages set next_attempt_at = created_at;
alter table outbox_messages alter column next_attempt_at set not null;
