-- 넘어짐 사건도 보호자 알림을 받게 되면서(LLD-0223, #1271), 그 전에 보호자 알림 없이 남은 넘어짐 사건이
-- 배포 직후 첫 폴링에서 한꺼번에 방장에게 가지 않도록 상황을 닫는다. 1차 게이트와 1차 후보 조회가
-- situation_ended_at_ms IS NULL을 요구한다. 닫는 시각은 상태 조회가 계산해 보여 주던 종료 시각
-- (마지막 감지 + 기본 시간 창 5분)과 같다.
-- OPEN, CHECKING이던 행은 상태도 ESCALATED로 옮긴다. 이번 변경 전 넘어짐 전용 경로(escalateFallTimedOut)가
-- 마감 뒤 하던 것과 같은 끝 상태다(그 경로는 상태만 바꿨다). 닫힌 행은 폴링에서 빠지므로 옮기지 않으면
-- CHECKING으로 영영 남고, 확인 화면 수신(CHECKING만 받는다)이 닫힌 사건의 응답 기한을 다시 정한다.
-- OK_CLOSED, RESOLVED 행과 심박, 도움 요청 행은 건드리지 않는다. incident 표만 쓴다(V21 fall_impact에 기대지 않는다).
UPDATE `incident`
   SET `situation_ended_at_ms` = COALESCE(`last_detected_at_ms`, `opened_at_ms`) + 300000,
       `state` = 'ESCALATED'
 WHERE `kind` = 'FALL_SUSPECTED'
   AND `initial_alert_sent_at_ms` IS NULL
   AND `situation_ended_at_ms` IS NULL
   AND `state` IN ('OPEN', 'CHECKING', 'ESCALATED');
