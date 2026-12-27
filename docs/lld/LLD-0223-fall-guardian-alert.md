# LLD-0223: 넘어짐 사건에서 어르신이 제한 시간 안에 괜찮다고 답하지 않으면 보호자에게 알린다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review (2026-12-13, 구현과 검증 완료. 보호자 앱 대응 배포 뒤 병합) |
| Issue | #1271 |
| 관련 ADR | [ADR-0039](../adr/ADR-0039-two-stage-guardian-alert-and-safe-zone-notice.md) 결정 9 개정 필요(8절), [ADR-0035](../adr/ADR-0035-alert-decision-and-incident.md), [ADR-0038](../adr/ADR-0038-self-check-first-safety-flow.md) |
| 선행 LLD | [LLD-0054](LLD-0054-incident.md)(사건), [LLD-0077](LLD-0077-initial-alert-leader-only.md)(1차는 방장만), [LLD-0081](LLD-0081-second-alert-and-stop-records.md)(3분 뒤 2차와 보호자 대응), [LLD-0083](LLD-0083-watch-self-help-request.md)(새 위급 알림 종류를 더한 선례), [LLD-0085](LLD-0085-self-check-prompt-displayed.md)(확인 화면 수신), [LLD-0131](LLD-0131-alert-record-export.md)(알림 기록 CSV), [LLD-0198](LLD-0198-fcm-notification-contract.md)(FCM 계약) |
| 관련 LLD | [LLD-0221](LLD-0221-fall-impact-server-detection.md)(#1264, 넘어짐 판정을 부르는 조건. 사건을 여는 데까지) |
| 작성자 | Claude / WIDYU-server-feature-1271 |
| 작성일 | 2026-12-13 (기준 develop `56e9de29`). 같은 날 앱 담당 답(Q2, Q3)과 앱 코드 확인, PM 답(문구, 알림 조건, 켜는 순서) 반영 |

## 1. 목적 / 배경

넘어짐 사건(코드 이름 `FALL_SUSPECTED`)이 열려도 어르신이 「괜찮으세요?」에 답하지 않았을 때 보호자에게 아무 알림이 가지 않는다. 사건 상태만 `ESCALATED`로 바뀐다. 어르신 확인 푸시 본문은 「답이 없으면 가족에게 알립니다」인데 실제로는 알리지 않는다.

PM 답(2026-12-12): 넘어짐(충격)마다 보내지 않는다. 판정 서버가 그 충격을 위급(`ALERT`)으로 판단해 넘어짐 사건이 열린 경우에만, 어르신이 응답하지 않으면 심박과 같이 방장에게 먼저, 3분 뒤 보호자 전원에게 보낸다. 위급이 아닌 충격은 기록만 한다.

PM 답(2026-12-13, 「도움 요청」 정정): 「저희가 『도움 요청』이라고 쓴 것이 정확하지 않았습니다. 정한 흐름은 『확인 화면에서 괜찮다고 취소하지 않으면 보호자에게 알림』입니다. 확인 화면은 지금 그대로 두고, 워치 도움 요청 버튼은 지금처럼 별개 사건으로 둡니다.」 그래서 **보호자 알림을 내는 조건은 「어르신이 제한 시간 안에 괜찮다고(`OK`) 답하지 않음」 하나다.** 넘어짐 사건에 `HELP`가 들어오는 경우는 5.1절에 사실대로 적는다.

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
- `IncidentRepository.markPromptDisplayed`: UPDATE 조건에 `kind = HR_ANOMALY`가 있다. 넘어짐 사건에 확인 화면 수신이 오면 API는 200으로 답하지만 갱신이 0건이라 `prompt_displayed_at_ms`도 남지 않고 마감도 그대로다(`extended=false`, 지금 `respond_by_ms`를 돌려준다). 넘어짐 마감은 `opened_at_ms + 60초` 고정이다(LLD-0085). 이 LLD에서 심박 규칙으로 맞춘다(사용자 결정 2026-12-13, 5.6절).
- `IncidentRepository.cancelSecondAlertIfPending`: 도움 요청이 아닌 사건은 시간 창 안에서만 2차를 취소한다. 넘어짐은 도움 요청처럼 창 없이 취소하게 바꾼다(5.3절).
- `IncidentRepository.cancelHelpRequest`, `IncidentService.openHelpRequest`, `findPending`: 도움 요청 전용. 그대로.
- `IncidentService.applyRespond`: OK 안내(S08)와 상황 종료는 심박만이다. 넘어짐 OK는 보호자에게 아무것도 보내지 않는다(PM 답: 괜찮다고 답하지 않았을 때만 보낸다).
- `IncidentService.resolve`: 상황 종료 기록은 심박과 도움 요청만이다. 넘어짐은 `RESOLVED` 상태가 2차 게이트(`state IN (OPEN, CHECKING, ESCALATED)`)를 막으므로 더할 필요가 없다.
- `IncidentStatusResponse.isEnded`: 도움 요청이 아니면 마지막 감지 + 시간 창(기본 5분)에 끝난다. 넘어짐은 도움 요청처럼 창으로 끝나지 않게 바꾼다(5.3절). 위듀케어 `3b6dff3`은 이 상태 조회를 부르지 않는다(3.3절).
- `IncidentAlertExportService.ALERT_KINDS`: 이미 `HR_ANOMALY`, `FALL_SUSPECTED`다.
- `FollowupCardService.issueIfEnabled`: 이미 넘어짐(`FALL_V1`)을 받는다.
- `DevIncidentService`: 심박 시험 전용. 넘어짐 시험 API는 범위 밖이다.

어르신 확인 푸시 문구 「괜찮으세요? / 지금 상태를 알려주세요. 답이 없으면 가족에게 알립니다.」는 `IncidentService.selfCheckMessage`(536~557행)의 넘어짐 분기에 상수로 있다. 이 LLD가 구현되면 문구가 실제 동작과 맞게 된다. 바꾸지 않는다.

확인 푸시의 종류와 data는 심박과 같다(#1198 수정, 서버 코드로 확인). `selfCheckMessage`는 사건 종류와 상관없이 `notificationType=SAFETY_SELF_CHECK`, `fcmCategory=INCIDENT_SELF_CHECK`, `eventId`와 `entityId`=사건 ref, `emergency=true`로 보낸다. 다른 것은 제목과 본문뿐이다. 그래서 위듀 앱은 넘어짐 확인 화면도 심박과 같은 경로로 연다(앱 담당 답, 3.4절).

지금 넘어짐 사건은 실제로 열리지 않는다. 판정 호출 스위치(`sensor.fall-ai.enabled`)가 꺼져 있고 워치 충격 표시도 비어 온다(LLD-0221 1절).

## 2. 범위

### In scope

- `widyu-domain`: `NotificationType`에 넘어짐 위급 알림 종류 하나(`FALL_EMERGENCY`, 앱 대응은 3.5절). `NotificationContracts`에 그 종류의 data 키.
- `widyu-api`:
  - `IncidentRepository`: 1.1절 표의 1차, 2차 조건에 `FALL_SUSPECTED`를 더한다. `escalateFallTimedOut`을 지운다.
  - `IncidentEscalation`: `enqueueInitialAlert`, `sendSecondAlertIfDue`, `notificationFor`에 넘어짐을 더한다. `escalateFallTimedOut`을 지운다.
  - `IncidentTimeoutScheduler`: `escalateFallTimedOut` 호출을 지운다.
  - 넘어짐 응답 마감을 심박 규칙으로: `IncidentService.openForAlert` 넘어짐 분기의 첫 마감, `IncidentRepository.markPromptDisplayed`의 종류 조건(5.6절).
  - `NotificationCopy`: 넘어짐 1차 `S04-FALL`, 2차 `S06-FALL` 문구와 종류별 허용 규칙(3.1절).
  - Flyway `V23__close_legacy_fall_incidents.sql`: 보호자 알림 없이 남은 옛 넘어짐 사건을 닫는다(4.2절).
- 테스트, `docs/contracts/fcm-contract.json`(계약 내보내기 테스트가 다시 쓴다), `backend/CLAUDE.md`의 `incident` 절, ADR-0039 결정 9 개정.

### Out of scope

- 넘어짐 판정을 부르는 조건, 충격 묶기, 사건 열기(#1264, LLD-0221). 이 LLD는 사건이 열린 뒤부터다.
- 보호자 앱(위듀케어) 코드 수정. 서버는 앱이 지금 처리하는 키를 그대로 싣고, 앱이 고칠 내용은 3.5절에 적어 넘긴다.
- 워치 도움 요청을 열린 넘어짐 사건에 붙이기. 지금처럼 별도 `SELF_HELP_REQUEST` 사건이 된다. 넘어짐 확인 중 워치 버튼을 누르면 보호자가 두 알림을 다 받는 것은 실증에서 받아들인다(PM 답 2026-12-13, 9절 Q4).
- 넘어짐 보호자 알림을 따로 켜고 끄는 스위치. 만들지 않는다. 이 PR의 병합 시점이 켜는 시점이다(8.3절).
- 넘어짐 OK 안내(심박 S08에 해당하는 「괜찮다고 하셨어요」). PM 답 범위 밖이라 보내지 않는다.
- DB 장애 저하 경로(LLD-0086)의 넘어짐 처리, 개발 서버 넘어짐 시험 API, 넘어짐 전용 아이콘, 넘어짐 사건 여러 건 묶기(같은 충격은 LLD-0221이 한 사건으로 묶는다).
- 앱 화면과 문구(위듀 확인 화면이 심박 문구를 띄우는 문제 포함, 9절 Q5).

### 충돌 지도 (#1264)

| 대상 | #1264 (LLD-0221) | 이 이슈 | 충돌 |
| --- | --- | --- | --- |
| `SensorBatchService`, `FallAssessmentService`, `FallAssessmentClient` | 고친다 | 고치지 않는다 | 없음 |
| `IncidentService.openForAlert` | 그대로 부른다 | 그대로 둔다 | 없음 |
| Flyway | `V21__fall_impact.sql` | `V23__close_legacy_fall_incidents.sql` | 번호만. V22는 #1276(참여 종료일)이 쓴다. **#1264(V21)와 #1276(V22)이 먼저 병합돼야 한다.** V23이 먼저 들어가면 뒤에 온 낮은 번호를 Flyway가 순서 밖으로 보고 기동 검증에서 멈춘다(`outOfOrder` 기본 false). 순서가 뒤집히면 병합 전에 번호를 바꾼다 |
| `backend/CLAUDE.md` `incident`, `sensor` 절 | 판정 호출 서술을 고칠 수 있다 | 116행 무응답 서술을 고친다 | 같은 파일의 다른 줄. 늦게 머지하는 쪽이 다시 맞춘다 |
| ADR | ADR-0033 결정 1 개정 | ADR-0039 결정 9 개정 | 없음 |

## 3. 인터페이스 / API

HTTP API는 바뀌지 않는다. 보호자 앱이 받는 FCM 알림 종류가 하나 늘어난다.

### 3.1 새 알림 종류

`NotificationType`에 다음 값을 더한다. 속성은 같은 위급 알림인 `SELF_HELP_REQUESTED`와 같다.

| 속성 | 값 | 이유 |
| --- | --- | --- |
| 이름 | `FALL_EMERGENCY` (앱 대응 3.5절에 이 이름으로 넘긴다) | `HEART_RATE_EMERGENCY`와 짝 |
| `fcmCategory` | `HEART_MESSAGE` | 위급 알림이 모두 쓰는 값. LLD-0083도 새 `FcmCategory`를 만들지 않았다 |
| `centerFilter` | `LOCATION` | 심박 위급, 도움 요청과 같은 탭 |
| `deliveryMode` | `PUSH_AND_CENTER` | |
| `priority` | `CRITICAL` | 기기 도착 신호(`deliveryId`, LLD-0181) 대상이 된다(지금 `FcmDeliveryReceiptService.tracksDeviceReceipt`, #1273 뒤 `NotificationType.tracksDeviceReceipt()`). 서버 채널은 `widyu_safety_channel`(`FcmHttpTransport.priorityChannel`) |
| `retentionClass` | `HEART_EMERGENCY_180D` | 위급 알림 180일 보관. 이름은 심박이지만 도움 요청도 쓴다 |
| `settingGroup` | `SAFETY` | 보호자가 끌 수 없다(`FcmEligibility`) |
| `foregroundPresentation` | `MODAL` | 이 값 때문에 `NotificationContracts.appMustHandle`이 참이 된다 |
| `deepLinkTemplate` | `/location?seniorId={seniorId}` | 심박 위급과 같다 |
| `copyCode` | `S04-FALL/S06-FALL` | 아래 문구 코드 |
| `icon` | `HEART_DANGER` | 위급 아이콘을 같이 쓴다. 넘어짐 아이콘은 앱에 없다 |

**문구(PM 답 2026-12-13, 한 글자도 바꾸지 않는다).** `{시니어 이름}`은 `notificationFor`가 넘기는 시니어 이름이다.

- `S04-FALL`(1차, 방장) 제목 「{시니어 이름} 님이 넘어지셨을 수 있어요.」, 본문 「큰 충격이 있었는데 어르신이 답하지 않으셨어요. 지금 상태와 위치를 확인해주세요.」
- `S06-FALL`(2차, 전원) 제목 「아직 보호자 대응이 확인되지 않았어요.」, 본문 「{시니어 이름} 님이 넘어지셨을 수 있어요. 상태와 위치를 바로 확인해주세요.」

**문구 코드를 정한 근거.** PM은 코드를 주지 않았다. 카탈로그(`NotificationCopy.CATALOG`)의 코드는 알림 묶음 글자와 두 자리 번호이고(`S`는 안전, `Z` 안심구역, `K` 도움 요청 등), 같은 자리의 변형은 `F01-NOREWARD`, `X01-OS`, `H01-S-OS`처럼 뒤에 `-변형`을 붙인다. 심박 위급은 1차가 `S04`, 2차가 `S06`이다. 넘어짐 알림은 같은 자리(1차 방장, 2차 전원)의 넘어짐 변형이라 `S04-FALL`, `S06-FALL`로 정했다. 새 번호를 쓰지 않은 이유: `S02`~`S14`는 docs의 정책 대조표와 LLD에서 이미 문구나 화면 번호로 쓰였고(`S05` 옛 안심구역, `S09` 안심구역 OK 안내, `S11`/`S12` 보호자 화면, `S14` 안전 예외 격상 등), `S15` 이후는 개인 기록(`apiDocs/notification`)에서 다른 대조 항목 번호로 쓰였다. 변형 코드는 저장소 안 어디에서도 쓰인 적이 없다. 허용 규칙은 심박처럼 명시 목록이다(`FALL_EMERGENCY`는 이 두 코드만, `HEART_RATE_EMERGENCY`는 지금 목록 그대로라 `-FALL`을 받지 않는다).

**`HEART_RATE_EMERGENCY`를 다시 쓰지 않는 이유(코드 근거).**

1. 문구: `NotificationCopy.allowed`가 `HEART_RATE_EMERGENCY`에 S01, S03, S04, S06만 허용한다. 모두 「심박」 문구다.
2. 중복 차단: `DegradedAlertMarker.alreadyAlerted`는 DB 장애 저하 경로가 이미 알린 시니어의 `HEART_RATE_EMERGENCY` 긴급 행을 발송 취소한다. 넘어짐을 같은 종류로 보내면 그 시니어에게 저하 표식이 남아 있는 동안 넘어짐 알림이 「이미 알린 심박 위급」으로 지워진다.
3. 앱 화면: 보호자 앱 위급 화면의 제목과 본문은 「{이름} 님의 심박 상태를 확인해주세요」, 「평소와 다른 심박이 감지됐어요…」로 앱에 박혀 있다(3.3절). 같은 종류로 보내면 넘어짐에도 이 심박 문구가 뜬다.

**대안으로 검토한 것.** `HEART_RATE_EMERGENCY`로 보내면 지금 앱이 고치지 않고도 위급 화면을 띄우고 「확인」에서 보호자 대응을 기록한다(3.3절). 앱 수정 없이 2차 취소까지 도는 길은 이것뿐이다. 그래도 위 1, 2번(문구 규칙, 저하 경로가 넘어짐 알림을 지움)과 3번(심박 문구 노출)이 남고, 알림센터와 알림 기록에서 심박과 넘어짐을 종류로 가를 수 없게 된다. 그래서 새 종류로 보내고 앱 대응(3.5절)을 받는다. 넘어짐 판정은 앱 대응 배포 전에는 켜지 않으므로(8.3절) 앱을 기다리는 동안 생기는 위험은 없다.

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

### 3.3 보호자 앱이 위급 알림을 처리하는 방식 (위듀케어 `GB-able/WIDYU-care` 커밋 `3b6dff3`)

앱 담당 답(원문 요지): 「보호자 앱은 모르는 알림 종류를 무조건 무시하지 않는다. 일반 푸시를 탭하면 `notificationType` 대신 `deepLink`를 본다. 앱에 등록된 경로면 그 화면, 없거나 인식하지 못하면 알림 화면을 연다. 알림 목록 항목을 탭했는데 경로를 인식하지 못하면 보고 있던 알림 화면에 머문다. 저장소 코드에서 확인한 동작이고 배포된 앱에 같은 코드가 들어갔는지는 확인하지 못했다.」

아래는 같은 커밋의 코드를 읽어 확인한 것이다(읽기만 했다). **배포된 앱이 이 커밋과 같은지는 미확인이다.**

**위급 화면을 여는 조건은 알림 종류 이름 하나다.**

- `lib/models/enums/notification_type.dart`의 앱 enum에는 `HEART_RATE_EMERGENCY`, `MEDICATION_PROOF_MISSING`, `GOAL_ACHIEVED`, `GOALS_ACHIEVED_GROUPED`, `ALBUM_UPLOAD_COMPLETE`만 있다. `SELF_HELP_REQUESTED`도 없다.
- `EmergencyPushManager.isEmergency`(`lib/utils/notification/emergency_push_manager.dart` 31행)는 `data.notificationType == "HEART_RATE_EMERGENCY"`일 때만 참이다. `deepLink`나 `emergency`, `deliveryStage` 같은 다른 data는 보지 않는다.
- 안드로이드 백그라운드 전체 화면 알람(`android/.../EmergencyPushReceiver.kt`)도 `notificationType`이 `HEART_RATE_EMERGENCY`일 때만, 보낸 지 90초 안에만 켠다.

**심박 위급(`HEART_RATE_EMERGENCY`)일 때.**

| 상황 | 앱 동작 |
| --- | --- |
| 앱이 앞에 있음 | `onMessage` → `EmergencyPushManager.handleForeground` → 위급 화면(`/emergency`, `EmergencyView`)을 띄운다. 안드로이드는 보낸 지 90초가 지났으면 띄우지 않고 일반 처리로 간다. 같은 `entityId`는 한 화면으로 합치고 다른 사건은 줄 세운다 |
| 안드로이드 백그라운드 | `EmergencyPushReceiver`가 전체 화면 알람을 켜고, 앱이 열리면 대기 중인 위급을 위급 화면으로 띄운다 |
| 푸시 탭 | `PushManager._handleTap` → `EmergencyPushManager.handleTap`. 안드로이드는 90초 안이면 위급 화면, 지났으면 그 어르신 위치 화면과 「이미 완료된 알림이에요.」 창. iOS는 보낸 시각을 보지 않아 위급 화면 없이 위치 화면(`/location?seniorId=`)으로 간다 |
| 위급 화면 「확인」 | `EmergencyPushManager.confirm` → 위치 화면으로 이동하고, `data.entityId`가 있으면 `HeartService.acknowledgeIncident` → `POST /api/v1/incidents/{entityId}/guardian-response` 본문 `{"type":"ACKNOWLEDGED"}` |

보호자 대응 기록을 보내는 곳은 위급 화면의 「확인」 하나뿐이다(`acknowledgeIncident`를 부르는 곳이 `confirm`뿐임을 `lib` 전체 검색으로 확인). 사건 상태 조회(`GET /api/v1/incidents/{incidentRef}/status`)는 앱 어디에서도 부르지 않는다. 위급 화면 제목과 본문은 `lib/views/emergency/_widgets/emergency_content.dart`에 「{seniorName} 님의 심박 상태를 확인해주세요」, 「평소와 다른 심박이 감지됐어요. 현재 상태와 위치를 확인해주세요.」로 박혀 있고, 이름은 `data.seniorName`(없으면 「어르신」)이다.

**그 밖의 종류(지금의 `SELF_HELP_REQUESTED`, 새 `FALL_EMERGENCY`)일 때.**

| 상황 | 앱 동작 |
| --- | --- |
| 앱이 앞에 있음, 안드로이드 | `_showLocalNotification`이 서버가 지정한 채널로 일반 알림을 띄운다. `CRITICAL`이면 서버 채널이 `widyu_safety_channel`(앱 채널 「안전 알림」, 중요도 높음)이다 |
| 앱이 앞에 있음, iOS | `setForegroundNotificationPresentationOptions(alert: true)`로 시스템 배너 |
| 백그라운드 | OS 알림(서버가 실은 `notification` 제목, 본문). 전체 화면 알람은 없다 |
| 푸시 탭 | `PushManager.tapLocation(deepLink)`. `/location?seniorId={id}`는 라우터에 있는 경로이고 탭 경로라 `router.go`로 그 어르신의 위치 화면이 열린다 |
| 알림 목록 항목 탭 | `notification_list.dart`의 `_open`도 같은 `tapLocation`을 쓴다. 같은 위치 화면 |
| 보호자 대응 기록 | 나가지 않는다 |

### 3.4 앱을 고치지 않고 `FALL_EMERGENCY`를 보내면 보호자가 겪는 일

1. 방장 폰에 안전 채널 알림이 뜬다. 제목과 본문은 서버 넘어짐 문구(`S04-FALL`, 3.1절)다. 위급 전체 화면과 안드로이드 알람은 없다.
2. 탭하면(푸시든 알림 목록이든) 그 어르신의 위치 화면이 열린다. 사건 화면은 따로 없다(심박도 「확인」 뒤 위치 화면으로 간다).
3. 대응 기록이 나가지 않으므로 방장이 알림을 봐도 2차가 취소되지 않는다. 1차 3분 뒤 활성 보호자 전원에게 2차가 간다.

`deepLink`나 data를 바꿔서 앱 수정 없이 위급 화면과 대응 기록을 얻을 방법은 없다. 앱이 위급 여부를 `notificationType` 이름으로만 고르고, 대응 기록은 위급 화면에서만 보내기 때문이다. 그래서 **앱 수정이 필요하다.** 서버 `deepLink`는 `/location?seniorId={seniorId}`로 확정한다(앱 수정 전에도 탭하면 맞는 어르신 위치 화면에 닿는다).

참고 사실: 워치 도움 요청 알림(`SELF_HELP_REQUESTED`, K01)도 지금 앱에서 같은 이유로 위급 화면과 대응 기록이 없다. 이 LLD 범위 밖이지만 3.5절 앱 대응에서 같이 고치면 된다.

### 3.5 앱 대응 (위듀케어)

받는 쪽이 그대로 구현할 수 있게 적는다. 모두 `3b6dff3` 기준 경로다.

1. `lib/models/enums/notification_type.dart`: `fallEmergency('FALL_EMERGENCY')`를 더한다.
2. `lib/utils/notification/emergency_push_manager.dart`의 `isEmergency`: `heartRateEmergency` 또는 `fallEmergency`면 참. 그러면 앞 화면 표시, 탭, 같은 사건 합치기, 줄 세우기, 90초 만료, 「확인」 처리가 심박과 같이 돈다.
3. `android/app/src/main/kotlin/com/widucorp/care/EmergencyPushReceiver.kt`: `PUSH_TYPE` 한 값 비교를 `HEART_RATE_EMERGENCY`, `FALL_EMERGENCY` 둘로 넓힌다(백그라운드 전체 화면 알람).
4. `lib/views/emergency/_widgets/emergency_content.dart`: 제목과 본문을 `data.notificationType`으로 고른다. 넘어짐 위급 화면 문구는 앱 쪽에서 정한다. 서버 푸시 제목과 본문(3.1절)을 그대로 써도 된다. 서버는 위급 화면 문구를 data로 싣지 않는다.
5. 「확인」의 대응 기록은 고치지 않는다. 지금처럼 `POST /api/v1/incidents/{entityId}/guardian-response` `{"type":"ACKNOWLEDGED"}`. 서버는 사건 종류를 보지 않고 넘어짐 사건에도 2차를 취소한다(`IncidentService.recordGuardianResponse`, 5.3절).
6. 앱이 읽는 data는 지금 심박과 같다: `notificationType`, `entityId`, `seniorId`, `seniorName`, `deepLink`, `notificationId`(읽음 처리). 3.2절의 나머지 키(`safetyEventId`, `deliveryStage`, `decisionId`, `deliveryId`)는 실려 있지만 지금 앱은 읽지 않는다.
7. (선택) `SELF_HELP_REQUESTED`도 2~5번에 넣으면 도움 요청도 위급 화면과 대응 기록을 갖는다. 문구는 K01.

iOS는 심박과 같은 한계가 남는다. 백그라운드 푸시를 탭하면 위급 화면 없이 위치 화면으로 가서 대응 기록이 나가지 않는다(`_isFresh`가 iOS에서 판단하지 않음). 넘어짐만의 문제가 아니라 이 LLD에서 다루지 않는다.

넘어짐 판정은 이 앱 대응이 배포된 것을 확인한 뒤 켠다(8.3절).

## 4. 데이터 모델

### 4.1 새 표, 새 칸 없음

- `incident`: 칸을 더하지 않는다. 넘어짐 사건도 `initial_alert_sent_at_ms`, `second_alert_due_at_ms`, `second_alert_sent_at_ms`, `second_alert_cancelled_at_ms`를 심박과 같이 쓴다. `last_detected_at_ms`는 사건을 열 때 `opened_at_ms`로 채워져 있다(`Incident` 생성자).
- `incident_guardian_response`: 그대로. 종류를 보지 않는다.
- 새 enum 값 `FALL_EMERGENCY`가 들어가는 칸은 `fcm_outbox.notification_type`, `fcm_notification.type`이다. 둘 다 V1부터 `VARCHAR(48)`이고 CHECK 제약이 없다(V1 기준 스키마 375~440행에서 확인). 이름 길이 14자. **스키마 변경이 필요 없다.** `fcm_category`는 기존 값 `HEART_MESSAGE`를 쓰고 V2에서 이미 `VARCHAR(32)`다.
- `IncidentKind`, `IncidentState`, `GuardianResponseType`에는 값을 더하지 않는다.

### 4.2 Flyway `V23__close_legacy_fall_incidents.sql` (데이터만)

**필요한 이유.** 1차 후보 조회(`findDueIds`)의 심박 조건에는 `state = ESCALATED AND initial_alert_sent_at_ms IS NULL`이 있고 시각 제한이 없다. 넘어짐을 이 조건에 더하면, 지금까지 넘어짐 전용 경로가 `ESCALATED`로만 올려 두고 보호자 알림 없이 남긴 옛 넘어짐 사건이 배포 직후 첫 폴링에서 한꺼번에 방장에게 간다. 며칠 전 사건의 위급 알림이 지금 가는 것이다.

개발 서버 DB에 그런 행이 있는지는 **미확인**이다(넘어짐 판정은 기본 꺼짐이지만 켰던 적이 있는지 모른다). 없으면 0건 갱신으로 끝난다.

```sql
-- 넘어짐 사건도 보호자 알림을 받게 되면서(LLD-0223), 그 전에 보호자 알림 없이 남은 넘어짐 사건이
-- 배포 직후 한꺼번에 알리지 않도록 상황을 닫는다. 닫는 시각은 지금 상태 조회가 계산해 보여 주는
-- 종료 시각(마지막 감지 + 기본 시간 창 5분)과 같다.
UPDATE `incident`
   SET `situation_ended_at_ms` = COALESCE(`last_detected_at_ms`, `opened_at_ms`) + 300000,
       `state` = 'ESCALATED'
 WHERE `kind` = 'FALL_SUSPECTED'
   AND `initial_alert_sent_at_ms` IS NULL
   AND `situation_ended_at_ms` IS NULL
   AND `state` IN ('OPEN', 'CHECKING', 'ESCALATED');
```

- `situation_ended_at_ms`를 고른 이유: 1차 게이트(`claimInitialAlertIfDue`)와 2차 게이트가 이미 `situation_ended_at_ms IS NULL`을 요구한다. `initial_alert_sent_at_ms`를 채우면 「보호자 알림을 접수했다」는 거짓 기록이 되고 알림 기록 CSV의 `guardian_alert_queued_at_ms`에 나온다.
- `OK_CLOSED`, `RESOLVED`는 건드리지 않는다. 상태 조회의 종료 시각이 응답 시각, 판정 시각에서 바뀌지 않게 한다.
- 닫은 행이 매 폴링 후보로 계속 나오지 않도록 `findDueIds`의 넘어짐 조건에 `situation_ended_at_ms IS NULL`을 둔다(5.4절).
- `OPEN`, `CHECKING`이던 행은 상태도 `ESCALATED`로 옮긴다(Codex 검수 BLOCKER, 2026-12-13). 닫은 행은 폴링에서 빠지는데, 이번 변경으로 넘어짐 전용 상태 전환(`escalateFallTimedOut`)이 없어져 마감이 지나도 `CHECKING`으로 영영 남았다. 또 확인 화면 수신(`markPromptDisplayed`)은 상황 종료를 보지 않고 `CHECKING`만 보므로, 마감 전에 닫힌 행이면 닫힌 사건의 응답 기한을 다시 정했다. `ESCALATED`는 옛 넘어짐 전용 경로가 마감 뒤 만들던 끝 상태와 같고, 그 경로도 상태만 바꿨으므로 함께 채울 칸이 없다. 이렇게 옮기면 무응답 전환(`OPEN`, `CHECKING`만)과 확인 화면 수신(`CHECKING`만)이 그 행을 잡지 않고, 1차 후보 조회는 상황 종료로 뺀다. 코드 조건은 더하지 않았다. 배포 직전 열려 마감 전이던 행도 `ESCALATED`가 되지만, 넘어짐 판정이 꺼져 있어 그런 행은 없을 것으로 본다(미확인).

## 5. 처리 흐름

### 5.1 시간 순서 (기본 설정: `prompt-wait-sec` 90, `self-check-sec` 60, `timeout-poll-ms` 5000, `situation-window-min` 5)

| 시각 | 일 | 바뀌는 것 |
| --- | --- | --- |
| t0 | 판정 `ALERT` → `IncidentService.openForAlert(record, FALL_SUSPECTED)` | 사건 `CHECKING`, `respond_by_ms = t0 + 90초`(바뀜, 전에는 60초), 어르신 확인 푸시(지금과 같음) |
| t1 (t0+90초 전) | 어르신 앱이 확인 화면을 띄우고 `prompt-displayed` | `respond_by_ms = t1 + 60초`, `prompt_displayed_at_ms = t1`(바뀜, 전에는 넘어짐에서 무시) |
| 마감 전 | 어르신 OK | `OK_CLOSED`. 보호자 알림 없음. 후속 카드는 켜져 있으면 발급(지금과 같음) |
| 마감 전 | `HELP` 응답이 들어옴(아래) | `ESCALATED`(지금과 같음). 보호자 알림은 무응답과 같이 마감 뒤 첫 폴링 |
| 마감 뒤 첫 폴링 | 마감 안에 `OK`가 없음(무응답, `HELP`, 마감 뒤 `OK`) | `escalateTimedOutIfDue`가 `ESCALATED`로, 같은 트랜잭션의 1차 게이트가 방장에게 1차 |
| 1차 + 180초 뒤 첫 폴링 | 보호자 대응 없음, 사후 판정 없음 | 활성 보호자 전원에게 2차 |
| 1차 ~ 2차 전 | 보호자 대응(`guardian-response`) | 2차 취소(`second_alert_cancelled_at_ms`) |
| 1차 ~ 2차 전 | 보호자 사후 판정(`outcome`) | `RESOLVED`. 2차 게이트가 닫는다 |

**넘어짐 사건에 `HELP`가 들어오는 입구(코드로 확인).** 서버 입구는 있다. 본인 응답 `POST /api/v1/incidents/{incidentId}/response`는 `response`에 `OK`, `HELP`를 받고(`IncidentRespondRequest`, `IncidentResponseValue`), 조건부 UPDATE(`IncidentRepository.respond`)는 도움 요청 사건만 빼므로 넘어짐 사건의 `HELP`를 저장하고 `ESCALATED`로 둔다. 위듀 폰 앱(`163578c`)의 확인 화면은 `OK`만 보낸다(5.6절). 워치 앱이 이 API로 `HELP`를 보내는지는 읽지 않아 미확인이다. 워치 도움 요청 버튼(`POST /api/v1/incidents/help-requests`)은 열린 심박 사건에만 붙고 넘어짐 사건에는 붙지 않는다(별개 사건, PM 답). `HELP`가 들어와도 PM이 정한 조건(마감 안에 `OK` 없음)으로 본다. 심박은 `HELP`면 마감 전이라도 다음 폴링에 1차를 보내지만, 넘어짐에는 그 조건이 PM 답에 없어 만들지 않는다. 그래서 넘어짐 `HELP`의 보호자 알림 시각은 무응답과 같다.

1차는 확인 화면이 t1에 떴으면 t1+60초~65초, 끝내 안 떴으면 t0+90초~95초다(60초 고정이던 설계보다 30초 늦다). 화면이 가장 늦게(t0+90초 직전) 뜨면 1차는 t0+150초 직전이다. 2차는 1차 + 180초라 t0+270초~335초 사이다.

### 5.2 1차 (방장)

`IncidentTimeoutScheduler.escalateTimedOut` → 사건마다 `IncidentEscalation.escalateIfDue`(`REQUIRES_NEW`). 지금 심박 경로 그대로다.

1. `escalateTimedOutIfDue`: 종류 조건을 `kind IN (HR_ANOMALY, FALL_SUSPECTED)`로 넓힌다. `OPEN`, `CHECKING`이고 마감이 지났으면 `ESCALATED`.
2. `claimInitialAlertIfDue`: 종류 조건에 `FALL_SUSPECTED`를 더한다. `ESCALATED`면 마감 전이라도 잡는 조건(심박 `HELP` 경로)은 심박만 그대로 둔다. 넘어짐은 `respond_by_ms < now`일 때만 잡힌다. 한 건을 바꾼 트랜잭션만 다음으로 간다. 이 UPDATE가 `initial_alert_sent_at_ms = now`, `second_alert_due_at_ms = now + 180000`을 쓴다.
3. `enqueueInitialAlert`: 허용 종류에 `FALL_SUSPECTED`를 더한다. 방장 고르기(활성 방장 중 `FamilyMembership.id`가 가장 작은 한 명)와 수신자 없음 처리는 그대로다.
4. `notificationFor`: 종류가 `FALL_SUSPECTED`면 `FALL_EMERGENCY`와 넘어짐 1차 문구 코드. data는 3.2절. `FcmSendDto.decisionId`에 사건의 `decision_id`를 싣는다(지금 코드 그대로).
5. `FcmOutboxService.enqueue`가 같은 트랜잭션에서 outbox 행과 알림센터 행을 만든다. 커밋 뒤 전송.

`IncidentEscalation.escalateFallTimedOut`, `IncidentRepository.escalateFallTimedOut`, 스케줄러의 호출 한 줄을 지운다. 1번이 같은 일을 한다.

`sensor.incident.self-check-first=false`(확인 없이 바로 알림)는 심박 `attachOrOpen`에서만 읽는다. 넘어짐은 이 설정과 상관없이 늘 어르신 확인 먼저다. 지금 코드와 같다.

### 5.3 2차 (보호자 전원)와 보호자 대응

`IncidentTimeoutScheduler.pollSecondAlerts` → `IncidentEscalation.sendSecondAlertIfDue`(`REQUIRES_NEW`, 사건 행 잠금).

1. `findSecondAlertDueIds`, `claimSecondAlertIfDue`: `kind IN (HR_ANOMALY, SELF_HELP_REQUEST, FALL_SUSPECTED)`.
2. `sendSecondAlertIfDue`: `supportedKind`에 넘어짐을 더한다. 시간 창 만료 검사(`expiredHeart`)는 심박만 그대로 둔다. 넘어짐은 도움 요청처럼 창이 없다. 그 밖의 게이트(상태, 상황 종료, 보호자 대응 있음)는 그대로다.
3. `notificationFor(…, "SECOND_ALERT")`: `FALL_EMERGENCY`와 넘어짐 2차 문구 코드. `eventId`는 1차와 같은 사건 ref다.
4. 활성 보호자 전원에게 한 건씩 enqueue(지금 코드 그대로).

보호자 대응(`IncidentService.recordGuardianResponse`)은 종류를 보지 않는다. 넘어짐 사건에도 그대로 2차를 취소한다. 취소 조건은 도움 요청과 같이 넘어짐도 시간 창을 보지 않는다(`cancelSecondAlertIfPending`의 `kind IN (SELF_HELP_REQUEST, FALL_SUSPECTED) OR 창 안`).

**넘어짐에 시간 창을 걸지 않는 이유(코드 근거).** 시간 창은 심박처럼 감지가 이어지는 사건을 위한 것이다(마지막 감지 + 5분, `attachDetection`이 감지마다 늘린다). 넘어짐은 감지가 붙지 않아 `last_detected_at_ms`가 연 시각에 머문다. 응답 마감을 심박 규칙으로 맞추면(5.6절) 1차가 t0+150초 직전까지 늦어질 수 있고 2차는 그 180초 뒤라 t0+300초를 넘을 수 있다. 창을 그대로 걸면 확인 화면이 t0+60초 넘어 뜬 사건은 2차가 창 만료로 닫히고(`sendSecondAlertIfDue`), 5분 뒤 보호자 대응은 2차를 취소하지 못한다(`cancelSecondAlertIfPending`). 그래서 넘어짐은 도움 요청과 같이 창 없이 다룬다. 같은 이유로 상태 조회(`IncidentStatusResponse.isEnded`)도 넘어짐을 창으로 끝내지 않는다. 넘어짐 사건은 어르신 `OK`(마감 안), 사후 판정, V23 정리로만 끝난다.

### 5.4 1차 후보 조회

`findDueIds`에 넘어짐 조건을 따로 더한다. 넘어짐은 마감이 지났고 1차가 없고 상황이 닫히지 않은 열린 사건이다. `situation_ended_at_ms IS NULL`로 4.2절에서 닫은 행을 뺀다. 마감 전 `ESCALATED`(`HELP`)는 후보가 아니다(5.1절). 심박 조건은 바꾸지 않는다.

```text
(kind = HR_ANOMALY  AND …지금 그대로…)
OR (kind = FALL_SUSPECTED AND state IN (OPEN, CHECKING, ESCALATED)
    AND respond_by_ms < now AND initial_alert_sent_at_ms IS NULL AND situation_ended_at_ms IS NULL)
OR (kind = SELF_HELP_REQUEST AND …지금 그대로…)
```

### 5.5 판정 기록과 알림 기록

- 판정 기록 `alert_delivered`, `alert_at_ms`: outbox 행에 `decision_id`가 실리므로 `FcmOutboxTransactions.markDecisionDelivered`가 넘어짐 판정 행에도 첫 전송 성공을 적는다. 코드 변경 없음. 지금까지 넘어짐 판정 행은 보호자 알림이 없어 늘 `alert_delivered=false`였다.
- 기기 도착(`device_received_at`, `alert_device_received_at_ms`): `CRITICAL`이라 `deliveryId`가 실린다. 앱이 도착 신호를 보내면 채워진다(위듀케어가 부르는지는 as-built 기준 미확인).
- 알림 기록 CSV(LLD-0131): 넘어짐 행의 `guardian_alert_queued_at_ms`, `guardian_push_delivered`, `guardian_push_delivered_at_ms`가 채워진다. 코드 변경 없음.

### 5.6 응답 마감 규칙 (사용자 결정 2026-12-13: 심박 규칙으로 맞춘다)

**심박의 지금 규칙(서버 코드로 확인).**

| 경우 | `respond_by_ms` |
| --- | --- |
| 사건을 열 때 | `opened_at_ms + prompt-wait-sec`(기본 90초, `IncidentService.attachOrOpen`) |
| 확인 화면 수신이 마감 전에 처음 옴 | `수신 시각 + self-check-sec`(기본 60초). 조건: 심박, `CHECKING`, 미응답, 첫 수신, `respond_by_ms > 수신 시각`(`IncidentRepository.markPromptDisplayed`). 늘어날 수도 줄어들 수도 있다. 사건이 열리고 10초에 뜨면 70초, 80초에 뜨면 140초가 된다 |
| 수신이 안 옴 | 90초에 무응답 |
| 두 번째 수신, 마감 뒤 수신, 응답 뒤 수신 | 바꾸지 않는다 |
| 상한 | 수신은 90초 전에만 받으므로 마감은 늦어도 `opened_at_ms + 150초` 직전이다 |

**넘어짐의 전 규칙(이 변경 전).** 열 때 `opened_at_ms + self-check-sec`(60초, `IncidentService.openForAlert`의 넘어짐 분기)이고 수신 신호로 바뀌지 않는다(1.1절).

**어르신 앱 동작(위듀 `GB-able/WIDYU-widyu` 커밋 `163578c`, 앱 담당 답과 코드로 확인).** 확인 화면 ViewModel(`lib/feature/safety_check/safety_check_view_model.dart`)은 사건 종류를 가리지 않고 화면을 열면서 기본 60초 타이머를 걸고 `POST /api/v1/incidents/{incidentId}/prompt-displayed` `{"via":"PHONE"}`을 보낸다(`incident_remote_data_source_impl.dart`). 응답의 `respondByMs`가 오면 타이머를 그 시각으로 다시 건다. 화면을 연 뒤 보내려고 한다는 뜻이고, 푸시가 왔다고 화면 표시나 서버 접수가 확인되는 것은 아니다. 같은 파일 기준 폰 앱의 응답은 `OK`(「밀어서 취소」)뿐이고 `HELP`를 보내는 코드는 없다.

**60초 고정에서 보호자 알림이 생기면 생기는 일(서버 코드의 마감 계산으로 확인).** 넘어짐 마감은 푸시가 언제 닿았는지와 상관없이 열린 뒤 60초다. 푸시가 40초에 닿아 화면이 뜨면 어르신에게 남는 시간은 20초다. 화면이 열린 뒤 60초 넘어 뜨면, 서버는 이미 무응답으로 올리고 방장에게 1차를 보낸 뒤다. 그때 온 수신 신호에 서버는 지난 마감을 돌려주고, 앱은 남은 시간이 0이라 바로 「응답 없음」 화면으로 넘어간다. 어르신이 화면을 보기도 전에 보호자 알림이 나간다. 지금까지는 넘어짐에서 보호자 알림이 없어 이 차이가 드러나지 않았다.

**심박 규칙을 넘어짐에 맞추는 변경(구현함).** 조건 두 개다. 설정 키는 심박과 같은 `sensor.incident.prompt-wait-sec`, `sensor.incident.self-check-sec`를 쓰고 넘어짐 전용 키는 만들지 않았다. 심박 쪽 규칙과 값은 그대로다.

1. `IncidentService.openForAlert`의 넘어짐 분기: `respondByMs`를 `selfCheckSec` 대신 `promptWaitSec`로 연다(한 줄).
2. `IncidentRepository.markPromptDisplayed`: `kind = HR_ANOMALY`를 `kind IN (HR_ANOMALY, FALL_SUSPECTED)`로(한 조건).

1차 후보 조회, 무응답 전환, 응답 저장은 `respond_by_ms`만 보므로 더 고칠 곳이 없다. 테스트(`IncidentServiceTest`의 넘어짐 열기, `IncidentRepositoryTest`의 「다른 시니어나 낙상 사건에 확인 화면 수신을 기록하지 않는다」)와 LLD-0085 AC1(「낙상 사건은 60000 그대로」)을 고친다.

위험: 화면이 끝내 안 뜨면(폰 꺼짐 등) 넘어짐 1차가 60초에서 90초로 30초 늦어진다. 화면이 늦게 뜨면 최대 150초 직전까지 늦어진다. 넘어진 사람에게 1차가 늦는 것은 심박보다 무거울 수 있다. 반대로 지금 60초 고정은 화면을 보지 못한 어르신의 「괜찮아요」를 받지 못하고 보호자를 부른다(오경보 쪽). 수신 기록이 남아 알림 기록 CSV의 `prompt_displayed_at_ms`가 넘어짐에도 채워지는 효과도 있다.

결정(2026-12-13, 사용자): 심박 규칙으로 맞춘다. 근거는 PM 답이 「심박과 같이」이고, 어르신 앱이 이미 넘어짐에도 수신 신호를 보내며, 변경이 조건 두 개라는 것이다. 위험(1차가 화면이 안 뜨면 30초, 늦게 뜨면 최대 90초 늦어짐)은 받아들인다.

**어르신 앱(위듀)은 고치지 않아도 된다(`163578c` 코드로 확인).** 확인 화면은 `prompt-displayed` 응답의 `respondByMs`로 타이머를 다시 건다. 서버가 이제 넘어짐에도 옮긴 마감(수신 시각 + 60초)을 돌려주므로 앱 화면의 남은 시간과 서버 마감이 맞는다. 응답이 오기 전 앱의 기본 타이머는 60초인데 서버 첫 마감은 90초라, 수신 신호가 실패하면 앱 화면이 서버보다 먼저 닫힌다. 심박과 같은 동작이다.

## 6. 예외 / 에러 처리

새 오류 코드는 없다. HTTP 응답이 바뀌는 API가 없다.

| 상황 | 동작 |
| --- | --- |
| 시니어에게 가족이 없음, 활성 방장 없음 | 심박과 같다. WARN(`incidentRef`), 1차 게이트는 잡힌 채 커밋, 알림 없음. 2차는 예정대로 전원 확인 |
| 활성 방장이 둘 이상 | 심박과 같다. id가 작은 한 명, WARN |
| 넘어짐 문구 코드가 카탈로그에 없음 | `NotificationCopy.of`가 `IllegalArgumentException`. 사건별 `REQUIRES_NEW`가 롤백되어 다음 폴링에 다시 시도하고 매번 WARN. 인수조건 AC9가 두 단계 문구를 모두 확인해 머지 전에 막는다 |
| 한 사건 처리 실패 | 지금과 같다. 스케줄러가 WARN(`incidentId`, 예외 클래스명)을 남기고 다음 사건으로 간다 |
| 늦은 OK(마감 뒤) | 지금과 같다. 응답은 남고 상태는 `ESCALATED`. 1차는 이미 갔거나 다음 폴링에 가고, 2차는 보호자 대응이 없으면 간다 |
| 늦은 HELP(마감 뒤) | 응답만 남는다. 1차는 마감 때 이미 갔다 |

로그에는 지금처럼 식별자와 건수만 남긴다. 좌표, 센서 값, 판정 사유를 넣지 않는다.

## 7. 인수조건 (Acceptance Criteria)

- [x] AC1. 넘어짐 사건이 `CHECKING`으로 마감을 넘기면 스케줄러 한 번에 상태가 `ESCALATED`가 되고, `initial_alert_sent_at_ms`가 채워지고, `second_alert_due_at_ms = initial_alert_sent_at_ms + 180000`이며, 활성 방장 한 명에게 `FALL_EMERGENCY` outbox 행이 하나 생긴다(`emergency=true`, `decision_id` = 사건의 판정 ID, data `deliveryStage=INITIAL_ALERT`).
- [x] AC2. 넘어짐 사건에 마감 안 `HELP`를 저장하면 상태는 `ESCALATED`이고 마감 전 스케줄러 실행에서는 보호자 outbox 행이 0건이다. 마감이 지난 뒤 스케줄러 실행에서 AC1과 같은 1차가 방장에게 간다. 마감 뒤 늦은 `OK`도 같다.
- [x] AC3. 넘어짐 사건에 마감 안 OK를 저장하면 `OK_CLOSED`이고 보호자 outbox 행이 0건이다. 스케줄러를 돌려도 0건이다.
- [x] AC4. 1차 뒤 180초가 지나고 보호자 대응과 사후 판정이 없으면 활성 보호자 전원에게 `FALL_EMERGENCY` 행이 한 건씩 생긴다(`deliveryStage=SECOND_ALERT`, `eventId`는 1차와 같음). 비활성 보호자는 받지 않는다.
- [x] AC5. 2차 전에 보호자 한 명이 대응을 기록하면 `second_alert_cancelled_at_ms`가 채워지고 2차 행이 0건이다.
- [x] AC6. 2차 전에 사후 판정으로 `RESOLVED`가 되면 2차 행이 0건이다.
- [x] AC6a. 넘어짐 사건은 연 뒤 5분이 지나도 2차를 보내고(창 만료로 닫지 않음), 5분 뒤 보호자 대응도 미발송 2차를 취소한다. 상태 조회는 응답하지 않은 넘어짐 사건을 5분 뒤에도 `OPEN`으로 돌려준다. 심박은 지금처럼 창으로 닫힌다.
- [x] AC7. data에 3.2절의 여섯 키가 있고, 계약 검증기(`NotificationContracts`)가 접수 단계와 전송 단계에서 위반을 내지 않는다.
- [x] AC8. 넘어짐 1차의 FCM 전송이 성공하면 그 판정 기록의 `alert_delivered=true`, `alert_id`, `alert_at_ms`가 채워진다.
- [x] AC9. `NotificationCopy.of(FALL_EMERGENCY, "S04-FALL", {시니어 이름})`와 `"S06-FALL"`이 3.1절의 PM 문구 그대로 렌더링된다. 심박 코드(S04, S06)나 K01을 `FALL_EMERGENCY`로, `S04-FALL`을 `HEART_RATE_EMERGENCY`로 부르면 `IllegalArgumentException`이다.
- [x] AC10. `NotificationTypeTest`(종류 수, 아이콘 배정표), `NotificationContractsTest`(앱 필수 처리 목록에 `FALL_EMERGENCY`), `PushSettingGroupTest`, #1273이 먼저 머지됐으면 폰 도착을 재는 종류 단정(`FALL_EMERGENCY` 포함 넷)이 새 종류를 반영해 통과하고, `docs/contracts/fcm-contract.json`이 `NotificationContractExportTest` 출력과 같다.
- [x] AC11. 저하 경로 표식이 있는 시니어라도 `FALL_EMERGENCY` 행은 `DegradedAlertMarker.alreadyAlerted`가 false다.
- [x] AC12. `escalateFallTimedOut`이 코드에 없고, 넘어짐 사건의 무응답 전환은 `escalateIfDue` 한 경로로만 일어난다.
- [x] AC13. 넘어짐 사건을 열면 `respond_by_ms - opened_at_ms = 90000`이다. 마감 전 첫 확인 화면 수신이면 `respond_by_ms = 수신 시각 + 60000`이고 `prompt_displayed_at_ms`, `prompt_displayed_via`가 채워지며, 옛 마감에는 1차 후보가 아니고 옮긴 마감이 지나야 후보가 된다. 수신이 없으면 90초 마감이 지난 뒤 후보가 된다. 심박 사건의 기존 마감 테스트는 그대로 통과한다.
- [x] AC14. 심박 사건과 워치 도움 요청 사건의 1차, 2차, OK 안내, 취소 동작이 바뀌지 않는다(기존 `IncidentEscalationTest`, `IncidentRepositoryTest`, `IncidentServiceTest`, `IncidentTimeoutSchedulerTest` 통과. 넘어짐 전용 경로를 기대하던 테스트는 새 동작으로 고친다).
- [x] AC15. V23을 적용하면 `FALL_SUSPECTED`이고 1차 없음, 상황 종료 없음, 상태 `OPEN`, `CHECKING`, `ESCALATED`인 행만 `situation_ended_at_ms = COALESCE(last_detected_at_ms, opened_at_ms) + 300000`, `state = ESCALATED`가 되고, 그 행은 `findDueIds` 후보가 아니며 확인 화면 수신이 와도 응답 기한이 바뀌지 않고 보호자 outbox 행이 생기지 않는다. `OK_CLOSED`, `RESOLVED` 넘어짐 행, 1차를 보낸 행, 이미 닫힌 행, 심박과 도움 요청 행은 그대로다. `FlywayMigrationMySqlTest`가 통과한다.
- [x] AC16. 알림 기록 CSV에서 보호자 알림이 나간 넘어짐 사건 행의 `guardian_alert_queued_at_ms`가 채워진다. (내보내기는 종류를 보지 않고 `initial_alert_sent_at_ms`를 싣는다. 기존 `IncidentAlertRecordRepositoryTest`가 이 칸을 확인하고 넘어짐 행도 대상 종류다. 새 테스트는 더하지 않았다.)
- [x] AC17. `./gradlew :backend:widyu-api:test`와 `bash scripts/harness/run-module-tests.sh domain`이 통과한다.

## 8. 영향 범위 / 마이그레이션

### 8.1 고치는 파일

| 모듈 | 파일 | 변경 |
| --- | --- | --- |
| widyu-domain | `fcm/NotificationType.java` | `FALL_EMERGENCY` 한 줄 |
| widyu-domain | `fcm/NotificationContracts.java` | 새 종류의 data 키(3.2절) |
| widyu-api | `fcm/dto/NotificationCopy.java` | 카탈로그 두 줄(`S04-FALL`, `S06-FALL`), `allowed`에 넘어짐 규칙 |
| widyu-api | `incident/repository/IncidentRepository.java` | 1차, 2차 조건에 넘어짐, 2차 취소의 창 예외에 넘어짐, 확인 화면 수신 종류에 넘어짐, `escalateFallTimedOut` 삭제 |
| widyu-api | `incident/application/IncidentEscalation.java` | 종류 조건 세 곳, 알림 종류 선택, `escalateFallTimedOut` 삭제 |
| widyu-api | `incident/application/IncidentTimeoutScheduler.java` | 호출 한 줄 삭제 |
| widyu-api | `incident/application/IncidentService.java` | 넘어짐 첫 마감 `prompt-wait-sec`(5.6절) |
| widyu-api | `incident/dto/response/IncidentStatusResponse.java` | 넘어짐은 시간 창으로 끝나지 않음(5.3절) |
| widyu-api | `resources/db/migration/V23__close_legacy_fall_incidents.sql` | 신규(4.2절) |
| docs | `docs/contracts/fcm-contract.json` | 테스트가 다시 쓴다 |
| docs | `backend/CLAUDE.md` `incident` 절 | 「낙상은 `opened_at_ms + 60초` 그대로다 … 여기서 보호자에게 다시 알리지 않는다」를 새 동작으로 |
| docs | ADR-0039 결정 9 | 「낙상은 지금 서버 동작을 바꾸지 않는다」에 2026-12-12 PM 결정과 이 LLD를 덧붙인다 |
| 테스트 | `NotificationTypeTest`, `NotificationContractsTest`, `NotificationCopyTest`, `IncidentEscalationTest`, `IncidentRepositoryTest`, `IncidentTimeoutSchedulerTest` | 새 동작. `IncidentRepositoryTest`의 「낙상 사건이 마감을 넘기면 상태만 올라가고…」와 스케줄러 테스트의 `escalateFallTimedOut` 검증은 지운 경로라 고친다 |

`FallAssessmentService`, `FollowupCardService`, `IncidentAlertExportService`, 앱 API 경로, Swagger는 바뀌지 않는다. 넘어짐 마감을 심박 규칙으로 맞추려고 `IncidentService.openForAlert` 넘어짐 분기 한 줄과 `IncidentRepository.markPromptDisplayed` 한 조건을 바꿨다(5.6절). `prompt-displayed` API의 응답 형식은 그대로이고 넘어짐 사건에서 `deadlineExtended`가 `true`일 수 있게 된다.

**#1272(PR #1273)와의 관계.** #1273은 `NotificationType.tracksDeviceReceipt()`(긴급이고 `DATA_ONLY`가 아닌 종류)를 더하고, 그 종류의 실증 참가자 발송 행을 30일 보관 정리에서 뺀다(LLD-0224). `FALL_EMERGENCY`는 `CRITICAL`이고 `PUSH_AND_CENTER`라 자동으로 폰 도착 집계와 참가자 보관 대상에 들어간다. 넘어짐 위급도 심박 위급과 같이 도착을 재고 보관해야 하므로 의도한 동작이다. #1273이 먼저 머지되면 그 PR의 `NotificationTypeTest`「폰 도착을 재는 종류는 셋」 단정(`SAFETY_SELF_CHECK`, `HEART_RATE_EMERGENCY`, `SELF_HELP_REQUESTED`)에 `FALL_EMERGENCY`를 더해 넷으로 고친다. 이 이슈가 먼저 머지되면 #1273 쪽이 넷으로 맞춘다.

### 8.2 데이터

- V23은 데이터 UPDATE 한 문장이다. 테이블 잠금이 짧다(넘어짐 행만, `kind`에 인덱스가 없어 `incident` 전체를 훑는다. 행 수가 적어 문제 없다고 보지만 개발 서버 행 수는 미확인).
- `ddl-auto: validate`와 엔티티가 어긋날 일이 없다(칸 변경 없음).

### 8.3 켜는 순서

PM 답(2026-12-13): 「보호자 앱을 고치기 전에는 넘어짐 보호자 알림을 켜지 않습니다. 앱 수정 일정은 따로 알려 드리겠습니다.」 별도 켜고 끄는 스위치는 만들지 않는다. **이 PR의 병합 시점이 곧 넘어짐 보호자 알림을 켜는 시점이다.**

1. #1264(넘어짐 판정 호출, V21)와 #1276(참여 종료일, V22)이 먼저 병합돼야 한다. 팀원 시험으로 넘어짐 판정(`sensor.fall-ai.enabled`)이 개발 서버에서 먼저 켜질 수 있다. 이 PR이 병합되기 전에는 넘어짐 사건이 지금처럼 보호자 알림 없이 상태만 바뀐다. 이 동작은 이 PR이 건드리지 않는다.
2. 보호자 앱 대응(3.5절)이 배포된 것을 확인한다.
3. 그 뒤 이 PR을 병합한다. 개발 서버 배포와 함께 V23이 돌고 넘어짐 보호자 알림이 켜진다.

앱 대응 전에 이 PR이 병합되면 3.4절대로 위급 화면 없이 일반 알림만 뜨고 2차가 늘 전원에게 간다. 12-16 미팅과 하루 현장 체험에서는 보호자 알림이 들어가기 전이면 넘어짐 판정을 켜지 않는다(PM 답 2026-12-12). 운영 서버는 아직 없다. 개발 서버 기준이다.

**V21, V22 없이 V23만 있는 이 브랜치.** 이 브랜치는 develop(V20까지) 기준이라 V21, V22가 없다. Flyway는 버전 사이 빈 번호를 허용하므로 V20 다음 V23을 그대로 적용한다. 테스트 프로필은 Flyway를 끄고(`application-test.yml`) `FlywayMigrationMySqlTest`만 일회용 MySQL로 돌린다. 문제는 병합 순서다. V23이 먼저 개발 서버에 적용된 뒤 V21이나 V22가 들어오면, `out-of-order`가 기본 false라 그 파일은 적용되지 않고 「적용 안 된 낮은 버전」으로 검증(`validate-on-migrate`)에 걸려 기동이 멈춘다(먼저 적용된 높은 번호 뒤에 낮은 번호를 넣는 경우를 실제 MySQL에서 재현했다). 이 PR은 앱 대응 배포를 기다려 가장 늦게 들어가므로 가장 큰 번호를 쓴다(1번). V23 내용은 `incident` 표만 쓰고 V21의 `fall_impact`에 기대지 않는다.

## 9. 미결정 사항 (Open Questions)

- [x] **Q1. 넘어짐 보호자 알림 문구.** 닫음(PM 답 2026-12-13). 문구는 3.1절, 코드 `S04-FALL`, `S06-FALL`은 PM이 주지 않아 카탈로그 규칙으로 정했다(3.1절 근거).
- [x] **Q2. 보호자 앱이 새 알림 종류를 받으면 어떻게 처리하는지(앱 담당 답 2026-12-13, 위듀케어 `3b6dff3` 코드로 확인).** 닫음. 결론: 모르는 종류는 무시하지 않고 일반 알림으로 뜨며, 탭하면 `deepLink`(`/location?seniorId=`)로 그 어르신 위치 화면이 열린다. 위급 화면과 보호자 대응 기록은 `notificationType == HEART_RATE_EMERGENCY`에만 묶여 있어 `FALL_EMERGENCY`에는 나가지 않고, 2차가 늘 전원에게 간다(3.3, 3.4절). 서버 계약은 새 종류 `FALL_EMERGENCY`, `deepLink` `/location?seniorId={seniorId}`, data는 3.2절로 확정한다. 앱 수정 내용은 3.5절이다.
  - 남은 것: 앱 대응(3.5절) 배포 일정(답할 사람: 앱 담당, PM이 따로 알려 준다고 함). 배포된 앱이 `3b6dff3`과 같은지는 미확인. 답 전 동작: 이 PR을 병합하지 않는다(8.3절).
- [x] **Q3. 넘어짐 응답 마감을 심박처럼 「확인 화면이 뜬 시각 기준」으로 맞출지.** 결정(2026-12-13, 사용자): 심박 규칙으로 맞춘다. 처음 90초, 화면이 뜨면 그때부터 60초, 상한 150초 직전. 구현과 근거는 5.6절, 인수조건은 AC13이다. 어르신 앱은 고치지 않아도 된다(5.6절).
- [x] **Q4. 「도움 요청」의 뜻과 워치 도움 요청.** 닫음(PM 답 2026-12-13). 알림 조건은 「제한 시간 안에 괜찮다고 답하지 않음」 하나다. 확인 화면은 그대로, 워치 도움 요청 버튼은 지금처럼 별개 사건이고, 넘어짐 확인 중 워치 버튼을 누르면 보호자가 두 알림을 다 받는 것을 실증에서 받아들인다. 넘어짐 사건에 `HELP`가 들어오는 서버 입구와 그때의 동작은 5.1절이다(알림 시각은 무응답과 같다). 워치 앱이 사건 응답 API로 `HELP`를 보내는지는 미확인으로 남는다.
- [ ] **Q5. 위듀 확인 화면 문구(답할 사람: 앱 담당, PM).** 어르신 앱(`163578c`) 확인 화면 본문은 `lib/feature/safety_check/widget/safety_check_content.dart`에 「평소와 다른 심박이 감지됐어요.」, 「괜찮으시다면 정해진 시간 안에 버튼을 눌러주세요. 응답이 없을 경우 보호자분께 안부를 전해드려요.」로 박혀 있고 사건 종류를 보지 않는다(코드로 확인). 넘어짐 사건에도 이 심박 문구가 뜬다. 서버 푸시 문구는 넘어짐용(「괜찮으세요?」)이다. 서버 변경은 없다.
  - 답 전 동작(제안): 서버는 그대로. 앱이 사건 종류로 문구를 고르려면 서버가 확인 푸시 data에 사건 종류를 실어야 하는데 지금은 싣지 않는다(`selfCheckMessage`). 앱 담당이 필요하다고 하면 후속 이슈로 `kind` 키를 더한다.
- [x] **Q6. ADR-0039 결정 9 개정.** 닫음. 구현 PR에서 결정 9에 PM 결정과 이 LLD를 덧붙였다.

## 10. 참고

- 코드(develop `56e9de29`): `IncidentEscalation`, `IncidentRepository`, `IncidentTimeoutScheduler`, `IncidentService`(`openForAlert`, `applyRespond`, `selfCheckMessage`), `NotificationType`, `NotificationCopy`, `NotificationContracts`, `DegradedAlertMarker`, `FcmOutboxTransactions.markDecisionDelivered`, `FcmHttpTransport`, `FcmDeliveryReceiptService`, V1, V2 마이그레이션.
- PM 답(2026-12-12): 1절 원문, 12-16 미팅과 현장 체험에서는 보호자 알림 전이면 넘어짐 판정을 켜지 않는다.
- PM 답(2026-12-13): 문구(3.1절), 「도움 요청」 정정(1절), 앱 대응 전에는 켜지 않음(8.3절). 넘어짐 하루 확인 알림 상한 없음, 회차 밖 내보내기 필요 없음(#1264 쪽 답, 이 LLD와 무관).
- 앱 저장소: 이 기기에 없다. `gh api`로 읽기만 했다.
  - 위듀케어 `GB-able/WIDYU-care` 커밋 `3b6dff31ac56769ab41f004da48a5e1003cf1b40`: `lib/utils/notification/push_manager.dart`, `lib/utils/notification/emergency_push_manager.dart`, `lib/models/enums/notification_type.dart`, `lib/services/heart_service.dart`, `lib/routes/custom_router.dart`(위급 화면 경로), `lib/views/emergency/`, `lib/views/notification/widgets/notification_list.dart`, `android/app/src/main/kotlin/com/widucorp/care/EmergencyPushReceiver.kt`, `AndroidManifest.xml`. `lib` 전체에서 `acknowledgeIncident`, `/incidents` 사용처를 검색했다.
  - 위듀 `GB-able/WIDYU-widyu` 커밋 `163578cfe5268c92ed5f1bf931444c858b456f69`: `lib/feature/safety_check/safety_check_view_model.dart`, `safety_check_screen.dart`, `widget/safety_check_content.dart`, `lib/core/data/source/incident/incident_remote_data_source_impl.dart`. 워치 앱은 읽지 않았다.
  - 앱 담당 답(2026-12-13): 3.3절, 5.6절에 요지를 옮겼다. 배포된 앱이 위 커밋과 같은지는 미확인.
