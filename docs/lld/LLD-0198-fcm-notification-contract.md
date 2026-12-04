# LLD-0198: 서버와 앱이 같이 쓰는 FCM 알림 계약을 코드로 선언하고 검증한다

| 항목 | 값 |
| --- | --- |
| 상태 | Draft |
| Issue | #1194 |
| 관련 ADR | - |
| 관련 LLD | LLD-0060(알림 타입 레지스트리), LLD-0109(FCM data 계약), LLD-0076(보호자 딥링크) |
| 작성자 | Claude / feature-1194 |
| 작성일 | 2026-11-30 |

## 1. 목적 / 배경

서버와 두 앱(위듀, 위듀케어)은 FCM 푸시로 이어져 있지만, 무엇을 주고받는지 한곳에 적혀 있지 않다.

- 서버는 data 키를 여러 곳에서 각자 넣는다. 공통 키는 `FcmHttpTransport`가, 알림별 키는 `FcmSendDto.dataForEnqueue`와 각 리스너가 넣는다(약 13개 파일).
- 두 앱은 서버 `NotificationType` 이름을 Dart enum으로 손으로 복사해 두고(각 12개), `data['notificationType'] == '...'`로 판정한다.
- 문서 계약 LLD-0109는 사람이 읽는 표라 검사에 쓸 수 없다.

과거 사고 23건을 모아 원인 변경을 추적했다. **서버 코드와 앱 코드가 실제로 동시에 어긋났던 사고는 7건**이고, 원인 변경(PR 단위)은 5개였다.
- 키 제거(#902 `type`)
- 앱이 기대한 키를 서버가 보내지 않음(`seniorName`)
- 서버가 보내는 타입을 앱이 처리하지 않음(복약 타입 분리, `SELF_HELP_REQUESTED`)
- 특정 경로에서만 키 누락(저하 경로 `entityId`)
- 딥링크 경로 불일치(`/goal/medicine`)
- 앱이 하드코딩한 옛 문구

나머지 사고는 앱이 푸시를 읽기 전에 고쳐졌거나, 문서와만 어긋났다.

같은 사례로 두 검사를 비교했다. 숫자는 모두 이번 실험 기준이고, 이 LLD의 구현(계약 검증)은 아직 재지 않았다.

| | 저장소 전체 키 이름 비교 (결정적) | AI 교차 저장소 리뷰 |
| --- | --- | --- |
| 실제 사고 7건 검출 | 2 | 5 |
| 원인 PR 5개 중 기대 사고를 하나라도 잡음 | 2 | 4 |
| 실제 PR 지적 정밀도 (실제 계약 불일치인 지적 / 전체 지적) | 2/4 | 16/20 |
| 정상 PR 21개 중 틀린 지적이 나온 PR | 1 | 2 |
| 변이 사례: 결함 20건 검출 | 4 | 19 |
| 변이 사례: 정상 6건 중 오경보 | 0 | 1 |
| 변이 지적 정밀도 | 4/4 | 32/33 |
| 비용, 시간 (사례당) | 0원, 1초 미만 | 약 0.4~0.65달러, 34~51초 |

- 변이 사례 26건(결함 20, 정상 6)은 개발용 13건(결함 10, 정상 3)과 평가용 13건(결함 10, 정상 3)으로 나눴다. 위 변이 수치는 둘을 합친 값이다.

AI 교차 저장소 리뷰가 더 많은 계약 불일치를 찾았다. 별도 판정자가 그 지적을 분석했다. 실제 PR에서 나온 실제 불일치 16개 중 14개, 변이에서 검출한 19건 중 18건이 **명시적인 알림별 계약과 테스트로 검증 가능한 유형**으로 분류됐다. 이를 바탕으로 결정적 계약 검증을 설계하고, 구현 뒤 별도 평가로 실제 검출 능력을 확인한다. AI 리뷰를 더할지는 그 결과로 따로 정한다.

이 설계는 네 가지를 구분한다.
- 계약 선언은 무엇이 올바른지 정의한다.
- 생성 경로 테스트는 서버가 올바른 데이터를 만드는지 검증한다.
- 앱 비교는 앱이 그 데이터를 이해하는지 확인한다.
- 호환성 분류는 변경이 기존 앱에 영향을 줄 가능성을 표시한다.

**계약에 적어 둔 것과 실제로 검증하는 것을 문서에서 구분해 적는다.**

## 2. 범위

### In scope
- 변경 모듈: widyu-domain / widyu-api, `scripts/contract/`, `docs/contracts/`
- 알림 종류마다 **받는 앱**과 **data 키 규칙**(필수, 선택, 조건부)을 선언한다. 키마다 **ID 종류**도 선언한다.
- 딥링크 템플릿, 전달 방식, 앱 사용 중 표시, 우선순위로 정해지는 안드로이드 채널은 기존 `NotificationType`과 `FcmHttpTransport` 값을 계약에 그대로 싣는다. 같은 값을 두 곳에 적지 않는다.
- 접수 시점과 전송 시점의 검증기, 그리고 생성 경로 테스트(정상, 저하 경로별 payload와 ID 값 검증)를 둔다.
- 계약을 `docs/contracts/fcm-contract.json`으로 내보내고, 코드와 다르면 테스트가 실패하게 한다.
- 앱 비교 스크립트와 호환성 위험 분류 스크립트를 둔다.

### Out of scope
- **앱 코드 수정**: 앱 enum을 계약 파일에서 생성하는 것은 앱 팀에 제안만 한다.
- **AI 리뷰 봇**
- **REST API 계약**
- **푸시 문구 계약**: 앱이 서버 문구를 하드코딩하는 문제는 앱 팀 규칙으로 넘긴다.
- **조건부 키의 규칙 엔진**: 조건은 생성 경로 테스트로 검증한다(3.1).
- **Flutter 분기 단위 정적 분석기**: 추적할 수 없는 것은 `UNKNOWN`으로 둔다(5.4).

## 3. 인터페이스 / API

HTTP API와 FCM payload 자체는 바뀌지 않는다. 새로 생기는 것은 계약 선언과 내보내기 파일이다.

### 3.1 선언 (widyu-domain)

```java
// com.widyu.fcm.NotificationContracts (중첩 타입)
public record NotificationContract(Set<Recipient> recipients, Map<String, KeyRule> keys,
                                   Map<Recipient, Set<String>> deepLinks, boolean appMustHandle) {}
public record KeyRule(Presence presence, IdKind idKind, String condition, Recipient only) {}
public record EnvelopeRule(Presence presence, Stage stage, String condition) {}
public enum Recipient { SENIOR, GUARDIAN }
public enum Presence { REQUIRED, OPTIONAL, CONDITIONAL }
public enum Stage { ENQUEUE, TRANSPORT }
public enum IdKind { NONE, MEMBER_ID, INCIDENT_REF, ALBUM_ID, COMMENT_ID, MEDICINE_SCHEDULE_ID,
                     HEALTH_SCHEDULE_ID, FOLLOWUP_CARD_ID, DECISION_ID, MIXED }
```

- ID 종류는 지금 생산 코드가 실제로 싣는 값으로 정했다. 복약 일정과 건강 일정은 다른 테이블이라 나눴다. `SENIOR_PROFILE_ID`를 싣는 생산자는 없어서 빼고, `seniorId`가 회원 ID라는 점은 생산 경로 테스트(AC10)로 확인한다.
- `MIXED`는 한 키에 여러 엔티티 ID가 섞이는 경우다. 지금은 `GOAL_ACHIEVED`의 `entityId`(걷기, 건강 일정, 복약 인증 ID)뿐이고, 조건 설명에 구분 방법을 적는다.
- **딥링크는 받는 앱마다 다르다.** `NotificationType` 템플릿은 기본값이고, 생산자가 보호자용 경로(`GuardianDeepLinks`)나 시니어용 경로로 덮어쓰는 알림이 있다(앨범 5종, 목표 달성 2종, 건강 일정 예정, 방장 변경). 계약의 `deepLinks`에는 템플릿과 다른 앱의 경로만 적고, `NotificationContracts.deepLinks(type, recipient)`가 최종 후보를 돌려준다. 후보가 여럿이면(목표 달성의 걷기, 건강 일정, 복약 상세) 그중 하나여야 한다. 후보가 비어 있으면 목적지가 없는 알림이고 `deepLink`는 빈 문자열이 정상이다.
- `KeyRule.only`는 한 앱에만 보내는 키다. 예를 들어 건강 일정 예정 알림의 `seniorId`는 보호자에게 필수이고 시니어에게는 보내지 않는다. 받는 앱에 따라 달라지는 키를 `CONDITIONAL`로 뭉뚱그리지 않기 위해 둔다.
- `appMustHandle` 필드는 기본 규칙 밖에서 명시한 경우만 true다. 실제 판정은 `NotificationContracts.appMustHandle(type)`이 기본 규칙과 합쳐서 한다. 지금 명시한 알림은 `SAFETY_SELF_CHECK`(BANNER 표시지만 본인확인 화면을 띄워야 함) 하나다.

- 모든 `NotificationType`에 계약이 하나씩 있다. 빠지면 테스트가 실패한다.
- 공통 키(`notificationType`, `notificationId`, `eventId`, `deepLink`, `sentAt`, 안전 알림의 `deliveryId`)는 봉투 규칙으로 한 번만 선언하고, **어느 단계에서 생기는지**(접수, 전송)를 함께 적는다. 알림별 계약에는 알림 고유 키만 적는다.
- 레거시 푸시는 **DTO의 `notificationType`도, 최종 data의 `notificationType`도 등록 타입이 아닌** 푸시만이다. 계약 대상이 아니고 내보내기 파일에 `legacy`로 따로 적는다. DTO 타입은 비었지만 data에 등록 타입을 적은 푸시(지금은 낙상 본인확인, #1198)는 앱이 그 타입으로 처리하므로 계약 대상이고, 검증기는 data의 타입으로 계약을 찾는다.

선언 항목마다 검증 방법이 다르다. 선언만 하고 검증하지 않는 항목은 없게 한다.

| 선언 | 런타임 검증기 | 생성 경로 테스트 | 앱 비교 |
| --- | --- | --- | --- |
| `REQUIRED` 키 | 존재, 비어 있지 않음(`only`가 있으면 그 앱 수신에만 요구) | 해당 경로 payload에 있음 | 앱이 읽는 키와 비교 |
| 봉투 `deepLink` | 키 존재. 받는 앱의 딥링크 후보가 비어 있으면 빈 문자열이 정상, 후보가 있으면 비어 있으면 위반(자리표시자를 못 채운 경우) | **최종 값이 받는 앱의 후보 중 하나와 맞음**(자리표시자 자리는 그 키의 실제 값) | 경로가 앱 라우트에 있음 |
| `OPTIONAL` 키 | 확인 안 함 | 확인 안 함 | 앱이 읽는 키와 비교 |
| `CONDITIONAL` 키 | **선택으로 취급**(런타임은 경로를 모름) | **정상 경로에서 있음, 허용된 경로(예: DB 장애 저하)에서만 없을 수 있음** | 앱이 없는 경우를 처리하는지는 `UNKNOWN` |
| `idKind` | 형식만(숫자, `inc-` 접두 등) | **값이 기대한 엔티티의 ID와 같음**(픽스처에서 회원 ID와 시니어 프로필 ID를 다른 값으로 둔다) | 비교 안 함 |
| `recipients` | 확인 안 함 | 받는 사람 유형 | 그 앱이 받는 타입만 비교 대상 |
| `appMustHandle` | 확인 안 함 | 확인 안 함 | 앱 enum에 타입이 있는가(**타입 인식 수준만**) |

ID 의미를 확인하려고 운영 중에 DB를 더 조회하지 않는다. 위급 알림의 처리 비용과 장애 의존성을 늘리지 않기 위해서다.

`appMustHandle`의 기본값은 `presentation=MODAL`이거나 `delivery=DATA_ONLY`이면 true다. 다른 알림도 계약에서 명시적으로 true로 지정할 수 있다.

**계약에는 지금 코드가 보내는 값이 아니라 앱이 올바르게 동작하려면 받아야 하는 값을 적는다.** 현재 구현이 어기는 곳은 계약을 느슨하게 하지 않고, 선언 옆에 이슈 번호를 적은 알려진 위반으로 남긴다(11절). 구조상 값을 얻을 수 없는 경로(DB 장애 저하 경로)만 `CONDITIONAL`로 두고, 앱이 그 키 없이 어떻게 동작하는지 근거를 적는다.

### 3.2 내보내기 파일 `docs/contracts/fcm-contract.json`

```json
{
  "version": 1,
  "envelope": {
    "notificationType": {"presence": "REQUIRED", "stage": "ENQUEUE"},
    "deepLink": {"presence": "REQUIRED", "stage": "TRANSPORT"},
    "sentAt": {"presence": "REQUIRED", "stage": "TRANSPORT"}
  },
  "channels": {"CRITICAL": "widyu_safety_channel", "TIME_SENSITIVE": "widyu_default_channel",
               "INTERACTION": "widyu_default_channel", "PASSIVE": "widyu_quiet_channel"},
  "types": {
    "HEART_RATE_EMERGENCY": {
      "recipients": ["GUARDIAN"], "delivery": "PUSH_AND_CENTER", "priority": "CRITICAL",
      "channel": "widyu_safety_channel", "presentation": "MODAL", "appMustHandle": true,
      "deepLink": "/location?seniorId={seniorId}",
      "keys": {
        "entityId": {"presence": "REQUIRED", "idKind": "INCIDENT_REF"},
        "seniorId": {"presence": "REQUIRED", "idKind": "MEMBER_ID"},
        "seniorName": {"presence": "CONDITIONAL", "condition": "DB 장애 저하 경로에서 스냅샷에 이름이 없으면 생략"}
      }
    }
  },
  "legacy": ["..."]
}
```

받는 앱별 딥링크는 `"deepLinks": {"SENIOR": [...], "GUARDIAN": [...]}`처럼 최종 후보를 앱마다 싣는다(위 예시의 `deepLink` 한 줄은 받는 앱이 하나인 경우). 예시의 키와 값은 형식 설명용이다. 실제 값은 구현에서 지금 코드가 보내는 payload를 확인해 채운다.

## 4. 데이터 모델

DB 변경 없음. 지표 `fcm.contract.violation`을 새로 둔다.
- 태그는 `type`, `rule`, `stage`(enqueue, transport)만 쓴다.
- **한 알림이 두 단계에서 각각 셀 수 있으므로, 이 지표는 위반 알림 수가 아니라 검증 단계별 위반 발생 횟수다.**

## 5. 처리 흐름

### 5.1 선언
`NotificationContracts`가 알림 종류별 계약을 들고 있다. 딥링크, 전달 방식, 표시, 우선순위, 채널은 `NotificationType`과 `FcmHttpTransport`에서 읽어 합친다.

### 5.2 단계별 검증
- `checkEnqueue(type, data)`: `FcmOutboxService.enqueue`가 `dataForEnqueue` 직후 부른다. 대상은 **알림 고유 필수 키**와 `ENQUEUE` 단계 봉투 키다. 전송 단계에서 붙는 공통 키는 이 단계에서 요구하지 않는다.
- `checkTransport(type, data)`: `FcmHttpTransport`가 최종 data를 만든 뒤 부른다. 대상은 최종 전송 계약 전체(알림 고유 키와 모든 봉투 키)다.
- 두 메서드는 내부 검사 로직(`NotificationContracts.violations`, 도메인 모듈의 순수 함수)을 공유한다. 검증기(`NotificationContractValidator`)는 strict 여부, 로그, 지표만 맡는다.
- **받는 앱은 접수 단계에서만 안다.** 전송 단계에는 받는 사람 정보가 없어, 앱 전용 키(`KeyRule.only`), 받는 앱 위반(`recipient:`), 받는 앱별 빈 딥링크 판단은 접수 단계에서만 한다. 전송 단계는 앱과 무관한 필수 키와 봉투 키, 그리고 알림센터 행이 없어야 하는 알림의 `notificationId`(`unexpected:notificationId`)를 본다.
- **실제로 보낼 건만 센다.** 전송 검증은 전송 자격 재확인(`beforeSend`)과 만료 판정을 통과한 뒤, HTTP 본문에 실을 data 그대로 검사한다. 취소나 만료로 보내지 않는 건은 위반 지표에 들어가지 않는다. strict 위반(`ContractViolation`)은 전송 재시도로 바꾸지 않고 드러낸다.
- 타입 판정은 전송기의 옛 `type` 키 변환 규칙(LLD-0109)과 같게, `notificationType`이 없으면 `type`을 본다.
- 전송 검증은 outbox와 저하 경로(`send(FcmDelivery)`)에만 건다. 관리자 테스트 발송은 토큰을 직접 부르는 진단 경로라 계약 대상이 아니다.
- strict 위반 예외는 생산자 코드를 그대로 거친다. 보호자마다 접수 실패를 잡아 로그만 남기는 생산자(건강 일정 예정 등)에서는 테스트에 예외 대신 "그 보호자 알림 0건"으로 드러난다. 생산자 테스트는 발송 건수를 함께 확인해야 한다.
- **알려진 위반**(`NotificationContracts.KNOWN_VIOLATIONS`, 키 `경로:타입:규칙`, 값 이슈 번호)은 strict에서도 예외를 내지 않고 로그와 지표만 남긴다. 경로 `untyped`는 DTO 타입 없이 data에만 타입을 실은 푸시라, 같은 타입의 정상 경로에서 같은 위반이 나면 면제하지 않는다.
- ID 형식 검사(`format:키`)는 값이 있는 ID 키에 적용한다. 회원, 앨범, 댓글, 일정, 설문 카드 ID와 `MIXED`는 숫자, 사건 참조는 `inc-` 접두다. 판정 ID는 `dec-`, `degraded:` 두 형식이라 보지 않는다. 계약을 느슨하게 하는 대신 쓰는 임시 예외이고, 이슈를 고치면 지운다.
- 동작은 환경마다 다르다.
  - `fcm.contract.strict=true`(테스트 프로필): 위반이면 예외를 던진다.
  - `false`(개발과 운영): **발송을 막지 않고** WARN 로그와 지표만 남긴다.
  - **WARN 로그에 payload 값을 남기지 않는다.** 타입, 규칙, 단계, 키 이름만 남긴다. 값에 이름, 회원 ID, 사건 정보가 들어 있기 때문이다.
  - 검증기 자체에서 예외가 나도 잡아서 로그만 남기고 발송을 계속한다.
- **data 값이 null이면(#1234)** 접수는 null을 지우기 전에 검증기에 보이고, 검사 뒤 null 값만 빼고 저장한다. `dataForEnqueue`는 null을 그대로 남기고(`Map.copyOf`를 쓰지 않는다), 빼는 일은 `FcmOutboxService.enqueue` 한 곳에서 한다. 전에는 `dataForEnqueue`의 `Map.copyOf`가 검증기보다 먼저 NullPointerException을 던져 위급 알림 접수가 통째로 멈췄다.
  - 조건부 키가 null이면 `format:키`(조건부 키는 생략만 허용), 필수 키나 필수 봉투 키가 null이면 `missing:키`다. 필수 키 null은 필수 키 누락과 같게 다룬다. strict는 예외, `false`는 로그와 지표를 남기고 그 키 없이 접수를 계속한다.
  - 계약에 없는 키나 타입을 판정하지 못하는 옛 푸시의 null 값은 검사 대상이 아니라 위반 없이 빠진다. 검증기는 계약 키의 누락과 형식만 본다.
  - 2026-12-02 develop(77a0f068) 생산 코드에는 data에 null을 넣는 경로가 없다. 생산자가 `Map.of`, null 검사 뒤 넣기(`IncidentEscalation`의 `decisionId`), 빌더 필드의 `putIfPresent`만 쓴다. 생산자 쪽 검사 하나가 빠질 때 위급 알림이 접수되지 않는 일을 공통 접수 지점에서 막는 방어다.
  - 전송 단계에는 같은 문제가 없다. outbox 행의 data는 위 접수만 저장하므로 null이 남지 않고, 복원(`FcmDelivery.from`)은 null 값을 `INVALID_PAYLOAD`로 거부한다. DB 장애 저하 경로(`DegradedDelivery`)는 스트림 필드를 null 검사 뒤 싣는다. 그래서 `FcmHttpTransport`에는 null 처리를 더하지 않았다.

### 5.3 생성 경로 테스트
조건부 키와 ID 의미는 런타임 검증기로 판단하지 못하므로, 그 값을 만드는 경로의 테스트에서 확인한다.
- 조건부 키(예: 위급 알림의 `seniorName`): 정상 경로 payload에 있고, 허용된 경로에서만 없어도 통과하는지 검증한다. 저하 경로는 이름이 있는 스냅샷과 없는 스냅샷을 나눠, 서버가 가진 이름을 빠뜨리는 회귀를 잡는다.
- 딥링크: 받는 앱별 최종 `deepLink`가 계약의 후보와 맞는지 검증한다. 목표 달성은 목표 종류별로 본다.
- 알려진 위반(낙상 본인확인 `entityId` #1198, 보호자 건강 일정 딥링크 #1200)은 위반을 검출하는 테스트를 두되, 이슈가 고쳐질 때까지 기대값을 "위반이 검출됨"으로 둔다. 고치면 그 테스트가 실패해 정상 기대값으로 바꾸게 된다. 이때 `KNOWN_VIOLATIONS` 항목도 함께 지운다. 남겨 두면 같은 회귀가 strict 검사를 통과한다. 2026-12-01 develop에 #1211(#1198 수정)과 #1213(#1200 수정)이 들어와 두 이슈의 항목을 지웠고, 지금 목록은 비어 있다.
- ID 키(예: `seniorId`): 픽스처에서 회원 ID와 시니어 프로필 ID를 서로 다른 값으로 두고, payload 값이 기대한 엔티티의 ID와 같은지 검증한다.

대상은 계약에 `CONDITIONAL` 키나 `idKind`가 NONE이 아닌 키가 있는 알림 종류다. 테스트가 없는 알림 종류 목록을 완전성 테스트가 출력한다.

### 5.4 내보내기와 앱 비교
**내보내기.** `NotificationContractExportTest`(widyu-api)가 계약을 JSON으로 만들어 `docs/contracts/fcm-contract.json`과 비교한다. 다르면 실패하고 갱신 방법을 안내한다. 갱신은 `CONTRACT_UPDATE=1 ./gradlew :backend:widyu-api:test --rerun --tests '*NotificationContractExportTest'`다(계약 파일만 바뀌면 Gradle이 테스트를 건너뛸 수 있어 `--rerun`). Gradle이 시스템 속성을 테스트 JVM에 넘기지 않아 환경변수를 쓴다.
- 타입마다 받는 앱, 전달 방식, 우선순위, 표시, 안드로이드 채널, `appMustHandle`(기본 규칙 반영값), 받는 앱별 딥링크 후보, 키 규칙을 싣는다. 채널은 `FcmHttpTransport.channelOf`(실제 전송이 쓰는 같은 함수)에서 읽어 값을 두 곳에 적지 않는다.
- 알려진 위반(`knownViolations`)도 싣는다. 앱 팀이 어떤 위반이 이슈로 추적 중인지 볼 수 있다.
- `legacy` 목록은 싣지 않는다. 지금 등록 타입 없이 나가는 푸시는 낙상 본인확인(계약 대상, #1198)과 관리자 테스트 발송(진단 경로)뿐이다.

**앱 비교.** `scripts/contract/check_app_contract.py --contract <json> --widyu <앱 경로> --care <앱 경로>`로 비교한다.
- 비교 단위는 **받는 앱 × 전달 방식 × 알림 종류**다. 그 앱이 받지 않는 알림, 알림센터 전용 알림은 푸시 비교에서 뺀다.
- 키 비교는 앱 코드에서 **알림 종류별 분기**로 읽는 키를 찾을 수 있을 때만 그 알림의 키와 비교한다. 분기를 추적할 수 없으면 정상이나 위반으로 판단하지 않고 `UNKNOWN`으로 둔다. 다른 알림에 있는 키를 이 알림의 유효한 키로 보지 않는다.
- 결과 상태는 `OK`, `VIOLATION`, `UNKNOWN`, `SKIPPED`(앱 저장소를 읽지 못함) 중 하나다. 정상 통과와 분석 불가, 미수행을 구분해 출력한다.
- 확인 항목은 다음과 같다. 앱 비교는 **타입 인식 수준**까지만 확인한다. 핸들러가 실제로 위급 화면이나 동기화를 실행하는지는 보장하지 않는다.
  - 앱 enum 값이 그 앱이 받는 알림에 있는가
  - `appMustHandle` 타입을 그 앱 enum이 아는가
  - 그 앱이 받는 딥링크 경로가 앱 라우트에 있는가
  - 서버가 그 앱에 쓰는 채널을 앱이 만드는가
- 앱마다 다른 경로 변환(위듀케어의 `/post?postId=` → `/post/<id>`)은 스크립트 설정에 명시한다.
- 구현(`scripts/contract/check_app_contract.py`)은 앱의 `enum NotificationType`, `enum AppRoute`, 앱 소스 전체의 채널 문자열을 읽는다. 앞에 `/`가 없는 라우트는 바로 앞 절대 라우트의 자식으로 본다(위듀케어 `/goal` > `medicine`). 라우터 설정 자체는 읽지 않는다.
- 키 비교는 이번 구현에서 하지 않고 모두 `UNKNOWN`으로 둔다. 알림 종류별 분기를 추적하는 분석기는 범위 밖(2절)이다.
- 2026-11-30 실행 결과(위듀 2deab50, 위듀케어 43cf1c3): OK 90, VIOLATION 2, UNKNOWN 42, SKIPPED 0. 위반 2건은 알려진 열린 틈인 위듀 `/survey` 라우트 없음과 위듀케어의 `SELF_HELP_REQUESTED` 미인식(앱 구현 중)이다.

### 5.5 호환성 위험 분류
`scripts/contract/diff_contract.py <base.json> <head.json>`는 실제 호환성을 보장하는 검사기가 아니라 **잠재적 하위 호환성 위험을 분류하는 도구**다. 예를 들어 딥링크 경로가 바뀌어도 옛 앱이 두 경로를 모두 받는다면 문제가 없을 수 있다.

| 변경 | 분류 |
| --- | --- |
| 알림 타입 삭제나 이름 변경 | BREAKING |
| 필수 키 삭제 | BREAKING |
| 필수 키를 선택 키로 변경 | BREAKING |
| ID 종류 변경 | BREAKING |
| 받는 앱에서 기존 대상 제거 | BREAKING |
| 푸시에서 알림센터 전용으로 전환 | BREAKING |
| 딥링크 경로 변경 | REVIEW_REQUIRED |
| 선택 키 삭제 | REVIEW_REQUIRED(옛 앱이 읽는지 확인) |
| 선택 키를 필수 키로 변경 | REVIEW_REQUIRED(서버 생산자 계약 변경) |
| 조건부 조건 변경, 채널 변경 | REVIEW_REQUIRED |
| 선택 키 추가, 새 알림 타입 추가 | ADDITIVE |
| 조건 설명 문구만 변경 | UNCHANGED |

구현(`scripts/contract/diff_contract.py`)에서 정한 해석:
- 조건 설명의 뜻이 바뀌었는지는 문구로 알 수 없다. 그래서 키의 presence가 조건부로 바뀌거나 조건부에서 바뀌면 "조건부 조건 변경"(REVIEW_REQUIRED)으로, presence가 같고 설명 문구만 바뀌면 UNCHANGED로 본다.
- 필수 키를 조건부로 바꾸는 것도 필수 키를 선택으로 바꾸는 것과 같이 BREAKING이다. 앱이 믿고 읽던 키가 빠질 수 있어서다.
- 표에 없는 변경: 필수 키 추가와 받는 앱 추가는 ADDITIVE, 앱 처리 필수로 바뀜과 앱 한정(`only`) 변경, 알림센터 전용이 아닌 전달 방식 변경은 REVIEW_REQUIRED다. 알려진 위반 목록 변경은 비교하지 않는다.

## 6. 예외 / 에러 처리와 실패 정책

| 검증 대상 | 정책 |
| --- | --- |
| 계약 선언 누락 | 테스트 실패 |
| JSON과 코드 불일치 | 테스트 실패 |
| 테스트 중 payload 계약 위반(strict) | 테스트 실패 |
| 생성 경로 테스트 실패(조건부 키, ID 의미) | 테스트 실패 |
| 운영 중 payload 계약 위반 | 로그(값 없이)와 지표, 발송 계속 |
| 운영 중 data 값 null | 위반으로 로그와 지표, 그 키를 빼고 접수 계속(5.2) |
| 검증기 내부 예외 | 로그, 발송 계속 |
| 앱 비교 불일치 | 보고만(비차단) |
| 하위 호환성 위험 | 보고만(비차단), BREAKING이면 PR 본문에 옛 앱 영향 기재 |
| 앱 저장소 접근 실패 | `SKIPPED`로 표시 |

서버 자체의 계약 테스트는 CI에서 실패시킨다. 저장소를 넘나드는 비교와 호환성 분류는 막지 않는다.

## 7. 인수조건 (Acceptance Criteria)

- [x] AC1: 모든 `NotificationType`에 계약이 있고, 하나라도 빠지면 테스트가 실패한다. (`NotificationContractsTest`, 계약 하나를 지우는 변조로 확인)
- [x] AC2: 필수 키가 빠진 payload는 strict 모드에서 예외가 난다. strict=false에서는 발송이 그대로 진행되고 지표가 오른다. (`NotificationContractValidatorTest`, `FcmHttpTransportContractTest`)
- [x] AC3: 계약을 바꾸고 JSON을 갱신하지 않으면 `NotificationContractExportTest`가 실패한다. (SAFE_ZONE_ENTERED에 키 하나를 더하는 변조로 확인)
- [x] AC4: 테스트 픽스처는 회원 ID와 시니어 프로필 ID를 서로 다른 값으로 둔다. (`GoalPointNotificationListenerTest` 프로필 ID 900, 회원 ID 1)
- [x] AC5: `check_app_contract.py`를 현재 develop과 두 앱 HEAD에 돌린 결과를 PR에 첨부한다. 알려진 열린 틈인 위듀 앱의 `/survey` 라우트 없음이 `VIOLATION`으로 나와야 한다. (5.4 실행 결과, PR 첨부는 PR 생성 때)
- [x] AC6: `diff_contract.py`가 5.5의 표대로 분류한다(단위 테스트). (`test_diff_contract.py`, 표 12행)
- [x] AC7: 8절 평가를 돌려 회귀용과 평가용 결과를 따로 기록한다. (8.1, 변이 사례만. 실제 사고 7건은 미실행)
- [x] AC8: 조건부 키가 정상 경로에서 빠지면 테스트가 실패하고, 허용된 저하 경로에서는 통과한다. (`IncidentEscalationTest`의 정상 경로 키 확인, `DegradedEmergencyAlertConsumerTest`의 이름 있는, 없는 스냅샷)
- [x] AC9: 접수 시점에 아직 만들어지지 않은 전송 단계 봉투 키 때문에 `checkEnqueue`가 위반을 내지 않는다. (`NotificationContractViolationsTest`)
- [x] AC10: payload의 `seniorId`에 회원 ID 대신 시니어 프로필 ID를 넣도록 바꾸면 생성 경로 테스트가 실패한다. (보호자 목표 알림 변조로 확인)
- [x] AC11: 알림센터 전용 알림이나 다른 앱 대상 알림을 그 앱의 푸시 계약 위반으로 판단하지 않는다. (`test_check_app_contract.py`)
- [x] AC12: 다른 알림에 있는 키를 해당 알림의 유효한 키로 판단하지 않는다(추적 불가면 `UNKNOWN`). (키는 모두 `UNKNOWN`)
- [x] AC13: strict=false에서 검증기 내부 예외가 나도 발송 흐름이 유지된다(테스트). (`NotificationContractValidatorTest`)
- [x] AC14: 앱 저장소 접근 실패(`SKIPPED`)와 분석 불가(`UNKNOWN`)를 정상 통과(`OK`)와 구분해 출력한다. (`test_check_app_contract.py`)
- [x] AC15: data 값이 null이어도 접수가 예외로 멈추지 않는다. strict=false면 위반 지표가 오르고 그 키 없이 저장되며, strict면 계약 위반 예외가 난다. 필수 키 null은 누락 위반으로 기록된다(#1234). (`FcmOutboxServiceNullDataTest`)
- [ ] `./gradlew :backend:widyu-domain:test :backend:widyu-api:test`가 통과한다.

## 8. 테스트 시나리오와 평가

- **단위**: 검증기(단계별 필수 키, 선택, 조건부, 레거시 제외, 로그에 값 없음, 내부 예외 처리), 내보내기 비교, 호환성 분류 표, 앱 비교(비교 단위, `UNKNOWN`, `SKIPPED`, 경로 변환).
- **생성 경로**: 5.3의 조건부 키와 ID 의미 테스트.
- **회귀 평가 (구현 중 참조 가능)**: 실제 사고 7건과 개발용 변이 13건(결함 10, 정상 3).
- **평가용 변이 13건 (결함 10, 정상 3, 구현 중 정답 미참조)**: 구현을 마친 뒤 한 번만 돌리고 집계로 보고한다.
  - 정답은 봉인 파일에 있다.
  - 다만 채점 요약의 유형별 검출 수는 구현자가 알고 있다. 사례가 1건뿐인 유형은 그 사례의 검출 여부가 드러났다.
- **보고 지표**: 검출률만 비교하지 않는다. 1절 표와 같은 항목(사고, PR 단위, 지적 정밀도, 정상 PR과 정상 변이 오경보, 비용)을 함께 적는다.
- 평가 원자료와 한계(같은 계열 모델 편향, 작은 표본, 변이 제목의 암시)는 개인 문서 `apiDocs/harness/fcm-contract/`에 있다.

### 8.1 결과 (2026-12-01, 결정적 계약 검사만, AI 비용 없음)

| | 계약 검사로 검출 | 기존 테스트만 검출 | 합계 | 정상 변이 오경보(계약) |
| --- | --- | --- | --- | --- |
| 회귀용 변이 (결함 10, 정상 3) | 5 | 2 | 7/10 | 1/3 |
| 평가용 변이 (결함 10, 정상 3, 1회) | 6 | 2 | 8/10 | 0/3 |

- 같은 변이 20건에서 1절의 저장소 전체 키 이름 비교는 4건, AI 교차 저장소 리뷰는 19건을 잡았다. 계약 검사는 11건, 기존 테스트와 합치면 15건이다.
- 계약 파일이 바뀐 사례는 호환성 분류가 모두 설명과 맞았다(알림센터 전용 전환과 타입 이름 변경은 BREAKING, 딥링크 변경은 REVIEW_REQUIRED).
- 타입 상수 이름 변경 2건은 계약 선언이 컴파일을 깨서 숨길 수 없었다. 개발자가 이름을 전부 바꾼 뒤에도 계약 파일 변경, BREAKING, 앱 비교 위반으로 드러났고, 기존 테스트는 못 잡았다.
- 놓친 것: 앱 쪽 키 읽기와 핸들러 변경 3건(범위 밖), 생산자 계약 대조 테스트가 없는 경로 4건(저하 경로 적재, 복약 누락 seniorId, 2차 위급 entityId, 어르신 댓글 commentId). 뒤의 것은 생산자 테스트를 넓혀 줄일 수 있다.
- 오경보 1건은 앱이 푸시 data로 읽지 않는 `remainingLockedCount`를 필수로 선언한 과잉 선언이다.
- 후속(#1210): 놓친 생산 경로 4건에 생산자 테스트를 더했다. 저하 경로는 적재한 항목을 발송 변환까지 거쳐 이름 있는 스냅샷과 없는 스냅샷을 나눠 보고, 복약 누락은 회원 ID와 시니어 프로필 ID를 다른 값으로 둔다. 같은 결함을 다시 넣으면 각 테스트가 실패하는 것을 확인했다. `remainingLockedCount`는 선택(OPTIONAL)으로 낮췄다. 서버는 값을 계속 보내고, 호환성 분류는 규칙대로 BREAKING으로 표시한다.
- 실제 사고 7건은 계약 코드가 없던 시점이라 이번에 재현하지 않았다(미실행).

## 9. 구현 순서 (PR 분리)

1. `NotificationContracts` 선언과 완전성 테스트
2. 단계별 검증기(`checkEnqueue`, `checkTransport`)와 생성 경로 테스트
3. 계약 JSON 내보내기와 변경 감지
4. 앱 계약 비교 스크립트
5. 호환성 위험 분류 스크립트
6. 회귀 평가와 봉인 평가 기록

1~3만으로도 서버에서 계약이 명시적으로 관리되고 실제 생성 데이터와 대조된다. 4~5는 다른 저장소와 연결하는 작업이라 따로 올린다. 모두 이 이슈(#1194)에 묶는다.

## 10. 미결정 사항(Open Questions)

1. CI에서 앱 저장소(비공개)를 읽을 토큰을 줄지. 정해질 때까지 앱 비교는 로컬 스크립트로 돌리고 결과를 PR에 첨부한다.
2. 앱 enum을 `fcm-contract.json`에서 생성할지(앱 팀 결정).
3. 저장소를 넘나드는 비교(앱 비교, 호환성 분류)를 언젠가 막는 검사로 바꿀지. 오탐 기록을 보고 정한다. 서버 자체 계약 테스트는 처음부터 실패시킨다(6절).
4. 운영 서버가 생긴 뒤 `fcm.contract.violation` 지표를 알림에 연결할지.

## 11. 참고

- 계약을 채우며 확인한 서버 쪽 틈(2026-11-30 develop 기준, 이 이슈에서 고치지 않고 계약에 사실대로 적었다).
  - 낙상 경로의 `SAFETY_SELF_CHECK`는 사건 ID를 data에 싣지 않는다. 사건 경로를 `scheme`에만 넣는데 FCM 메시지에는 `scheme` 필드가 없다. 위듀 앱은 `entityId`가 없으면 본인확인 화면을 열지 못하므로 계약에는 필수로 적고, 현재 구현의 위반은 #1198로 따로 고친다. 타입 없이 접수돼 `PUSH_ONLY`인데도 알림센터 행과 `notificationId`가 생기는 것도 같은 원인이다(Codex 검수에서 찾음).
  - `HEART_RATE_EMERGENCY` 저하 경로에는 `entityId`, `safetyEventId`, `deliveryStage`, `decisionId`가 없다. 저하 경로는 DB 장애로 사건 행을 만들지 못할 때 쓰는 길이라 구조상 사건 ID가 없다. 위듀케어 앱은 `entityId`가 없어도 위급 화면은 띄우지만, 확인 기록(`emergency_push_manager.dart` 80~81줄)과 같은 사건 알림 합치기(147~149줄)를 하지 못해 같은 사건 알림이 두 번 오면 대기열에 쌓인다. 나머지 세 키는 앱이 읽지 않는다. 그래서 결함이 아니라 조건부 계약으로 적었다.
  - 같은 알림의 `seniorName`은 이름 없는 저하 스냅샷에서만 빠지고, 이때 위급 화면은 `어르신`으로 표시한다(`custom_router.dart` 330줄).
  - 보호자에게 가는 `HEALTH_SCHEDULE_UPCOMING` 딥링크가 `/goal`이라 위듀케어가 일정 주인을 고르지 못한다. 계약에는 `/goal?seniorId={seniorId}`로 적고 #1200으로 따로 고친다. Codex 검수에서 찾았다.
  - `GOAL_ACHIEVED`의 `entityId`는 원본에 따라 다른 테이블의 ID다(`MIXED`). 지금 두 앱은 이 키를 읽지 않고(위듀케어는 이 타입을 데이터 새로고침 신호로만 쓴다) 영향이 없다. 앱이 읽기 시작하면 키를 나누는 것이 먼저다.
  - 정의만 있고 생산 코드가 없는 타입: `POINT_EARNED`, `POINT_USED`(알림센터 전용, 레지스트리 도입 때부터). 앱도 참조하지 않는다. 지울지 생산 코드를 만들지는 포인트 정책 확인이 필요하다.
- 현재 확인된 열린 틈: 위듀 앱의 `/survey` 라우트 없음(서버 #1170 이후, 기능 스위치 꺼짐). 위듀케어의 `SELF_HELP_REQUESTED` 위급 처리는 앱에서 구현 중이다.
