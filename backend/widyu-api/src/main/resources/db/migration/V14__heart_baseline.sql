-- 회원별 낮, 밤 평소 심박 기준(LLD-0208). AI가 계산해 응답으로 준 값을 저장하고 다음 요청에 다시 싣는다.
-- AI를 재시작해도 기준이 남게 하려는 저장소다. period는 VARCHAR이고 enum CHECK를 걸지 않는다(LLD-0155).
CREATE TABLE `heart_baseline` (
  `heart_baseline_id` bigint NOT NULL AUTO_INCREMENT,
  `created_at` datetime(6) NOT NULL,
  `updated_at` datetime(6) NOT NULL,
  `member_id` bigint NOT NULL,
  `period` varchar(8) COLLATE utf8mb4_unicode_ci NOT NULL,
  `usual_bpm` double NOT NULL,
  `spread_bpm` double NOT NULL,
  `established_on` date DEFAULT NULL,
  PRIMARY KEY (`heart_baseline_id`),
  UNIQUE KEY `uk_heart_baseline_member_period` (`member_id`,`period`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
