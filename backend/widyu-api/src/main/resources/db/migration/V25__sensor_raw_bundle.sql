-- 센서 원문을 여러 묶음씩 이어 붙여 S3 객체 하나로 올린다(LLD-0228, #1300).
-- 묶음 하나의 원문은 셋 중 한 곳에 있다: s3_key의 객체(기존 자료), sensor_batch_raw(올리기 전), sensor_object의 객체.
-- s3_key는 NOT NULL로 두고 묶음 전용 객체가 없으면 빈 문자열을 쓴다. NULL 허용으로 바꾸면 큰 표를 다시 만들어 배포가 오래 걸린다.
ALTER TABLE `sensor_batch`
  ADD COLUMN `sensor_object_id` bigint DEFAULT NULL,
  ADD COLUMN `object_offset` int DEFAULT NULL;

ALTER TABLE `sensor_batch`
  ADD KEY `idx_sensor_batch_object` (`sensor_object_id`);

-- 여러 묶음의 원문을 담은 S3 객체. 이 행이 객체의 유일한 목록이다. uploaded_at_ms가 NULL이면 아직 올리는 중이다.
CREATE TABLE `sensor_object` (
  `sensor_object_id` bigint NOT NULL AUTO_INCREMENT,
  `created_at` datetime(6) NOT NULL,
  `updated_at` datetime(6) NOT NULL,
  `member_id` bigint NOT NULL,
  `object_key` varchar(255) COLLATE utf8mb4_unicode_ci NOT NULL,
  `uploaded_at_ms` bigint DEFAULT NULL,
  PRIMARY KEY (`sensor_object_id`),
  KEY `idx_sensor_object_member` (`member_id`),
  KEY `idx_sensor_object_uploaded` (`uploaded_at_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 아직 S3에 없는 원문. 올리고 나면 행을 지운다.
CREATE TABLE `sensor_batch_raw` (
  `sensor_batch_id` bigint NOT NULL,
  `payload` mediumblob NOT NULL,
  PRIMARY KEY (`sensor_batch_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
