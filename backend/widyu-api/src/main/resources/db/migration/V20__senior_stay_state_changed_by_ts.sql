-- 이 행을 마지막으로 바꾼 위치의 시각 두 개(LLD-0218). 판정과 같은 트랜잭션에서 커밋되어 Redis 최신 위치 쓰기가 실패해도 남는다.
-- changed_by_ts_ms: 앱이 잰 시각(ts_ms) 원본. 같은 측정의 재전송을 알아본다.
-- changed_by_order_ms: 순서 시각 min(ts_ms, 받은 시각)(LLD-0140). 그보다 먼저 잰 위치는 다시 판정하지 않는다.
-- 비어 있으면 비교하지 않는다(지금까지와 같다). 기존 행은 어느 위치가 바꿨는지 모르므로 NULL로 두고, 다음에 행을 바꾸는 위치가 채운다.
-- 이 칸들을 모르는 이전 버전으로 되돌려도 NULL 허용이라 INSERT, UPDATE가 그대로 된다.
ALTER TABLE `senior_stay_state`
  ADD COLUMN `changed_by_ts_ms` bigint DEFAULT NULL,
  ADD COLUMN `changed_by_order_ms` bigint DEFAULT NULL;
