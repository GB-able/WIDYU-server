-- 서버가 워치 가속에서 찾은 충격 한 사건(LLD-0221 4.1). 1초 칸 최대 크기가 문턱 이상인 초를 충격 초로 보고 60초 안은 한 사건으로 묶는다.
-- 한 사건에 넘어짐 판정을 한 번만 부르고, 판정을 기다리는 동안 서버가 재시작돼도 이 행이 남는다. 시각은 1초 칸의 시작(epoch ms)이다.
-- status는 VARCHAR이고 enum CHECK를 걸지 않는다(LLD-0155). member_id는 FK 없이 둔다(activity_window, heart_baseline과 같음).
CREATE TABLE `fall_impact` (
  `fall_impact_id` bigint NOT NULL AUTO_INCREMENT,
  `created_at` datetime(6) NOT NULL,
  `updated_at` datetime(6) NOT NULL,
  `member_id` bigint NOT NULL,
  `trigger_batch_id` varchar(26) COLLATE utf8mb4_unicode_ci NOT NULL,
  `first_over_ms` bigint NOT NULL,
  `last_over_ms` bigint NOT NULL,
  `peak_ms` bigint NOT NULL,
  `peak_mg` int NOT NULL,
  `status` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL,
  `called_at_ms` bigint DEFAULT NULL,
  `post_ready` bit(1) DEFAULT NULL,
  PRIMARY KEY (`fall_impact_id`),
  KEY `idx_fall_impact_member_time` (`member_id`,`first_over_ms`),
  KEY `idx_fall_impact_status_peak` (`status`,`peak_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 낙상 판정 행의 근거(LLD-0221 4.2). 판정한 사건의 가장 센 1초 칸과 부를 때 충격 뒤 10초 가속이 있었는지.
-- 기다린 시간은 input_cutoff_ms - fall_peak_ms다. 심박 행과 이 변경 전 행은 NULL이다.
ALTER TABLE `decision_record`
  ADD COLUMN `fall_peak_ms` bigint DEFAULT NULL,
  ADD COLUMN `fall_post_ready` bit(1) DEFAULT NULL;
