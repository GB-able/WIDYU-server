-- 보관 기간 정리 3단계(LLD-0136 4.3, 5.5). S3 원문을 지우지 못해 sensor_batch 행을 남긴 수.
-- 원문이 없는 테이블, 세기만 한 행, 기존 행은 NULL이다.
ALTER TABLE `data_purge_log`
  ADD COLUMN `failed_objects` bigint DEFAULT NULL;
