-- 심박 후속 설문 HR_V2의 3번(그때 하던 일, 하나)과 4번(기억나는 일, 2개까지) 답 칸(LLD-0209).
-- 옛 판본 답은 q3에 그대로 두고 새 답은 새 칸에만 넣어 섞이지 않게 한다. 기존 행은 NULL이다.
ALTER TABLE `followup_answer`
  ADD COLUMN `q3_activity` varchar(32) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  ADD COLUMN `q4` varchar(128) COLLATE utf8mb4_unicode_ci DEFAULT NULL;
