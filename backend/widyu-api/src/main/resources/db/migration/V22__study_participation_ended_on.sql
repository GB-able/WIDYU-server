-- 실증 참여를 마친 날(한국 날짜, LLD-0226). 보관 기간 정리는 이 날에서 1년이 지난 참여를 참가자로 보지 않는다.
-- 이력에도 같은 칸을 두어 날짜를 고쳐도 앞 날짜가 스냅숏에 남는다.
-- 기존 행은 NULL(종료일 없음)이라 지금과 같은 참가자 기준이 된다. NULL 허용이라 이 칸을 모르는 이전 버전으로 되돌려도
-- INSERT, UPDATE가 그대로 된다. 관리자가 등록하는 작은 표라 인덱스를 두지 않는다.
ALTER TABLE `study_participation`
  ADD COLUMN `ended_on` date DEFAULT NULL;

ALTER TABLE `study_participation_history`
  ADD COLUMN `ended_on` date DEFAULT NULL;
