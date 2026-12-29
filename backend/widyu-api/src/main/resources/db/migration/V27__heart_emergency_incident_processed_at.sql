-- 심박 위급의 사건 처리 시각(#1382, LLD-0242). NULL이면 사건 열기 대기라 복구 스케줄러가 사건을 다시 연다.
-- 기존 위급은 이미 처리가 끝난 것으로 보고 저장 시각으로 채운다. 채우지 않으면 배포 직후 과거 위급을 다시 알린다.
-- V26은 다른 브랜치(feature/1303)가 쓰고 있어 건너뛴다.
ALTER TABLE `heart_rate_emergency`
  ADD COLUMN `incident_processed_at` datetime(6) DEFAULT NULL AFTER `location`,
  ADD INDEX `idx_heart_emergency_pending` (`incident_processed_at`, `created_at`);

UPDATE `heart_rate_emergency` SET `incident_processed_at` = `created_at` WHERE `incident_processed_at` IS NULL;
