-- 워치 앱이 가속도 묶음을 만들며 버리거나 바로잡은 표본 수(LLD-0205).
-- 같은 시각 중복으로 버린 수, 정렬로 자리를 옮긴 수, 마지막 보낸 시각보다 이르거나 같아 버린 수다.
-- 앱이 싣지 않은 묶음과 기존 행은 「세지 않음」이라 0이 아니라 NULL로 둔다.
ALTER TABLE `sensor_batch`
  ADD COLUMN `acc_dup_dropped` int DEFAULT NULL,
  ADD COLUMN `acc_reordered` int DEFAULT NULL,
  ADD COLUMN `acc_stale_dropped` int DEFAULT NULL;
