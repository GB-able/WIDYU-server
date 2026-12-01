-- 보관 기간 정리 2단계(LLD-0136 4.3). 실제로 지운 행 수와 하룻밤 상한에 닿아 멈췄는지.
-- 세기만 한 행과 기존 행은 NULL이다.
ALTER TABLE `data_purge_log`
  ADD COLUMN `deleted_rows` bigint DEFAULT NULL,
  ADD COLUMN `capped` bit(1) DEFAULT NULL;
