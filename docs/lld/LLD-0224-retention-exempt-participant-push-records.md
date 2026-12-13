# LLD-0224: 실증 참가자의 긴급 알림 발송과 폰 도착 기록을 30일 자동 삭제에서 뺀다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.
> LLD 하나 = PR 하나가 원칙. "하나의 PR에 넣기엔 diff가 너무 많다(파일 15개 이상)"면 LLD를 분리한다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review (구현 #1272) |
| Issue | #1272 |
| 관련 ADR | [ADR-0043](../adr/ADR-0043-retention-purge-and-withdrawal-deletion.md) 결정 4의 「발송 대기는 참가자도 지운다」를 긴급 알림에 한해 바꾼다(2026-12-12 기획자 답변). [LLD-0136](LLD-0136-retention-purge-job.md)(보관 기간 정리)의 `fcm_outbox` 조건을 바꾼다. [LLD-0181](LLD-0181-safety-alert-device-receipt.md)(폰 도착 기록), [LLD-0187](LLD-0187-withdrawn-member-purge.md)(탈퇴 30일 뒤 삭제)과 맞닿는다 |
| 작성자 | Claude |
| 작성일 | 2026-12-13 (초안, 구현 반영) |

## 1. 목적 / 배경

보호자 한 명 한 명의 폰에 긴급 알림이 언제 닿았는지는 `fcm_outbox.device_received_at`에만 남는다(LLD-0181). 보관 기간 정리(LLD-0136)는 끝난 발송 행을 30일 뒤 지우고, 이 표에는 실증 참가자 제외가 없다(ADR-0043 결정 4: 발송 대기는 연구 자료가 아니다). 그래서 실증 회차에서 난 위급 알림의 보호자별 도착 기록이 30일 뒤 사라진다. 판정 기록(`decision_record`)에는 판정마다 **첫** 도착 시각 하나만 180일 남는다.

2026-12-12 기획자 답변: 「실증 참여자는 자동 삭제에서 빼서 보관하기로 했습니다(참여 종료일부터 1년). 보호자별 도착 기록 표에도 참가자 제외를 걸어 주세요.」

이 LLD는 `fcm_outbox` 정리 조건에 참가자 제외를 건다. 다른 연구 자료 표와 같은 기준(`deletion_processed_at`이 빈 참여 기록)을 쓰고, 긴급 알림 세 종류만 남긴다. 운영 서버는 아직 없고 개발 서버의 정리는 `dry-run`(기본 `true`)이라 지금은 건수만 바뀐다.

## 2. 범위

### In scope
- 변경 모듈: widyu-api(`RetentionTarget`), widyu-domain(`NotificationType`에 도착 측정 여부 메서드). 테스트.
- `RetentionTarget.FCM_OUTBOX`의 대상 조건에서 「도착을 재는 긴급 알림이면서 받는 사람이나 관련 회원이 실증 참가자인 행」을 빼고, 그 행을 `exempt_rows`로 센다(4.2절).
- 참가자 제외 조건을 칸 이름이 아니라 조건 문장으로 받도록 `RetentionTarget`을 바꾼다. 기존 9개 표의 조건 뜻은 그대로다(4.4절).
- 문서: LLD-0136 4.1 표와 2단계 인수조건 한 줄, ADR-0043 결정 4의 개정 메모, `backend/CLAUDE.md`의 `retention` 절.

### Out of scope
- 「참여 종료일부터 1년」 자동 삭제. 서버에 참여 종료일이 없고, 모든 연구 자료 표에 걸리는 정책이다(4.7절, 9절 2번).
- 탈퇴 30일 뒤 삭제(LLD-0187)의 발송 행 단계. 지금 동작을 바꾸지 않는다(4.6절, 9절 1번).
- 긴급 알림이 아닌 발송 기록(약 복용, 안심구역, 사건 정상 종료 안내 S08, 도움 요청 취소 K02 등). 참가자여도 지금처럼 30일에 지운다(9절 3번).
- 보호자별 도착을 내보내기(알림 기록 CSV, 회차 zip)에 싣는 일. 지금 어떤 내보내기도 `fcm_outbox`를 읽지 않는다(3.3절, 9절 6번).
- DB 장애 때 Redis로 보낸 긴급 알림(저하 경로). 발송 행이 없다(3.4절, 9절 5번).
- 스키마 변경. 칸, 인덱스, Flyway 버전 파일을 더하지 않는다.

## 3. 확인한 사실 (코드 기준, `develop` `56e9de29`)

### 3.1 `fcm_outbox`에 남는 것

기기 토큰 하나에 발송 행 하나다. 보호자가 폰 두 대를 쓰면 행이 둘이다(`FcmOutboxService.enqueue`가 활성 토큰마다 저장).

| 칸 | 뜻 | 긴급 알림에서의 값 |
| --- | --- | --- |
| `recipient_member_id` (NOT NULL, FK `member`) | 받는 사람 | 위급 S04/S06, 도움 요청 K01은 보호자. 본인확인 S01은 어르신 |
| `related_member_id` (NULL 허용) | 알림이 가리키는 회원 | S04/S06/K01은 사건의 어르신(`IncidentEscalation.notificationFor`의 `relatedMemberId(incident.getMemberId())`). S01은 비어 있다(`IncidentService.selfCheckMessage`) |
| `family_id` (NULL 허용) | 관련 회원의 가족 | 관련 회원이 있고 받는 사람과 다를 때만 채운다 |
| `notification_type` (NULL 허용, VARCHAR 48) | 알림 종류 이름 | `HEART_RATE_EMERGENCY`, `SELF_HELP_REQUESTED`, `SAFETY_SELF_CHECK` |
| `decision_id` (NULL 허용) | 알림을 낳은 판정 | 회차 심박 위급만 채운다. 도움 요청과 본인확인은 비어 있을 수 있다 |
| `data_payload` (TEXT) | 앱에 보내는 data JSON | `safetyEventId`(사건 ID), `deliveryStage`, `seniorName`, 있으면 `decisionId`. 인덱스로 찾을 수 없다 |
| `state`, `attempts`, `updated_at` | 발송 상태, 시도 횟수, 마지막 상태 변경 시각 | 시도마다 따로 남는 표는 없다. `attempts`는 횟수만이다 |
| `device_received_at`, `device_reported_at_ms` | 폰 도착 신호를 서버가 받은 시각, 기기 시계 값 | 첫 신호만(`markDeviceReceivedIfFirst`) |
| `member_fcm_token_id` (NOT NULL, FK `member_fcm_token`) | 보낸 토큰 | |
| `notification_id` (NULL 허용, FK 없음) | 알림센터 항목 | S04/S06/K01은 알림센터 행을 가리킨다. S01은 푸시만이라 비어 있다 |

### 3.2 도착을 재는 알림

`FcmDeliveryReceiptService.tracksDeviceReceipt`가 정한다: 우선순위 `CRITICAL`이고 전송 방식이 `DATA_ONLY`가 아닌 종류. 지금 `NotificationType`에서 셋이다.

| 종류 | 문구 | 받는 사람 | 관련 회원 |
| --- | --- | --- | --- |
| `SAFETY_SELF_CHECK` | S01 본인확인 | 어르신 | 없음 |
| `HEART_RATE_EMERGENCY` | S04 1차, S06 2차 | 보호자(1차는 방장, 2차는 활성 보호자) | 어르신 |
| `SELF_HELP_REQUESTED` | K01 워치 도움 요청 | 보호자 | 어르신 |

`WALK_DATA_SYNC`도 `CRITICAL`이지만 `DATA_ONLY`라 빠진다. 지금 `emergency = 1`로 발송 행을 만드는 곳도 이 셋뿐이다(`IncidentEscalation`, `IncidentService.selfCheckMessage`). `DegradedDelivery`는 발송 행을 만들지 않는다.

### 3.3 내보내기가 읽는 곳

- 알림 기록 CSV(LLD-0131)와 회차 zip의 `diagnostics/alert_records.csv`(LLD-0188)의 `guardian_device_received_at_ms`는 `decision_record.alert_device_received_at_ms`를 읽는다(`IncidentAlertRecordRepository`). 판정마다 첫 도착 하나다.
- 회차 zip의 판정 줄(`RunExportAssembler`)도 같은 칸이다.
- `fcm_outbox`를 읽는 코드는 `fcm` 패키지(발송, 도착 신호)와 `retention` 패키지(정리, 탈퇴 삭제)뿐이다. 보호자별 도착은 지금 어떤 내보내기에도 없고 DB 직접 조회로만 꺼낼 수 있다.

### 3.4 보호자별 도착이나 발송을 담는 다른 자리

| 자리 | 담는 것 | 보관 정리 |
| --- | --- | --- |
| `decision_record.alert_id`, `alert_at_ms`, `alert_delivered`, `alert_device_received_at_ms` | 판정별 첫 FCM 접수와 첫 폰 도착 | 180일, 참가자 제외(`member_id`) |
| `incident.prompt_displayed_at_ms` | 어르신 폰에 본인확인 화면이 뜬 시각 | 180일, 참가자 제외 |
| `incident_guardian_response` | 보호자별 대응(확인, 메시지, 전화)과 시각 | 사건과 함께 180일, 참가자 제외 |
| `fcm_notification` | 받는 사람별 알림센터 항목, 읽은 시각(`read_at`) | `expires_at`(긴급 180일), 참가자 제외 없음. 발송 행이 가리키면 미룬다 |
| Redis `fcm:degraded:stream` | DB 장애 중 보낸 긴급 알림 | DB 표가 아니다. 건수로만 잘린다. 복구 뒤 `fcm_notification` 행(180일)이 되고 폰 도착은 재지 않는다(`deliveryId`가 없다) |

보호자별 **폰 도착**을 담는 표는 `fcm_outbox` 하나다. 시도별 발송 기록 표는 없다.

## 4. 설계

### 4.1 어떤 행을 「참가자의 기록」으로 보는가

실증 참가자는 어르신이고 위급 알림을 받는 사람은 보호자다. 보호자는 `study_participation`에 없다. 그래서 받는 사람만 보면 보호자 행을 잡지 못한다.

| 후보 | 남는 행 | 판단 |
| --- | --- | --- |
| (a) 받는 사람이 참가자 | 어르신 본인확인 S01뿐 | 기각. 기획자가 요청한 보호자별 도착(S04/S06/K01)을 하나도 남기지 못한다 |
| **(b) 참가자 어르신의 긴급 알림: 도착을 재는 종류이면서 받는 사람이나 관련 회원이 참가자** | S01(받는 사람), S04/S06/K01(관련 회원) | **채택** |
| (b') 종류를 가리지 않고 받는 사람이나 관련 회원이 참가자 | 위 넷과 함께 그 어르신에 관한 약 복용, 걷기, 안심구역, 앨범, 목표 알림 발송 행 | 기각. 도착을 재지 않는 행(`device_received_at`이 늘 비어 있다)을 제목, 본문, 이름째 30일 넘게 남긴다. 기획 요청 밖이다 |
| (c) 참가자와 같은 가족방 보호자의 모든 행 | 그 보호자가 받은 모든 알림. 같은 가족의 다른 어르신 알림까지 | 기각. 가장 넓다. `family_id`는 관련 회원이 있을 때만 채워져 기준으로도 불완전하다 |

(b)를 고른 이유:

- 도착 시각이 실제로 남는 행은 3.2절의 세 종류뿐이다. 기획 요청(「보호자별 도착 기록」)이 가리키는 행을 빠뜨리지 않는 가장 좁은 범위다.
- 사건의 어르신은 `related_member_id`에 칸으로 있다. 사건(`incident`)이나 판정(`decision_record`)과 조인할 필요가 없다. `decision_id`는 도움 요청과 본인확인에서 비어 있을 수 있고, 사건 ID는 `data_payload` JSON 안에 있어 조건에 쓸 수 없다.
- 회차 단위가 아니라 회원 단위다. 다른 연구 자료 표와 같다(ADR-0043 결정 4, 대안 5). 회차 밖에서 난 참가자의 긴급 알림도 남는다.

### 4.2 바뀌는 조건

참가자 집합 `P`는 다른 표와 같다.

```sql
P = (SELECT member_id FROM study_participation WHERE deletion_processed_at IS NULL)
```

`fcm_outbox`의 제외 조건 `E`:

```sql
notification_type IS NOT NULL
AND notification_type IN (<도착을 재는 종류>)        -- 지금 'HEART_RATE_EMERGENCY', 'SELF_HELP_REQUESTED', 'SAFETY_SELF_CHECK'
AND (recipient_member_id IN P
     OR (related_member_id IS NOT NULL AND related_member_id IN P))
```

- 대상(`targetCondition`): `id < :bound AND created_at < :cutoff AND (state IN ('SENT','CANCELLED','EXHAUSTED','EXPIRED')) AND NOT (E)`
- 제외(`exemptCondition`): 같은 앞부분 `AND (E)`

보관 기간(30일), 기준 시각(`created_at`), 끝난 상태 조건은 그대로다. `<도착을 재는 종류>`는 4.4절처럼 `NotificationType`에서 만든다. 문자열을 손으로 적지 않는다.

### 4.3 NULL이 조건을 비우지 않게 한다

`NOT (E)`는 `E`가 NULL이면 NULL이라 행이 대상에서도 제외에서도 빠진다. 그 행은 영영 지워지지 않고 어디에도 세지 않는다. 그래서 `E`는 언제나 참이나 거짓이어야 한다.

| 칸 | NULL이 될 수 있나 | 처리 |
| --- | --- | --- |
| `notification_type` | 그렇다(종류가 없던 옛 발송) | `IS NOT NULL AND`를 앞에 둔다. NULL이면 거짓이라 대상에 든다 |
| `related_member_id` | 그렇다(S01, 가족 확인을 싣지 않는 알림) | `IS NOT NULL AND`로 감싼다 |
| `recipient_member_id` | 아니다(NOT NULL) | 그대로 |
| `P`의 `member_id` | 아니다(NOT NULL) | `IN`이 NULL을 내지 않는다 |

기존 9개 표는 `member_id`가 NOT NULL이라 이 문제가 없다.

### 4.4 `RetentionTarget` 변경 (구현 제안)

지금은 참가자 제외가 칸 하나(`participantColumn`)이고 `<칸> NOT IN P` / `<칸> IN P`를 만든다. `fcm_outbox`는 두 칸과 종류를 봐야 하므로 칸 이름으로는 표현이 안 된다.

1. `participantColumn`을 참가자 조건 문장 `participantCondition`(참이나 거짓만 내는 SQL, null이면 제외 없음)으로 바꾼다.
   - 기존 9개 표: `"member_id IN " + P`
   - `FCM_OUTBOX`: 4.2절의 `E`
   - `targetCondition()`은 `AND NOT (<조건>)`, `exemptCondition()`은 `AND (<조건>)`을 붙인다. `member_id`가 NOT NULL이라 `NOT (member_id IN P)`는 지금의 `member_id NOT IN P`와 같은 행을 고른다.
   - `exemptsParticipants()`는 `participantCondition != null`이다. `FCM_OUTBOX`가 참이 되면서 묶음마다 참가 기록 잠금(`lockParticipants`)과 `exempt_rows` 세기가 서비스 코드 변경 없이 걸린다.
   - `P` 문자열은 상수 인자에서 읽어야 하므로 지금 `INCIDENT_REFS`를 둔 중첩 클래스 `Refs`로 옮긴다.
2. 도착을 재는 종류는 한 곳에서 정한다. `FcmDeliveryReceiptService.tracksDeviceReceipt`의 판정을 `NotificationType.tracksDeviceReceipt()`(widyu-domain)로 옮기고, 도착 신호 서비스와 `RetentionTarget`이 함께 부른다. `RetentionTarget`은 `NotificationType.values()`를 거른 이름으로 `IN (...)` 목록을 만든다. 이름은 enum 상수라 요청 값이 SQL에 들어가지 않는다. 새 긴급 종류가 생기면 도착 측정과 보관 제외에 함께 들어간다.

다르게 짜도 된다(예: `FCM_OUTBOX`만 따로 조건을 돌려주는 메서드). 인수조건은 동작으로 판단한다.

구현(#1272): 위 1, 2번대로 했다. `FcmDeliveryReceiptService.tracksDeviceReceipt(type)`은 null 확인 뒤 `type.tracksDeviceReceipt()`를 부르는 한 줄로 남겼다. `FcmHttpTransport`도 이 메서드를 부르므로 호출부를 바꾸지 않았다. 대상과 제외 조건은 `AND NOT (<조건>)`, `AND (<조건>)`이다.

### 4.5 `fcm_notification`과의 순서

`FCM_NOTIFICATION` 조건은 「발송 행이 가리키지 않는 항목」만 고른다(LLD-0136 4.1). 순서도 `fcm_outbox`가 먼저다. 이 LLD 뒤에는 다음이 된다.

- 남는 긴급 발송 행(S04/S06/K01)이 가리키는 알림센터 항목도 남는다. 180일이 지나 앱 목록에서는 빠지지만(`expires_at` 조회 조건) DB 행은 참가자 제외가 풀려 발송 행이 지워진 다음 실행에 대상이 된다.
- S01은 푸시만이라 알림센터 항목이 없다.
- `fcm_notification`에 따로 조건을 더하지 않는다. 남는 항목은 같은 알림의 받는 사람별 기록(읽은 시각 `read_at` 포함)이라 발송 행과 수명을 맞추는 쪽이 자연스럽고, 가리키는 행을 먼저 지우면 발송 행이 사라진 항목을 가리키게 된다(LLD-0136 5.3의 6번이 막는 상황). 의도에 맞는지는 9절 4번으로 확인한다.
- 미뤄진 알림센터 항목은 지금처럼 `fcm_notification` 기록의 어느 건수에도 들지 않는다(`exempt_rows`는 계속 `NULL`).

### 4.6 탈퇴 30일 뒤 삭제와의 관계 (바꾸지 않음)

`WithdrawnMemberPurgeStep.FCM_OUTBOX`는 `recipient_member_id`, `related_member_id`, 탈퇴자 토큰, 탈퇴자 알림센터 항목 중 하나라도 탈퇴자를 가리키는 발송 행을 지운다. 참가자 제외가 없다(ADR-0043 결정 4의 2026-11-23 답변: 탈퇴하면 참가자도 지운다).

| 누가 탈퇴 | 지금 동작 | 이 LLD 뒤 |
| --- | --- | --- |
| 참가자 어르신 | 탈퇴 즉시 처리(LLD-0186)는 발송 행을 건드리지 않는다. 30일 뒤 어르신이 받은 S01과 관련 회원이 어르신인 S04/S06/K01을 모두 지우고, 같은 트랜잭션에서 참여 기록도 지운다 | 그대로 |
| 참가자 어르신의 보호자 | 30일 뒤 그 보호자가 받은 행을 모두 지운다. 참가자 어르신 긴급 알림의 그 보호자 도착도 지워진다. 판정 기록의 첫 도착 시각과 `incident_guardian_response`(어르신 사건 쪽)는 남는다 | 그대로. 9절 1번 |

보호자 탈퇴 뒤에도 발송 행을 남기려면 `member_fcm_token_id`가 NOT NULL FK라 탈퇴자 토큰 행(토큰 문자열이 개인 식별자다)을 남기거나, 이 칸을 NULL 허용으로 바꾸는 스키마 변경(`V23`)이 필요하다. 답을 받은 뒤 따로 설계한다.

### 4.7 「참여 종료일부터 1년」

- `study_participation`에 참여 종료일 칸이 없다. 날짜 칸은 `consented_at`, 연구 보관 계획(`identified_until`, `pseudonymized_at`, `research_until`), `withdrawn_at`, `deletion_processed_at`뿐이다.
- 상태 `ENDED`는 enum에 있지만 이 상태로 바꾸는 코드 경로가 없다(`changeStatus`를 부르는 곳은 등록의 `ACTIVE`와 철회의 `WITHDRAWN`뿐이다).
- `deletion_processed_at`은 철회한(`WITHDRAWN`) 참여에만 찍을 수 있다(`markDeletionProcessed`). 철회 없이 정상 종료한 참가자는 지금 어느 연구 자료 표에서도 자동 삭제 대상으로 돌아오지 않는다.
- 다른 연구 자료 표(심박, 센서, 위치, 판정, 사건)는 모두 `deletion_processed_at` 기준이다. 이 표만 「종료 + 1년」을 쓰면 같은 참가자의 자료가 표마다 다른 날 지워진다. 그래서 **이번에는 기존 기준을 그대로 쓰고**, 1년 자동 집행은 모든 표에 걸리는 정책 질문으로 9절 2번에 올린다. 코드나 ADR에서 이 표만 다르게 할 근거는 찾지 못했다. LLD-0136 2절도 「`research_until` 만료 삭제는 수동 절차가 맡는다」를 범위 밖으로 두었다.

### 4.8 인덱스와 질의 비용

- 경계 탐색과 범위는 LLD-0136 5.2절 그대로다. `fcm_outbox`는 PK 범위(`id < :bound`)로 기간 지난 행만 읽고, 추가 조건과 `E`는 읽은 행에 건다. `notification_type`, `related_member_id`에 인덱스가 필요 없다. 범위를 좁히는 데 쓰지 않는다.
- `P`는 관리자가 등록하는 작은 표다. 기존 표와 같이 한 번 구체화되어 반조인으로 붙을 것으로 본다. `OR`로 두 칸을 대조하므로 실행 계획이 다를 수 있어 구현 때 MySQL 8 `EXPLAIN`으로 확인한다(인수조건 10번). 2026-12-13 확인 결과 반조인이 아니라 문장마다 한 번 평가되는 `SUBQUERY` 둘이었고, `fcm_outbox`는 기대대로 PK 범위 읽기였다(10.1절).
- 남는 행은 `id < :bound` 범위에 계속 있어 밤마다 다시 읽는다. 다른 연구 자료 표의 참가자 행도 같다. 남는 행은 참가자 어르신의 긴급 알림(사건당 보호자 토큰 수만큼)이라 심박 행과 비교할 수 없이 적다.
- `FCM_NOTIFICATION`의 하위 질의(`SELECT notification_id FROM fcm_outbox ...`)가 읽는 발송 행이 남는 행만큼 늘어난다. 위와 같은 이유로 작다.
- 참가 기록 잠금이 `fcm_outbox` 묶음에도 걸린다. 묶음 하나(1,000행) 동안 참가 등록이 기다린다. 다른 9개 표와 같은 비용이다.

### 4.9 `exempt_rows` 기록

- `data_purge_log`의 `fcm_outbox` 행에 `exempt_rows`가 숫자로 남는다(지금은 `NULL`). 뜻은 「기간이 지난 끝난 긴급 발송 행 중 참가자 것이라 뺀 수」다.
- `target_rows`는 그만큼 줄어든다. 개발 서버는 2026-12-01 기준 삭제 처리 전 참가자가 0명이라(LLD-0136 8.2.1) 배포 뒤에도 `exempt_rows`가 0으로 시작할 것으로 본다. 센서 시험 데모 계정이 참가자로 등록되지 않았으면 그 계정 알림도 대상에 남는다.
- 로그와 기록에는 지금처럼 표 이름과 건수만 남긴다. 회원 ID, 알림 본문, 어르신 이름을 남기지 않는다.

## 5. 처리 흐름

LLD-0136 5.1~5.3절 그대로다. 바뀌는 것은 `FCM_OUTBOX`의 조건 문자열과 그에 따라 `exemptsParticipants()`가 참이 되는 것뿐이다.

1. 경계를 찾고 `target_rows`(대상 조건)와 `exempt_rows`(제외 조건)를 센다.
2. `dry-run=true`면 기록만 남긴다.
3. `dry-run=false`면 묶음마다 참가 기록을 잠그고, 대상 조건으로 PK를 고르고, `DELETE ... WHERE id IN (:ids) AND <대상 조건>`으로 조건을 다시 걸어 지운다. 고른 뒤 참가자가 된 어르신의 긴급 발송 행은 남는다.

## 6. 예외 / 에러 처리

- 새 에러 코드와 공개 API가 없다.
- 조건 문장 오류나 DB 예외는 LLD-0136 6절대로 그 표만 멈추고 `error_type`을 남긴 뒤 다음 표로 간다.

## 7. 인수조건 (Acceptance Criteria)

보관 정리 조건 테스트의 기존 방식(`RetentionPurgeRepositoryTest`, `@DataJpaTest` H2)으로 1~8번을, 실제 MySQL은 기존 `*MySqlTest` 방식(환경변수가 있을 때만 도는 `@EnabledIfEnvironmentVariable`, `@Tag`)으로 10번을 확인한다.

- [x] 1. 기간이 지난 끝난 `SAFETY_SELF_CHECK` 발송 행의 받는 사람이 삭제 처리 전 참가자면 `countTargets`에서 빠지고 `countExempt`에 1로 세어진다.
- [x] 2. 받는 사람이 참가자가 아닌 보호자이고 `related_member_id`가 삭제 처리 전 참가자인 `HEART_RATE_EMERGENCY`, `SELF_HELP_REQUESTED` 행도 대상에서 빠지고 제외로 세어진다.
- [x] 3. 같은 참가자를 `related_member_id`로 가리키지만 도착을 재지 않는 종류(예: `MEDICATION_PROOF_MISSING`)의 행, `notification_type`이 빈 행, `related_member_id`가 빈 보호자 행은 대상에 들고 제외로 세지 않는다. 대상과 제외의 합이 기간 지난 끝난 행 수와 같다(NULL 때문에 어느 쪽에서도 빠지는 행이 없다).
- [x] 4. `deletion_processed_at`이 찍힌 참가자의 긴급 발송 행은 대상에 든다.
- [x] 5. `PENDING`, `CLAIMED` 긴급 행은 참가자 여부와 상관없이 대상과 제외 어느 쪽에도 세지 않는다.
- [x] 6. `findTargetIds`가 고르는 PK가 `countTargets`와 같은 행이고, `deleteByIds`는 고른 뒤 참가자로 등록된 어르신의 긴급 발송 행을 지우지 않는다.
- [x] 7. 남은 참가자 긴급 발송 행이 가리키는 `fcm_notification`은 `expires_at`이 지나도 고르지도 지우지도 않는다.
- [x] 8. `RetentionTarget.FCM_OUTBOX.exemptsParticipants()`가 참이고, 서비스 실행 뒤 `data_purge_log`의 `fcm_outbox` 행 `exempt_rows`가 `NULL`이 아니다. 기존 9개 표의 대상과 제외 건수 테스트는 고치지 않고 통과한다.
- [x] 9. 도착을 재는 종류 목록이 `NotificationType`에서 `tracksDeviceReceipt()`가 참인 종류와 같다. 도착 신호 API(`FcmDeliveryReceiptService`)의 기존 테스트가 그대로 통과한다.
- [x] 10. 실제 MySQL 8에서 1~4번과 같은 건수가 나온다. `fcm_outbox` 대상 건수 조회의 `EXPLAIN`이 `PRIMARY` 범위 읽기이고 결과를 이 문서 10절에 남긴다. `RetentionOutboxExemptMySqlTest`(`RETENTION_MYSQL_URL`, `@Tag("retention-mysql")`)로 확인했다(2026-12-13, 10절).
- [x] 11. 탈퇴 30일 뒤 삭제의 기존 테스트(`WithdrawnMemberPurgeServiceTest`)가 고치지 않고 통과한다(4.6절의 동작이 바뀌지 않는다).
- [x] 12. `./gradlew :backend:widyu-api:test`가 통과한다.

## 8. 영향 범위 / 마이그레이션

- **스키마 변경 없음.** 칸, 인덱스, Flyway 버전 파일을 더하지 않는다. 필요한 칸(`notification_type`, `recipient_member_id`, `related_member_id`)이 모두 있다.
- 고칠 파일(구현 PR):
  - `backend/widyu-api/src/main/java/com/widyu/retention/application/RetentionTarget.java`
  - `backend/widyu-domain/src/main/java/com/widyu/fcm/NotificationType.java`(도착 측정 여부 메서드)
  - `backend/widyu-api/src/main/java/com/widyu/fcm/application/FcmDeliveryReceiptService.java`(위 메서드 사용)
  - `backend/widyu-api/src/test/java/com/widyu/retention/repository/RetentionPurgeRepositoryTest.java`, `RetentionFixture.java`(종류, 관련 회원을 받는 발송 행 고정값)
  - `backend/widyu-api/src/test/java/com/widyu/retention/application/RetentionPurgeServiceTest.java`(`FCM_OUTBOX`도 제외 건수를 세게 되어 목 설정이 필요하면)
  - `backend/widyu-api/src/test/java/com/widyu/retention/repository/RetentionOutboxExemptMySqlTest.java`(새 파일, `RETENTION_MYSQL_URL`이 있을 때만 실행). 처음 구현 커밋에는 환경이 없어 빠졌고, Codex 검수 BLOCKER(인수조건 10번 미충족) 뒤 일회용 컨테이너로 더했다
  - `backend/widyu-domain/src/test/java/com/widyu/fcm/NotificationTypeTest.java`(도착을 재는 종류 셋)
  - 문서: LLD-0136 4.1 표 1번 행과 그 아래 「발송 대기는 참가자도 대상」 문장, 2단계 인수조건 「같은 회원의 `fcm_outbox`는 참가자여도 지워진다」, `backend/CLAUDE.md`의 `retention` 절, 이 문서의 체크
- 개발 서버: `dry-run`이 켜져 있어 지우는 것이 없다. `fcm_outbox` 기록의 `exempt_rows`가 `NULL`에서 숫자로 바뀐다.
- 운영 서버: 아직 없다. 운영에서 `dry-run`을 끄기 전에 실증 참가자가 `study_participation`에 등록돼 있어야 이 제외가 걸린다(LLD-0136 8.2와 같다).
- 남는 행에는 알림 제목과 본문, `data_payload`의 어르신 이름이 들어 있다. 참가자의 사건, 판정 기록과 같은 기간 남는다.

## 9. 미결정 사항 (Open Questions)

2026-12-13 구현(#1272)은 여섯 항목 모두 「답 전 동작」대로 했다. 스키마, 탈퇴 삭제, 내보내기, 알림센터 조건을 바꾸지 않았다. 답이 오면 해당 항목만 따로 바꾼다.

- [ ] 1. **(기획)** 참가자 어르신의 보호자가 탈퇴하면, 그 보호자가 받은 긴급 알림의 도착 기록을 탈퇴 30일 뒤에도 남겨야 하나. 지금은 지운다(판정별 첫 도착 시각은 남는다). 남기려면 탈퇴 삭제 조건과 함께 토큰 칸 스키마 변경(`V23`)이 필요하다(4.6절). **답 전 동작(제안): 지금처럼 지운다.**
- [ ] 2. **(기획, 팀)** 「참여 종료일부터 1년」을 어떻게 집행하나. 서버에 참여 종료일이 없고 `ENDED`로 바꾸는 기능도 없으며, 정상 종료한 참가자는 삭제 처리 표시를 찍을 수 없다(4.7절). 종료일을 어디에 기록할지(새 칸, 또는 `research_until`을 종료일 + 1년으로 적기), 1년이 지나면 모든 연구 자료 표를 자동으로 지울지 수동 절차로 둘지 정해야 한다. **답 전 동작(제안): 모든 표가 지금처럼 `deletion_processed_at`이 찍힐 때까지 남긴다.** → 2026-12-13 기획자 답변으로 LLD-0226(#1276)이 참여 종료일 칸과 관리자 API를 더하고, 이 표를 포함한 모든 참가자 조건에 「종료일에서 1년이 지나지 않음」을 더했다.
- [ ] 3. **(기획)** 남기는 범위가 긴급 알림 세 종류(본인확인 S01, 위급 S04/S06, 도움 요청 K01)로 충분한가. 같은 사건의 후속 알림(정상 종료 안내 S08, 도움 요청 취소 K02)과 일반 알림은 도착을 재지 않아 참가자도 30일에 지운다. **답 전 동작(제안): 세 종류만 남긴다.**
- [ ] 4. **(기획)** 위급 S04/S06, 도움 요청 K01의 알림센터 항목(제목, 본문, 읽은 시각)도 발송 행과 함께 180일 넘게 DB에 남는다. 앱 목록에는 보이지 않는다. 괜찮은가. **답 전 동작(제안): 남긴다(4.5절).** 지워야 하면 `FCM_NOTIFICATION` 조건을 따로 바꾼다.
- [ ] 5. **(기획)** DB 장애 때 Redis로 보낸 긴급 알림은 발송 행이 없고 폰 도착도 재지 않는다. 복구 뒤 생기는 알림센터 행은 참가자도 180일에 지운다. 남겨야 하나. **답 전 동작(제안): 지금처럼 둔다.**
- [ ] 6. **(사용자)** 보호자별 도착을 회차 zip이나 알림 기록 CSV에 실어야 하나. 지금은 판정별 첫 도착만 싣는다. **답 전 동작(제안): 내보내기는 바꾸지 않고 필요하면 DB에서 직접 조회한다.**

## 10. 참고

- 보관 정리 조건과 실행 계획: LLD-0136 4.1, 5.2, 10.1절
- 폰 도착 신호: LLD-0181, `FcmDeliveryReceiptService`
- 위급 알림 접수: `IncidentEscalation.notificationFor`, `IncidentService.selfCheckMessage`
- 탈퇴 30일 뒤 삭제: LLD-0187 4.1, `WithdrawnMemberPurgeStep.FCM_OUTBOX`
- 내보내기: LLD-0131, LLD-0188, `IncidentAlertRecordRepository`
- MySQL 실행 계획: 아래 10.1절

### 10.1 실제 MySQL 8 확인 (인수조건 10번)

처음 구현 때(2026-12-13 오전)는 로컬에 `*_MYSQL_URL` 환경변수와 MySQL 컨테이너가 없어 미실행이었다. Codex 검수 BLOCKER 뒤 같은 날 일회용 컨테이너로 실행했다.

- 환경: 로컬 Docker `mysql:8.0`(8.0.44, 기본 설정), `127.0.0.1:13372`에만 바인딩한 일회용 컨테이너, 시험용으로 새로 정한 DB `retention_1272`. 개발, 운영 DB에는 접속하지 않았다. 실행 뒤 컨테이너와 볼륨을 지웠다.
- 스키마: 기존 `*MySqlTest`처럼 `@DataJpaTest` + `ddl-auto=create`. `fcm_outbox`(`PRIMARY`, `recipient_member_id`, `member_fcm_token_id`, `idx_fcm_outbox_due`)와 `study_participation`(`PRIMARY`, `member_id`, 두 UK)의 인덱스가 `V1__baseline.sql`과 이름, 칸이 같음을 `information_schema.statistics`로 확인했다.
- 명령: `RETENTION_MYSQL_URL=jdbc:mysql://127.0.0.1:13372/retention_1272 DB_USERNAME=root DB_PASSWORD=<시험용> ./gradlew :backend:widyu-api:test --tests 'com.widyu.retention.repository.RetentionOutboxExemptMySqlTest' --rerun`. 2건 통과.

**건수 대조**

| 자료 | 대상 | 제외 | 기대 |
| --- | --- | --- | --- |
| 인수조건 1~4번 자료(H2 테스트와 같은 7행) | 4 | 3 | H2와 같다 |
| 합성 6,000행(아래) | 4,056 | 348 | 넣으면서 조건대로 직접 센 값과 같다 |

합성 자료: 어르신 20명(삭제 처리 전 참가자 3, 삭제 처리 마친 참가자 1)과 보호자 20명, 발송 행 6,000건. `created_at`은 PK와 함께 1시간씩 늘려 250일에 걸쳤다(경계 PK 5,288). 종류 여섯(`HEART_RATE_EMERGENCY`, `SELF_HELP_REQUESTED`, `SAFETY_SELF_CHECK`, `MEDICATION_PROOF_MISSING`, `ALBUM_CREATED`, 빈 값), 상태 다섯(`SENT`, `EXPIRED`, `EXHAUSTED`, `CANCELLED`, `PENDING`), 일곱 행에 하나는 관련 회원을 비웠다. `ANALYZE TABLE` 뒤에 쟀다.

**`EXPLAIN SELECT COUNT(*) FROM fcm_outbox WHERE <targetCondition()>`** (같은 파라미터, 관련 열만)

| id | select_type | table | type | key | rows | filtered | Extra |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | PRIMARY | fcm_outbox | range | PRIMARY | 2917 | 28.59 | Using where |
| 3 | SUBQUERY | study_participation | ALL | NULL | 4 | 25.0 | Using where |
| 2 | SUBQUERY | study_participation | ALL | NULL | 4 | 25.0 | Using where |

해석:

- `fcm_outbox`는 LLD가 기대한 대로 PK 범위 읽기(`range`, `PRIMARY`)다. 종류, 관련 회원 조건은 읽은 행에 거는 `Using where`다. `rows` 2917은 옵티마이저 추정치이고 실제 범위는 경계 앞 5,287행이다.
- 참가자 하위 질의 둘(받는 사람, 관련 회원)은 `DEPENDENT SUBQUERY`가 아니라 `SUBQUERY`라 문장마다 한 번 평가된다. `study_participation`이 4행이라 `ALL`이다. 이 표는 관리자가 등록하는 작은 표라 운영에서도 같을 것으로 본다(추정). 조건이나 인덱스를 바꿀 필요는 없다고 판단했다.
- 시간은 재지 않았다. 합성 자료와 기본 버퍼 풀 설정이라 절대 시간의 의미가 작다.
