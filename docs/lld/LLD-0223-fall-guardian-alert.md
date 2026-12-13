# LLD-0223: 넘어짐 사건에서 어르신이 응답하지 않거나 도움을 요청하면 보호자에게 알린다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Draft |
| Issue | #1271 |
| 관련 ADR | [ADR-0039](../adr/ADR-0039-two-stage-guardian-alert-and-safe-zone-notice.md) 결정 9 개정 필요(8절), [ADR-0035](../adr/ADR-0035-alert-decision-and-incident.md), [ADR-0038](../adr/ADR-0038-self-check-first-safety-flow.md) |
| 선행 LLD | [LLD-0054](LLD-0054-incident.md)(사건), [LLD-0077](LLD-0077-initial-alert-leader-only.md)(1차는 방장만), [LLD-0081](LLD-0081-second-alert-and-stop-records.md)(3분 뒤 2차와 보호자 대응), [LLD-0083](LLD-0083-watch-self-help-request.md)(새 위급 알림 종류를 더한 선례), [LLD-0085](LLD-0085-self-check-prompt-displayed.md)(확인 화면 수신), [LLD-0131](LLD-0131-alert-record-export.md)(알림 기록 CSV), [LLD-0198](LLD-0198-fcm-notification-contract.md)(FCM 계약) |
| 관련 LLD | [LLD-0221](LLD-0221-fall-impact-server-detection.md)(#1264, 넘어짐 판정을 부르는 조건. 사건을 여는 데까지) |
| 작성자 | Claude / WIDYU-server-feature-1271 |
| 작성일 | 2026-12-13 (기준 develop `56e9de29`) |

## 1. 목적 / 배경

넘어짐 사건(코드 이름 `FALL_SUSPECTED`)이 열려도 어르신이 「괜찮으세요?」에 답하지 않거나 도움을 요청했을 때 보호자에게 아무 알림이 가지 않는다. 사건 상태만 `ESCALATED`로 바뀐다. 어르신 확인 푸시 본문은 「답이 없으면 가족에게 알립니다」인데 실제로는 알리지 않는다.

PM 답(2026-12-12): 넘어짐(충격)마다 보내지 않는다. 판정 서버가 그 충격을 위급(`ALERT`)으로 판단해 넘어짐 사건이 열린 경우에만, 어르신이 응답하지 않거나 「도움 요청」을 하면 심박과 같이 방장에게 먼저, 3분 뒤 보호자 전원에게 보낸다. 위급이 아닌 충격은 기록만 한다.

이 LLD는 심박 위급의 1차, 2차 보호자 알림 경로에 넘어짐 사건을 태운다. 새 표나 넘어짐 전용 경로를 만들지 않고, 심박과 워치 도움 요청만 받던 종류 조건에 넘어짐을 더한다. 다르게 하는 것은 알림 종류 하나(문구와 앱 화면이 심박과 달라야 하므로)와 옛 사건 정리 마이그레이션 하나뿐이다.

### 1.1 지금 코드에서 넘어짐이 막히는 자리 (develop `56e9de29`에서 확인)

| 자리 | 지금 조건 | 넘어짐 결과 |
| --- | --- | --- |
| `IncidentRepository.findDueIds` | 마감 지난 `HR_ANOMALY`, 또는 `SELF_HELP_REQUEST` | 넘어짐은 1차 후보가 아니다 |
| `IncidentRepository.escalateTimedOutIfDue` | `kind = HR_ANOMALY` | 넘어짐은 이 경로로 올라가지 않는다 |
| `IncidentRepository.escalateFallTimedOut` + `IncidentEscalation.escalateFallTimedOut` + `IncidentTimeoutScheduler` 44행 | 넘어짐 전용 벌크 UPDATE | 상태만 `ESCALATED`, 알림 없음 |
| `IncidentRepository.claimInitialAlertIfDue` | `HR_ANOMALY` 또는 `SELF_HELP_REQUEST`, `ESCALATED` 즉시 조건은 `HR_ANOMALY`만 | 1차 게이트를 못 잡는다 |
| `IncidentEscalation.enqueueInitialAlert` 125~129행 | 두 종류가 아니면 `IllegalArgumentException` | 1차를 못 만든다 |
| `IncidentEscalation.notificationFor` 162~188행 | 기본 `HEART_RATE_EMERGENCY`(S04, S06), 도움 요청만 `SELF_HELP_REQUESTED`(K01) | 넘어짐 문구가 없다 |
| `IncidentRepository.findSecondAlertDueIds`, `claimSecondAlertIfDue` | `kind IN (HR_ANOMALY, SELF_HELP_REQUEST)` | 2차 후보가 아니다 |
| `IncidentEscalation.sendSecondAlertIfDue` 81~84행 | `supportedKind`가 두 종류, 시간 창 만료(`expiredHeart`)는 심박만 | 2차를 닫는다 |

종류 조건이 있지만 이 기능과 상관없어 그대로 두는 자리:

- `IncidentRepository.respond`: `SELF_HELP_REQUEST`만 뺀다. 넘어짐 응답(OK, HELP)은 이미 받는다. HELP면 `ESCALATED`, 마감 안 OK면 `OK_CLOSED`다.
- `IncidentRepository.markPromptDisplayed`: 심박만 마감을 옮긴다. 넘어짐은 `opened_at_ms + 60초` 고정이다(LLD-0085). 바꾸지 않는다(9절 Q3).
- `IncidentRepository.cancelSecondAlertIfPending`: 도움 요청이 아닌 사건은 시간 창 안에서만 2차를 취소한다. 넘어짐도 이 규칙을 그대로 받는다.
- `IncidentRepository.cancelHelpRequest`, `IncidentService.openHelpRequest`, `findPending`: 도움 요청 전용. 그대로.
- `IncidentService.applyRespond`: OK 안내(S08)와 상황 종료는 심박만이다. 넘어짐 OK는 보호자에게 아무것도 보내지 않는다(PM 답: 무응답, 도움 요청일 때만 보낸다).
- `IncidentService.resolve`: 상황 종료 기록은 심박과 도움 요청만이다. 넘어짐은 `RESOLVED` 상태가 2차 게이트(`state IN (OPEN, CHECKING, ESCALATED)`)를 막으므로 더할 필요가 없다.
- `IncidentStatusResponse.isEnded`: 도움 요청이 아니면 마지막 감지 + 시간 창(기본 5분)에 끝난다. 넘어짐도 그대로 받는다.
- `IncidentAlertExportService.ALERT_KINDS`: 이미 `HR_ANOMALY`, `FALL_SUSPECTED`다.
- `FollowupCardService.issueIfEnabled`: 이미 넘어짐(`FALL_V1`)을 받는다.
- `DevIncidentService`: 심박 시험 전용. 넘어짐 시험 API는 범위 밖이다.

어르신 확인 푸시 문구 「괜찮으세요? / 지금 상태를 알려주세요. 답이 없으면 가족에게 알립니다.」는 `IncidentService.selfCheckMessage`(536~557행)의 넘어짐 분기에 상수로 있다. 이 LLD가 구현되면 문구가 실제 동작과 맞게 된다. 바꾸지 않는다.

## 2. 범위

### In scope

- `widyu-domain`: `NotificationType`에 넘어짐 위급 알림 종류 하나(`FALL_EMERGENCY`, 이름은 9절 Q2에서 앱과 맞춘다). `NotificationContracts`에 그 종류의 data 키.
- `widyu-api`:
  - `IncidentRepository`: 1.1절 표의 1차, 2차 조건에 `FALL_SUSPECTED`를 더한다. `escalateFallTimedOut`을 지운다.
  - `IncidentEscalation`: `enqueueInitialAlert`, `sendSecondAlertIfDue`, `notificationFor`에 넘어짐을 더한다. `escalateFallTimedOut`을 지운다.
  - `IncidentTimeoutScheduler`: `escalateFallTimedOut` 호출을 지운다.
  - `NotificationCopy`: 넘어짐 1차, 2차 문구 자리와 종류별 허용 규칙. **문구 내용은 PM 답을 받아 채운다(9절 Q1).**
  - Flyway `V22__close_legacy_fall_incidents.sql`: 보호자 알림 없이 남은 옛 넘어짐 사건을 닫는다(4.2절).
- 테스트, `docs/contracts/fcm-contract.json`(계약 내보내기 테스트가 다시 쓴다), `backend/CLAUDE.md`의 `incident` 절, ADR-0039 결정 9 개정.

### Out of scope

- 넘어짐 판정을 부르는 조건, 충격 묶기, 사건 열기(#1264, LLD-0221). 이 LLD는 사건이 열린 뒤부터다.
- 넘어짐 사건의 확인 화면 수신(`prompt-displayed`) 마감 연장. 지금처럼 60초 고정(9절 Q3).
- 워치 도움 요청을 열린 넘어짐 사건에 붙이기. 지금처럼 별도 `SELF_HELP_REQUEST` 사건이 된다(9절 Q4).
- 넘어짐 OK 안내(심박 S08에 해당하는 「괜찮다고 하셨어요」). PM 답 범위 밖이라 보내지 않는다.
- DB 장애 저하 경로(LLD-0086)의 넘어짐 처리, 개발 서버 넘어짐 시험 API, 넘어짐 전용 아이콘, 넘어짐 사건 여러 건 묶기(같은 충격은 LLD-0221이 한 사건으로 묶는다).
- 앱 화면과 문구(위듀 확인 화면이 심박 문구를 띄우는 문제 포함, 9절 Q5).

### 충돌 지도 (#1264)

| 대상 | #1264 (LLD-0221) | 이 이슈 | 충돌 |
| --- | --- | --- | --- |
| `SensorBatchService`, `FallAssessmentService`, `FallAssessmentClient` | 고친다 | 고치지 않는다 | 없음 |
| `IncidentService.openForAlert` | 그대로 부른다 | 그대로 둔다 | 없음 |
| Flyway | `V21__fall_impact.sql` | `V22__close_legacy_fall_incidents.sql` | 번호만. **#1264를 먼저 머지한다.** V22가 먼저 들어가면 뒤에 온 V21을 Flyway가 순서 밖으로 보고 기동 검증에서 멈춘다(`outOfOrder` 기본 false). 순서가 뒤집히면 머지 전에 번호를 바꾼다 |
| `backend/CLAUDE.md` `incident`, `sensor` 절 | 판정 호출 서술을 고칠 수 있다 | 116행 무응답 서술을 고친다 | 같은 파일의 다른 줄. 늦게 머지하는 쪽이 다시 맞춘다 |
| ADR | ADR-0033 결정 1 개정 | ADR-0039 결정 9 개정 | 없음 |

## 3. 인터페이스 / API

HTTP API는 바뀌지 않는다. 보호자 앱이 받는 FCM 알림 종류가 하나 늘어난다.

### 3.1 새 알림 종류

`NotificationType`에 다음 값을 더한다. 속성은 같은 위급 알림인 `SELF_HELP_REQUESTED`와 같다.

| 속성 | 값 | 이유 |
| --- | --- | --- |
| 이름 | `FALL_EMERGENCY` (9절 Q2) | `HEART_RATE_EMERGENCY`와 짝 |
| `fcmCategory` | `HEART_MESSAGE` | 위급 알림이 모두 쓰는 값. LLD-0083도 새 `FcmCategory`를 만들지 않았다 |
| `centerFilter` | `LOCATION` | 심박 위급, 도움 요청과 같은 탭 |
| `deliveryMode` | `PUSH_AND_CENTER` | |
| `priority` | `CRITICAL` | 기기 도착 신호(`deliveryId`, LLD-0181) 대상이 된다(`FcmDeliveryReceiptService.tracksDeviceReceipt`) |
| `retentionClass` | `HEART_EMERGENCY_180D` | 위급 알림 180일 보관. 이름은 심박이지만 도움 요청도 쓴다 |
| `settingGroup` | `SAFETY` | 보호자가 끌 수 없다(`FcmEligibility`) |
| `foregroundPresentation` | `MODAL` | 이 값 때문에 `NotificationContracts.appMustHandle`이 참이 된다 |
| `deepLinkTemplate` | `/location?seniorId={seniorId}` | 심박 위급과 같다 |
| `copyCode` | PM이 정한 코드(9절 Q1) | |
| `icon` | `HEART_DANGER` | 위급 아이콘을 같이 쓴다. 넘어짐 아이콘은 앱에 없다 |

**`HEART_RATE_EMERGENCY`를 다시 쓰지 않는 이유(코드 근거).**

1. 문구: `NotificationCopy.allowed`가 `HEART_RATE_EMERGENCY`에 S01, S03, S04, S06만 허용한다. 모두 「심박」 문구다.
2. 중복 차단: `DegradedAlertMarker.alreadyAlerted`는 DB 장애 저하 경로가 이미 알린 시니어의 `HEART_RATE_EMERGENCY` 긴급 행을 발송 취소한다. 넘어짐을 같은 종류로 보내면 그 시니어에게 저하 표식이 남아 있는 동안 넘어짐 알림이 「이미 알린 심박 위급」으로 지워진다.
3. 앱 화면: 보호자 앱은 `notificationType`으로 위급 화면을 고른다. 같은 종류면 심박 화면이 뜬다.

### 3.2 data 키 (보호자 앱 수신)

`notificationFor`가 심박, 도움 요청과 같은 키를 싣는다. 넘어짐 사건은 늘 판정(`decision_record`)에서 열리므로 `decisionId`가 늘 있다(`IncidentService.openForAlert(DecisionRecord, FALL_SUSPECTED)`만 넘어짐 사건을 만든다).

| 키 | 존재 | 값 |
| --- | --- | --- |
| `entityId` | REQUIRED | 사건 ref(`inc-...`) |
| `safetyEventId` | REQUIRED | 사건 ref. 보호자 대응 기록(`POST /api/v1/incidents/{incidentId}/guardian-response`)과 상태 조회에 쓴다 |
| `seniorId` | REQUIRED | 시니어 `Member.id` |
| `seniorName` | REQUIRED | 시니어 이름. 전화번호는 싣지 않는다(#1099) |
| `deliveryStage` | REQUIRED | `INITIAL_ALERT` 또는 `SECOND_ALERT` |
| `decisionId` | REQUIRED | 사건을 연 넘어짐 판정 ID |

공통 봉투 키(`notificationType`, `deepLink`, `deliveryId` 등)는 LLD-0198 `ENVELOPE` 그대로다. 예시(1차):

```json
{
  "notificationType": "FALL_EMERGENCY",
  "deepLink": "/location?seniorId=28",
  "entityId": "inc-0123456789abcdef0123456789abcdef",
  "safetyEventId": "inc-0123456789abcdef0123456789abcdef",
  "seniorId": "28",
  "seniorName": "<시니어 이름>",
  "deliveryStage": "INITIAL_ALERT",
  "decisionId": "dec-0123456789abcdef0123456789abcdef",
  "deliveryId": "1234"
}
```

FCM `notification`(제목, 본문)도 함께 간다(`FcmHttpTransport`는 `DATA_ONLY`가 아니면 `notification`을 싣는다). 같은 사건의 1차와 2차는 `eventId`(사건 ref)가 같다.

### 3.3 앱이 이 종류를 모를 때의 위험

앱 담당 답이 없다(9절 Q2). 코드로 알 수 있는 것과 모르는 것을 나눈다.

- 확인한 것: 푸시에 `notification`이 실리므로 앱이 백그라운드면 OS가 제목과 본문을 띄운다. 알림센터 목록에는 위치 탭, 위급 아이콘으로 나온다.
- 미확인: 앱이 앞에 있을 때 모르는 종류를 어떻게 처리하는지(무시, 일반 배너, 오류). 위급 모달이 뜨지 않을 가능성이 있다.
- 미확인: 모르는 종류에서 보호자 대응 기록을 보내지 않으면 2차가 취소되지 않는다. 그러면 3분 뒤 보호자 전원에게 2차가 간다. 알림이 더 가는 쪽이라 안전 쪽 실패지만, 방장이 이미 대응했는데도 전원이 받는다.
- 미확인: 상태 조회(`GET /api/v1/incidents/{incidentRef}/status`) 응답의 `kind`에 `FALL_SUSPECTED`가 나온다. 앱이 이 값을 모를 때의 동작.

그래서 PM 답대로 보호자 알림이 들어가기 전에는 넘어짐 판정(`sensor.fall-ai.enabled`)을 켜지 않고, 앱이 새 종류를 처리하는 것을 확인한 뒤 켠다(8.3절).

## 4. 데이터 모델

### 4.1 새 표, 새 칸 없음

- `incident`: 칸을 더하지 않는다. 넘어짐 사건도 `initial_alert_sent_at_ms`, `second_alert_due_at_ms`, `second_alert_sent_at_ms`, `second_alert_cancelled_at_ms`를 심박과 같이 쓴다. `last_detected_at_ms`는 사건을 열 때 `opened_at_ms`로 채워져 있다(`Incident` 생성자).
- `incident_guardian_response`: 그대로. 종류를 보지 않는다.
- 새 enum 값 `FALL_EMERGENCY`가 들어가는 칸은 `fcm_outbox.notification_type`, `fcm_notification.type`이다. 둘 다 V1부터 `VARCHAR(48)`이고 CHECK 제약이 없다(V1 기준 스키마 375~440행에서 확인). 이름 길이 14자. **스키마 변경이 필요 없다.** `fcm_category`는 기존 값 `HEART_MESSAGE`를 쓰고 V2에서 이미 `VARCHAR(32)`다.
- `IncidentKind`, `IncidentState`, `GuardianResponseType`에는 값을 더하지 않는다.

### 4.2 Flyway `V22__close_legacy_fall_incidents.sql` (데이터만)

**필요한 이유.** 1차 후보 조회(`findDueIds`)의 심박 조건에는 `state = ESCALATED AND initial_alert_sent_at_ms IS NULL`이 있고 시각 제한이 없다. 넘어짐을 이 조건에 더하면, 지금까지 넘어짐 전용 경로가 `ESCALATED`로만 올려 두고 보호자 알림 없이 남긴 옛 넘어짐 사건이 배포 직후 첫 폴링에서 한꺼번에 방장에게 간다. 며칠 전 사건의 위급 알림이 지금 가는 것이다.

개발 서버 DB에 그런 행이 있는지는 **미확인**이다(넘어짐 판정은 기본 꺼짐이지만 켰던 적이 있는지 모른다). 없으면 0건 갱신으로 끝난다.

```sql
-- 넘어짐 사건도 보호자 알림을 받게 되면서(LLD-0223), 그 전에 보호자 알림 없이 남은 넘어짐 사건이
-- 배포 직후 한꺼번에 알리지 않도록 상황을 닫는다. 닫는 시각은 지금 상태 조회가 계산해 보여 주는
-- 종료 시각(마지막 감지 + 기본 시간 창 5분)과 같다.
UPDATE `incident`
   SET `situation_ended_at_ms` = COALESCE(`last_detected_at_ms`, `opened_at_ms`) + 300000
 WHERE `kind` = 'FALL_SUSPECTED'
   AND `initial_alert_sent_at_ms` IS NULL
   AND `situation_ended_at_ms` IS NULL
   AND `state` IN ('OPEN', 'CHECKING', 'ESCALATED');
```

- `situation_ended_at_ms`를 고른 이유: 1차 게이트(`claimInitialAlertIfDue`)와 2차 게이트가 이미 `situation_ended_at_ms IS NULL`을 요구한다. `initial_alert_sent_at_ms`를 채우면 「보호자 알림을 접수했다」는 거짓 기록이 되고 알림 기록 CSV의 `guardian_alert_queued_at_ms`에 나온다.
- `OK_CLOSED`, `RESOLVED`는 건드리지 않는다. 상태 조회의 종료 시각이 응답 시각, 판정 시각에서 바뀌지 않게 한다.
- 닫은 행이 매 폴링 후보로 계속 나오지 않도록 `findDueIds`의 넘어짐 조건에 `situation_ended_at_ms IS NULL`을 둔다(5.4절).

## 5. 처리 흐름

### 5.1 시간 순서 (기본 설정: `self-check-sec` 60, `timeout-poll-ms` 5000, `situation-window-min` 5)

| 시각 | 일 | 바뀌는 것 |
| --- | --- | --- |
| t0 | 판정 `ALERT` → `IncidentService.openForAlert(record, FALL_SUSPECTED)` | 사건 `CHECKING`, `respond_by_ms = t0 + 60초`, 어르신 확인 푸시(지금과 같음) |
| t0 ~ t0+60초 | 어르신 OK | `OK_CLOSED`. 보호자 알림 없음. 후속 카드는 켜져 있으면 발급(지금과 같음) |
| t0 ~ t0+60초 | 어르신 HELP(`POST /api/v1/incidents/{id}/response`) | `ESCALATED`(지금과 같음). 다음 폴링(5초 안)에 1차 |
| t0+60초 뒤 첫 폴링 | 무응답 | `escalateTimedOutIfDue`가 `ESCALATED`로, 같은 트랜잭션의 1차 게이트가 방장에게 1차 |
| 1차 + 180초 뒤 첫 폴링 | 보호자 대응 없음, 사후 판정 없음, 시간 창 안 | 활성 보호자 전원에게 2차 |
| 1차 ~ 2차 전 | 보호자 대응(`guardian-response`) | 2차 취소(`second_alert_cancelled_at_ms`) |
| 1차 ~ 2차 전 | 보호자 사후 판정(`outcome`) | `RESOLVED`. 2차 게이트가 닫는다 |

무응답 1차는 t0+60초~65초, 2차는 t0+240초~250초쯤이다. 시간 창(t0+300초) 안이라 2차가 창 만료로 닫히지 않는다. 폴링이 50초 넘게 밀리면 2차가 창 만료로 닫힌다. 심박과 같은 한계다.

### 5.2 1차 (방장)

`IncidentTimeoutScheduler.escalateTimedOut` → 사건마다 `IncidentEscalation.escalateIfDue`(`REQUIRES_NEW`). 지금 심박 경로 그대로다.

1. `escalateTimedOutIfDue`: 종류 조건을 `kind IN (HR_ANOMALY, FALL_SUSPECTED)`로 넓힌다. `OPEN`, `CHECKING`이고 마감이 지났으면 `ESCALATED`.
2. `claimInitialAlertIfDue`: 종류 조건에 `FALL_SUSPECTED`를 더하고, `ESCALATED`면 마감 전이라도 잡는 조건(HELP 경로)도 `kind IN (HR_ANOMALY, FALL_SUSPECTED)`로 넓힌다. 한 건을 바꾼 트랜잭션만 다음으로 간다. 이 UPDATE가 `initial_alert_sent_at_ms = now`, `second_alert_due_at_ms = now + 180000`을 쓴다.
3. `enqueueInitialAlert`: 허용 종류에 `FALL_SUSPECTED`를 더한다. 방장 고르기(활성 방장 중 `FamilyMembership.id`가 가장 작은 한 명)와 수신자 없음 처리는 그대로다.
4. `notificationFor`: 종류가 `FALL_SUSPECTED`면 `FALL_EMERGENCY`와 넘어짐 1차 문구 코드. data는 3.2절. `FcmSendDto.decisionId`에 사건의 `decision_id`를 싣는다(지금 코드 그대로).
5. `FcmOutboxService.enqueue`가 같은 트랜잭션에서 outbox 행과 알림센터 행을 만든다. 커밋 뒤 전송.

`IncidentEscalation.escalateFallTimedOut`, `IncidentRepository.escalateFallTimedOut`, 스케줄러의 호출 한 줄을 지운다. 1번이 같은 일을 한다.

`sensor.incident.self-check-first=false`(확인 없이 바로 알림)는 심박 `attachOrOpen`에서만 읽는다. 넘어짐은 이 설정과 상관없이 늘 어르신 확인 먼저다. 지금 코드와 같다.

### 5.3 2차 (보호자 전원)와 보호자 대응

`IncidentTimeoutScheduler.pollSecondAlerts` → `IncidentEscalation.sendSecondAlertIfDue`(`REQUIRES_NEW`, 사건 행 잠금).

1. `findSecondAlertDueIds`, `claimSecondAlertIfDue`: `kind IN (HR_ANOMALY, SELF_HELP_REQUEST, FALL_SUSPECTED)`.
2. `sendSecondAlertIfDue`: `supportedKind`에 넘어짐을 더한다. 시간 창 만료 검사는 심박과 넘어짐에 같이 건다(도움 요청만 빼던 지금 `cancelSecondAlertIfPending`, `IncidentStatusResponse.isEnded`와 같은 기준). 그 밖의 게이트(상태, 상황 종료, 보호자 대응 있음)는 그대로다.
3. `notificationFor(…, "SECOND_ALERT")`: `FALL_EMERGENCY`와 넘어짐 2차 문구 코드. `eventId`는 1차와 같은 사건 ref다.
4. 활성 보호자 전원에게 한 건씩 enqueue(지금 코드 그대로).

보호자 대응(`IncidentService.recordGuardianResponse`)은 종류를 보지 않는다. 넘어짐 사건에도 그대로 2차를 취소한다. 취소 조건(도움 요청이 아니면 마지막 감지 + 시간 창 안)도 그대로다.

### 5.4 1차 후보 조회

`findDueIds`의 첫 조건을 넘어짐으로 넓힌다. 넘어짐에는 `situation_ended_at_ms IS NULL`을 더해 4.2절에서 닫은 행을 후보에서 뺀다. 심박 조건은 바꾸지 않는다(심박 행의 동작을 이 이슈에서 바꾸지 않기 위해).

```text
(kind = HR_ANOMALY  AND (마감 지난 OPEN/CHECKING  또는  ESCALATED이고 1차 없음))
OR (kind = FALL_SUSPECTED AND situation_ended_at_ms IS NULL
    AND (마감 지난 OPEN/CHECKING  또는  ESCALATED이고 1차 없음))
OR (kind = SELF_HELP_REQUEST AND …지금 그대로…)
```

### 5.5 판정 기록과 알림 기록

- 판정 기록 `alert_delivered`, `alert_at_ms`: outbox 행에 `decision_id`가 실리므로 `FcmOutboxTransactions.markDecisionDelivered`가 넘어짐 판정 행에도 첫 전송 성공을 적는다. 코드 변경 없음. 지금까지 넘어짐 판정 행은 보호자 알림이 없어 늘 `alert_delivered=false`였다.
- 기기 도착(`device_received_at`, `alert_device_received_at_ms`): `CRITICAL`이라 `deliveryId`가 실린다. 앱이 도착 신호를 보내면 채워진다(위듀케어가 부르는지는 as-built 기준 미확인).
- 알림 기록 CSV(LLD-0131): 넘어짐 행의 `guardian_alert_queued_at_ms`, `guardian_push_delivered`, `guardian_push_delivered_at_ms`가 채워진다. 코드 변경 없음.

## 6. 예외 / 에러 처리

새 오류 코드는 없다. HTTP 응답이 바뀌는 API가 없다.

| 상황 | 동작 |
| --- | --- |
| 시니어에게 가족이 없음, 활성 방장 없음 | 심박과 같다. WARN(`incidentRef`), 1차 게이트는 잡힌 채 커밋, 알림 없음. 2차는 예정대로 전원 확인 |
| 활성 방장이 둘 이상 | 심박과 같다. id가 작은 한 명, WARN |
| 넘어짐 문구 코드가 카탈로그에 없음 | `NotificationCopy.of`가 `IllegalArgumentException`. 사건별 `REQUIRES_NEW`가 롤백되어 다음 폴링에 다시 시도하고 매번 WARN. 인수조건 AC9가 두 단계 문구를 모두 확인해 머지 전에 막는다 |
| 한 사건 처리 실패 | 지금과 같다. 스케줄러가 WARN(`incidentId`, 예외 클래스명)을 남기고 다음 사건으로 간다 |
| 늦은 OK(마감 뒤) | 지금과 같다. 응답은 남고 상태는 `ESCALATED`. 1차는 이미 갔고 2차는 보호자 대응이 없으면 간다 |
| 늦은 HELP(마감 뒤) | 응답만 남는다. 1차는 마감 때 이미 갔다 |

로그에는 지금처럼 식별자와 건수만 남긴다. 좌표, 센서 값, 판정 사유를 넣지 않는다.

## 7. 인수조건 (Acceptance Criteria)

- [ ] AC1. 넘어짐 사건이 `CHECKING`으로 마감을 넘기면 스케줄러 한 번에 상태가 `ESCALATED`가 되고, `initial_alert_sent_at_ms`가 채워지고, `second_alert_due_at_ms = initial_alert_sent_at_ms + 180000`이며, 활성 방장 한 명에게 `FALL_EMERGENCY` outbox 행이 하나 생긴다(`emergency=true`, `decision_id` = 사건의 판정 ID, data `deliveryStage=INITIAL_ALERT`).
- [ ] AC2. 넘어짐 사건에 마감 안 HELP를 저장하면 마감 전이라도 다음 스케줄러 실행에서 AC1과 같은 1차가 방장에게 간다.
- [ ] AC3. 넘어짐 사건에 마감 안 OK를 저장하면 `OK_CLOSED`이고 보호자 outbox 행이 0건이다. 스케줄러를 돌려도 0건이다.
- [ ] AC4. 1차 뒤 180초가 지나고 보호자 대응과 사후 판정이 없으면 활성 보호자 전원에게 `FALL_EMERGENCY` 행이 한 건씩 생긴다(`deliveryStage=SECOND_ALERT`, `eventId`는 1차와 같음). 비활성 보호자는 받지 않는다.
- [ ] AC5. 2차 전에 보호자 한 명이 대응을 기록하면 `second_alert_cancelled_at_ms`가 채워지고 2차 행이 0건이다.
- [ ] AC6. 2차 전에 사후 판정으로 `RESOLVED`가 되면 2차 행이 0건이다.
- [ ] AC7. data에 3.2절의 여섯 키가 있고, 계약 검증기(`NotificationContracts`)가 접수 단계와 전송 단계에서 위반을 내지 않는다.
- [ ] AC8. 넘어짐 1차의 FCM 전송이 성공하면 그 판정 기록의 `alert_delivered=true`, `alert_id`, `alert_at_ms`가 채워진다.
- [ ] AC9. `NotificationCopy.of(FALL_EMERGENCY, <1차 코드>, {시니어 이름})`와 `<2차 코드>`가 PM이 준 문구로 렌더링된다. 심박 코드(S04, S06)나 K01을 `FALL_EMERGENCY`로 부르면 `IllegalArgumentException`이다.
- [ ] AC10. `NotificationTypeTest`(종류 수, 아이콘 배정표), `NotificationContractsTest`(앱 필수 처리 목록에 `FALL_EMERGENCY`), `PushSettingGroupTest`가 새 종류를 반영해 통과하고, `docs/contracts/fcm-contract.json`이 `NotificationContractExportTest` 출력과 같다.
- [ ] AC11. 저하 경로 표식이 있는 시니어라도 `FALL_EMERGENCY` 행은 `DegradedAlertMarker.alreadyAlerted`가 false다.
- [ ] AC12. `escalateFallTimedOut`이 코드에 없고, 넘어짐 사건의 무응답 전환은 `escalateIfDue` 한 경로로만 일어난다.
- [ ] AC13. 넘어짐 사건에 확인 화면 수신을 보내도 마감이 바뀌지 않는다(`extended=false`, `respond_by_ms - opened_at_ms = 60000`). 지금 동작 유지.
- [ ] AC14. 심박 사건과 워치 도움 요청 사건의 1차, 2차, OK 안내, 취소 동작이 바뀌지 않는다(기존 `IncidentEscalationTest`, `IncidentRepositoryTest`, `IncidentServiceTest`, `IncidentTimeoutSchedulerTest` 통과. 넘어짐 전용 경로를 기대하던 테스트는 새 동작으로 고친다).
- [ ] AC15. V22를 적용하면 `FALL_SUSPECTED`이고 1차 없음, 상황 종료 없음, 상태 `OPEN`/`CHECKING`/`ESCALATED`인 행만 `situation_ended_at_ms = COALESCE(last_detected_at_ms, opened_at_ms) + 300000`이 되고, 그 행은 `findDueIds` 후보가 아니며 보호자 outbox 행이 생기지 않는다. `OK_CLOSED`, `RESOLVED` 넘어짐 행과 심박 행은 그대로다. `FlywayMigrationMySqlTest`가 통과한다.
- [ ] AC16. 알림 기록 CSV에서 보호자 알림이 나간 넘어짐 사건 행의 `guardian_alert_queued_at_ms`가 채워진다.
- [ ] AC17. `./gradlew :backend:widyu-api:test`와 `bash scripts/harness/run-module-tests.sh domain`이 통과한다.

## 8. 영향 범위 / 마이그레이션

### 8.1 고치는 파일

| 모듈 | 파일 | 변경 |
| --- | --- | --- |
| widyu-domain | `fcm/NotificationType.java` | `FALL_EMERGENCY` 한 줄 |
| widyu-domain | `fcm/NotificationContracts.java` | 새 종류의 data 키(3.2절) |
| widyu-api | `fcm/dto/NotificationCopy.java` | 카탈로그 두 줄(문구는 PM 답), `allowed`에 넘어짐 규칙 |
| widyu-api | `incident/repository/IncidentRepository.java` | 1차, 2차 조건에 넘어짐, `escalateFallTimedOut` 삭제 |
| widyu-api | `incident/application/IncidentEscalation.java` | 종류 조건 세 곳, 알림 종류 선택, `escalateFallTimedOut` 삭제 |
| widyu-api | `incident/application/IncidentTimeoutScheduler.java` | 호출 한 줄 삭제 |
| widyu-api | `resources/db/migration/V22__close_legacy_fall_incidents.sql` | 신규(4.2절) |
| docs | `docs/contracts/fcm-contract.json` | 테스트가 다시 쓴다 |
| docs | `backend/CLAUDE.md` `incident` 절 | 「낙상은 `opened_at_ms + 60초` 그대로다 … 여기서 보호자에게 다시 알리지 않는다」를 새 동작으로 |
| docs | ADR-0039 결정 9 | 「낙상은 지금 서버 동작을 바꾸지 않는다」에 2026-12-12 PM 결정과 이 LLD를 덧붙인다 |
| 테스트 | `NotificationTypeTest`, `NotificationContractsTest`, `NotificationCopyTest`, `IncidentEscalationTest`, `IncidentRepositoryTest`, `IncidentTimeoutSchedulerTest` | 새 동작. `IncidentRepositoryTest`의 「낙상 사건이 마감을 넘기면 상태만 올라가고…」와 스케줄러 테스트의 `escalateFallTimedOut` 검증은 지운 경로라 고친다 |

`IncidentService`, `FallAssessmentService`, `FollowupCardService`, `IncidentAlertExportService`, 앱 API, Swagger는 바뀌지 않는다.

### 8.2 데이터

- V22는 데이터 UPDATE 한 문장이다. 테이블 잠금이 짧다(넘어짐 행만, `kind`에 인덱스가 없어 `incident` 전체를 훑는다. 행 수가 적어 문제 없다고 보지만 개발 서버 행 수는 미확인).
- `ddl-auto: validate`와 엔티티가 어긋날 일이 없다(칸 변경 없음).

### 8.3 배포와 켜기

- 넘어짐 판정 입구 `sensor.fall-ai.enabled`는 기본 꺼짐 그대로다. 이 LLD 배포만으로 새 넘어짐 사건은 생기지 않는다.
- PM 답: 12-16 미팅과 하루 현장 체험에서는 보호자 알림이 들어가기 전이면 넘어짐 판정을 켜지 않는다.
- 켜는 조건(제안): 이 LLD 배포, 넘어짐 문구 반영(Q1), 보호자 앱의 `FALL_EMERGENCY` 처리 확인(Q2), #1264 배포.
- 운영 서버는 아직 없다. 개발 서버 기준이다.

## 9. 미결정 사항 (Open Questions)

- [ ] **Q1. 넘어짐 보호자 알림 문구(답할 사람: PM).** 1차(방장)와 2차(전원)의 제목, 본문, 문구 코드. 심박은 1차 S04, 2차 S06이 다르고 워치 도움 요청은 K01 하나를 두 단계에 쓴다. 문구에 쓸 수 있는 값은 지금 `{시니어 이름}`뿐이다(`notificationFor`가 넘기는 값).
  - 답 전 동작(제안): 문구 두 줄과 그 테스트 기대값을 뺀 나머지를 구현한다. 문구 없이 머지하면 넘어짐 사건이 열릴 때마다 1차가 예외로 매 폴링 재시도된다(6절). 그래서 **PR은 문구를 받은 뒤 머지한다.** PM이 문구를 하나만 주면 K01처럼 두 단계에 같은 문구를 쓴다.
- [ ] **Q2. 보호자 앱이 새 알림 종류를 받으면 어떻게 처리하는지(답할 사람: 앱 담당, 질문 보냄, 답 없음).** `FALL_EMERGENCY`라는 이름으로 괜찮은지, 위급 모달을 띄우고 보호자 대응 기록과 상태 조회를 부르는지, 모르는 종류를 받으면 앞 화면에서 무엇을 하는지, 상태 조회의 `kind=FALL_SUSPECTED`를 처리하는지. 3.3절의 위험이 이 답에 달렸다.
  - 답 전 동작(제안): 서버는 새 종류로 보낸다. 앱이 처리하기 전에는 넘어짐 판정을 켜지 않는다. 앱이 이름을 바꾸자고 하면 구현 전에 이 LLD를 고친다.
- [ ] **Q3. 위듀 앱이 넘어짐 확인 화면에서도 `prompt-displayed`를 보내는지(답할 사람: 앱 담당, 질문 보냄, 답 없음).** as-built(`apiDocs/product/as-built/widyu.md` 위급 본인 확인 절)는 확인 화면이 뜨면 `prompt-displayed`가 기록된다고 적었지만 심박 사건에서 본 것이다. 서버는 지금 넘어짐 사건의 수신 신호를 받아도 마감을 옮기지 않는다(`markPromptDisplayed`가 심박만).
  - 답 전 동작(제안): 넘어짐은 지금처럼 열린 때부터 60초 고정. 앱이 보낸다고 확인되면 심박처럼 「처음 90초, 화면이 뜨면 그때부터 60초」로 맞출지 PM과 정한다. 맞추면 넘어짐 1차가 최대 30초 늦어지는 대신 화면이 늦게 뜬 어르신이 답할 시간을 잃지 않는다.
- [ ] **Q4. 넘어짐 확인 중 어르신이 워치 도움 요청을 누르면(답할 사람: PM).** 지금 `openHelpRequest`는 열린 심박 사건에만 HELP로 붙고 넘어짐 사건에는 붙지 않는다. 그래서 별도 도움 요청 사건이 열려 방장에게 K01이 바로 가고, 넘어짐 사건은 확인에 답하지 않았으므로 60초 뒤 넘어짐 1차가 또 간다. 보호자는 한 일에 위급 모달 두 개를 받는다. as-built 기준 위듀 확인 화면에는 「도와주세요」 버튼이 없어(「밀어서 취소하기」만) PM이 말한 「도움 요청」이 실제로는 이 워치 버튼일 수 있다. 이 해석은 추정이다.
  - 답 전 동작(제안): 이 LLD에서는 바꾸지 않는다(두 알림이 간다. 알림이 덜 가는 쪽이 아니다). 붙이기로 하면 `openHelpRequest`의 열린 사건 조회를 심박과 넘어짐 둘로 넓히는 후속 이슈로 한다.
- [ ] **Q5. 위듀 확인 화면 문구(답할 사람: 앱 담당, PM).** as-built 기준 위듀 앱은 위급 확인 푸시를 받으면 「평소와 다른 심박이 감지됐어요.」 화면을 띄운다. 넘어짐 사건에도 같은 화면이 뜰 것으로 보인다(추정, 넘어짐으로 확인한 기록 없음). 서버 푸시 문구는 넘어짐용(「괜찮으세요?」)이다. 서버 변경은 없고 앱 쪽 확인이 필요하다.
  - 답 전 동작(제안): 서버는 그대로. 팀원 시험 때 화면을 확인해 as-built에 남긴다.
- [ ] **Q6. ADR-0039 결정 9 개정(답할 사람: 사용자).** 「낙상은 지금 서버 동작을 바꾸지 않는다」를 PM 결정으로 바꾼다. 결정 자체는 PM 답으로 정해졌고 문서 반영만 남았다.
  - 답 전 동작(제안): 구현 PR에서 결정 9 끝에 「2026-12-12 PM 결정: 위급 넘어짐 사건의 무응답, 도움 요청은 심박과 같은 1차, 2차로 알린다(LLD-0223)」를 덧붙인다.

## 10. 참고

- 코드(develop `56e9de29`): `IncidentEscalation`, `IncidentRepository`, `IncidentTimeoutScheduler`, `IncidentService`(`openForAlert`, `applyRespond`, `selfCheckMessage`), `NotificationType`, `NotificationCopy`, `NotificationContracts`, `DegradedAlertMarker`, `FcmOutboxTransactions.markDecisionDelivered`, `FcmHttpTransport`, `FcmDeliveryReceiptService`, V1, V2 마이그레이션.
- PM 답(2026-12-12): 1절 원문, 문구는 따로 알려 준다, 12-16 미팅과 현장 체험에서는 보호자 알림 전이면 넘어짐 판정을 켜지 않는다.
- 앱 저장소: 이 기기에 없다(`/Users/dongkyun/Documents/` 아래 확인). 앱 동작은 as-built 기록만 봤다.
