-- 이 행을 마지막으로 바꾼 위치를 남긴다(LLD-0218). 판정과 같은 트랜잭션에서 커밋되어 Redis 최신 위치 쓰기가 실패해도 남는다.
-- changed_by_device_id, changed_by_session_id, changed_by_seq: 측정 식별자. 위치 원본의 멱등 키와 같아(LLD-0048) 셋이 모두 같으면
-- 같은 측정의 재전송이다. 잰 시각은 시계가 보정되면 다른 측정과 겹칠 수 있어 식별에 쓰지 않는다.
-- changed_by_order_ms: 순서 시각 min(ts_ms, 받은 시각)(LLD-0140). 그보다 먼저 잰 위치는 다시 판정하지 않는다.
-- 비어 있으면 비교하지 않는다(지금까지와 같다). 기존 행은 어느 위치가 바꿨는지 모르므로 NULL로 두고, 다음에 행을 바꾸는 위치가 채운다.
-- 이 칸들을 모르는 이전 버전으로 되돌려도 NULL 허용이라 INSERT, UPDATE가 그대로 된다.
ALTER TABLE `senior_stay_state`
  ADD COLUMN `changed_by_device_id` varchar(64) DEFAULT NULL,
  ADD COLUMN `changed_by_session_id` varchar(64) DEFAULT NULL,
  ADD COLUMN `changed_by_seq` bigint DEFAULT NULL,
  ADD COLUMN `changed_by_order_ms` bigint DEFAULT NULL;
