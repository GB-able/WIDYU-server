# LLD-0199: 개발용 심박 위급 API가 실제 위급과 같은 심박 기록을 남긴다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1196 |
| 관련 ADR | - |
| 관련 LLD | [LLD-0103](LLD-0103-incident-lock-before-snapshot.md)(개발용 API의 회원 잠금), [LLD-0102](LLD-0102-heart-latest-write-after-commit.md)(최신값은 커밋 뒤 쓴다), [LLD-0160](LLD-0160-heart-emergency-open-after-connection-release.md)(위급 사건은 저장 커밋 뒤 연다) |
| 작성자 | Claude / feature-1196 |
| 작성일 | 2026-11-30 |

## 1. 목적 / 배경

개발용 위급 API(`POST /api/v1/dev/incidents/heart-emergency`)는 사건(incident)과 시니어 본인확인 푸시만 만들고 심박 위급 기록(`heart_rate_emergency`)을 남기지 않았다. 보호자 앱의 위급 화면은 세 API를 읽는다.

| API | 읽는 데이터 | 변경 전 결과 |
| --- | --- | --- |
| `GET /api/v1/heart-rate/emergency/recent` | 최근 15분 안 `heart_rate_emergency` 행 유무 | 위급 없음 |
| `GET /api/v1/heart-rate/graph` | 최근 5분 안 위급 기록으로 정한 위급 사이클, 그 구간의 `heart_rate_event` | 사이클이 없어 빈 그래프 |
| `GET /api/v1/heart-rate/status` | 최신 심박(Redis), 30초 신선도 | 실제 측정 그대로(위급 아님) |

그래서 개발 서버에서 보호자 앱의 위급 화면을 시험할 수 없었다. 이 문서는 개발용 API가 사건을 열 때 실제 단건 위급 경로와 같은 모양의 심박 기록을 함께 남기게 한다.

## 2. 범위

### In scope
- 변경 모듈: widyu-api만. 스키마 변경 없음
- `DevIncidentService.triggerHeartEmergency`가 사건을 여는 같은 트랜잭션에서 심박 샘플 3개와 위급 기록 1행을 저장한다
- 커밋 뒤 최신 심박을 위급 값으로 쓴다(실제 단건 경로와 같다)
- `HeartRateEmergencyRepository.existsByMemberIdAndMeasuredAt` 조회 메서드 추가(UK 충돌 회피용)

### Out of scope
- 운영 위급 판정 경로(`HeartRateService.processHeartRate`, `HeartRateBatchService`)의 동작. 바꾸지 않는다
- 보호자 위급 푸시 범위. 개발용 API가 보내는 푸시는 지금과 같다(5.3절)
- 개발 데이터 표식 칸. 새 칸을 만들지 않는다(8절 한계)
- 판정 기록(`decision_record`). 실제 단건 경로도 남기지 않는다
- `/heart-rate/status` 조회 로직. 다른 작업(#1195)이 바꾸며 이 문서는 최신값 쓰기만 한다

## 3. 인터페이스 / API

요청, 응답, 프로필 제한(`@Profile({"local","dev"})`)은 그대로다. 운영 프로필에서는 빈이 없어 404다.

```http
POST /api/v1/dev/incidents/heart-emergency
```

달라지는 것은 호출 뒤 다른 API의 응답이다.

| API | 호출 직후 |
| --- | --- |
| `/heart-rate/emergency/recent` | `detected=true` (15분 동안) |
| `/heart-rate/graph` | 위급 사이클이 잡혀 `firstEmergency`(140bpm), `events` 3개, `emergencyHistory.emergencyCount` +1 |
| `/heart-rate/status` | 30초 동안 `EMERGENCY`, 140bpm. 그 뒤 실제 측정이 없으면 기존 신선도 규칙대로 `UNKNOWN` |

## 4. 데이터 모델

스키마 변경 없음. 한 번 호출에 저장하는 행:

| 테이블 | 행 | 값 |
| --- | --- | --- |
| `heart_rate_event` | 최대 3 | `measured_at` = 시험 시각 - 2초, -1초, 0초. `heart_rate=140`, `status=EMERGENCY`, `accuracy=null`, `batch_id=null` |
| `heart_rate_emergency` | 최대 1 | `measured_at` = 시험 시각. `heart_rate=140`, `location=null` |

- 140bpm 빈맥은 실제 위급 판정에 해당하는 시험값이다.
- `accuracy`·`batch_id`가 null인 것은 실제 단건 경로(`HeartRatePersistenceService.saveMeasurement`)와 같다.
- **시험 시각 = 기준 밀리초 + 1마이크로초**(두 컬럼 모두 `datetime(6)`). 기준 밀리초는 호출 시각을 밀리초로 자른 값이고, Redis에 저장된 최신값의 측정 시각(밀리초)이 그와 같거나 늦으면 그 1밀리초 뒤다. 샘플 3건, 위급 기록, 최신값이 모두 이 시각을 기준으로 쓴다.
  - 실제 샘플이 쓸 키를 차지하지 않는다. 배치 샘플 시각은 `ts_ms`(밀리초)에서 만들어 마이크로초 자리가 늘 0이다. 시험 샘플이 같은 밀리초에 있어도 뒤늦게 온 실제 샘플의 시각과 같지 않으므로, 실제 샘플이 `(member_id, measured_at)` 중복으로 오인돼 저장과 위급 판정을 건너뛰지 않는다.
  - 최신값 비교가 맞는다. 최신값은 측정 시각을 밀리초로 비교해 같거나 이르면 덮지 않는다(LLD-0090). 초로 자르면 `12:00:00.800` 호출이 `12:00:00.000` 실제 측정과 같은 시각이 돼 최신값이 바뀌지 않는다. 밀리초로 잘라도 기기 시계가 앞서 호출과 같은 밀리초(`.800000`)나 그 뒤의 실제 측정이 이미 최신값에 있으면 덮지 못하므로, 쓰기 전에 최신값을 한 번 읽어 시험 시각을 그 뒤로 민다. 최신값을 못 읽으면(Redis 장애) 호출 시각을 쓴다.
- 앞 두 샘플은 상태가 `EMERGENCY`이지만 위급 기록이 없다. 실제 경로에서도 AI가 `EMERGENCY`를 주되 `alert=false`이면 이 모양이 된다(`HeartRateAnomalyDetector`: 위급 = `alert && EMERGENCY`).

## 5. 처리 흐름

### 5.1 순서

1. 호출자 확인(트랜잭션 밖, 기존과 같음)
2. 최신값(`HeartRateResultRepository.findByMemberId`)을 한 번 읽어 시험 시각 `measuredAt`을 정한다(4절). 트랜잭션 밖이다
3. `TransactionTemplate` 트랜잭션
   1. 회원 행 잠금 `findByIdForUpdate`(첫 쿼리, LLD-0103)
   2. 열린 심박 사건을 끝낸다(기존과 같음)
   3. **심박 샘플 3개 저장**. 각 시각에 `existsByMemberIdAndMeasuredAt`이 참이면 건너뛴다
   4. **위급 기록 1행 저장**. 같은 시각 위급 기록이 있으면 건너뛴다
   5. `incidentService.openForAlert(seniorId, HR_ANOMALY)` (기존과 같음, 본인확인 푸시)
4. 커밋 뒤 `heartRatePersistenceService.updateLatestResult(seniorId, EMERGENCY, 140, measuredAt)`

### 5.2 실제 경로와의 대응

| 단계 | 실제 단건 경로 | 개발용 API |
| --- | --- | --- |
| 심박·위급 저장 | `saveMeasurement` 트랜잭션 | 사건 열기와 같은 트랜잭션 |
| 저장에 쓰는 팩토리 | `HeartRateEvent.of`, `HeartRateEmergency.of` | 같음 |
| 사건 열기 | 커밋 뒤 `notifyEmergency` → `HeartRateEmergencyNotificationService` → `openForAlert` | `openForAlert` 직접 호출(기존과 같음) |
| 보호자 최초 알림 | `selfCheckFirst=false`면 `IncidentEscalation.sendImmediately` | 부르지 않음(기존과 같음) |
| 최신값 | 커밋 뒤 `updateLatestResult` | 같음 |

`saveMeasurement`를 그대로 재사용하지 않은 이유:
- `@RetryOnTransientLockFailure`가 붙어 있어 최외곽 트랜잭션에서만 불러야 한다. 개발용 API는 회원 잠금과 사건 열기를 한 트랜잭션에 묶으므로 안에서 부르면 재시도가 깨진다.
- 샘플마다 심박과 위급 기록을 함께 저장하고, 같은 시각 행이 있을 때 건너뛰는 처리가 없다.

그래서 같은 엔티티 팩토리와 리포지토리로 저장만 따라 한다.

### 5.3 보호자 위급 푸시

**추가 푸시는 없다.** 위급 기록 저장은 리포지토리 `save`뿐이고 엔티티 리스너나 이벤트 발행이 없다. 보호자 최초 알림은 `HeartRatePersistenceService.notifyEmergency` → `HeartRateEmergencyNotificationService`에서만 나가는데 개발용 API는 이 경로를 부르지 않는다. 푸시는 지금처럼 시니어 본인확인 푸시, 그리고 무응답 때 기존 사건 흐름(`IncidentTimeoutScheduler`)이 내는 알림뿐이다.

## 6. 예외 / 에러 처리

- 새 에러 코드 없음.
- 같은 시니어의 개발용 호출끼리는 회원 잠금으로 줄을 서므로 존재 확인 뒤 UK 충돌이 없다.
- 실제 샘플과 시각이 겹치는 경우는 단건 경로가 마이크로초까지 같은 시각을 보낼 때뿐이다. 존재 확인 전에 있으면 건너뛰고, 확인과 저장 사이에 들어오면 UK 위반으로 트랜잭션 전체가 롤백되고 500이다(사건도 열리지 않음). 개발 전용이라 재시도로 충분하다.
- 최신값 쓰기는 실패해도 예외를 내지 않는다(LLD-0102).

## 7. 인수조건 (Acceptance Criteria)

- [x] E1. 개발용 위급 호출 직후 `getRecentEmergency`가 `detected=true`다 (`DevIncidentHeartTraceTest`)
- [x] E2. 호출 직후 `getHeartGraph`가 `firstEmergency` 140bpm, 이벤트 3개, 위급 이력 1건을 준다 (`DevIncidentHeartTraceTest`)
- [x] E3. 같은 초에 실제 샘플이 있어도 예외 없이 실제 샘플을 그대로 두고, 시험 샘플 시각은 밀리초 경계에서 1마이크로초 떨어져 있다 (`DevIncidentHeartTraceTest`)
- [x] E4. 최신값을 `EMERGENCY` 140bpm, 호출 시각 이후 시각으로 쓰고, 보호자 알림 단계(`notifyEmergency`)는 부르지 않는다 (`DevIncidentHeartTraceTest`)
- [x] E5. 기존 개발용 API 테스트(잠금 순서, 보호자 가족 확인, 예외)가 그대로 통과한다 (`DevIncidentServiceTest`)
- [x] E6. 호출과 같은 밀리초 이후의 실제 정상 측정이 최신값에 있어도 시험 시각을 그 1밀리초 뒤로 미뤄 `/status`가 `EMERGENCY` 140bpm이다 (`DevIncidentHeartTraceTest`, 최신값 쓰기 규칙은 대역)
- [x] `./gradlew :backend:widyu-api:test :backend:widyu-domain:test`가 통과한다(api 2366개, 건너뜀 67개, domain 74개, 실패 0).

## 8. 영향 범위 / 마이그레이션

- 운영 코드 경로: `HeartRateEmergencyRepository`에 조회 메서드 하나가 늘 뿐 운영 경로는 이 메서드를 쓰지 않는다.
- 데이터: local, dev DB에 시험 심박 행이 쌓인다. 관리자 대시보드의 위급 건수(`AdminDashboardService`, `AdminMemberService`)와 시니어 위급 이력에 그대로 잡힌다.
- **한계: 개발 데이터 표식이 없다.** 기존 칸 중 `accuracy`는 워치 정확도 값, `batch_id`는 S3 원문 배치(26자 ULID)를 가리켜 표식으로 쓰면 의미가 어긋난다. `heart_rate_emergency.location`은 앱에 주소로 보일 수 있다. 새 칸은 만들지 않았다. 개발 데이터를 골라내야 하면 같은 시니어의 사건 `opened_at_ms`와 140bpm 3연속 샘플로 추정할 수밖에 없다.
- 같은 이유로 실제 측정이 진행 중인 시니어에게 호출하면 그 시니어의 그래프에 시험값이 섞인다. 실제 샘플 저장은 막지 않는다(4절).
- **남는 위험: 단건 경로의 마이크로초 일치.** 단건 경로(웹소켓 `/app/heart-rate/send-single`)는 앱이 보낸 `measuredAt`을 그대로 쓰므로, 앱이 마이크로초까지 시험 시각과 똑같은 값을 보내면 그 실제 샘플은 재전송으로 보고 건너뛰어진다. 3초 구간의 특정 마이크로초 세 값과 같아야 하고, 단건 경로는 배치 v2로 옮겨 가는 중이며(트래픽 0 확인 대상, LLD-0126), local, dev 프로필에서만 생긴다. 개발용 API 대상을 실제 측정이 없는 시니어로 제한하는 방법은 실제 보호자 앱과 가족으로 시험하려는 이 API의 목적과 맞지 않아 택하지 않았다.
- 기기 시계가 앞서 미래 시각의 실제 측정이 최신값에 있으면 시험 시각도 그 뒤(미래)가 된다. 그 시각이 지날 때까지 `/status`는 기존 신선도 규칙(미래 시각은 신선하지 않음)대로 `UNKNOWN`이고, 최근 위급 조회와 그래프는 바로 위급이다.
- 최신값 조회와 쓰기 사이에 더 늦은 실제 측정이 들어오면 최신값은 그 실제 측정이다. 늦은 측정 우선이라는 기존 규칙 그대로다.
- **Codex 4차 지적 두 건은 맞지만 고치지 않고 받아들였다(2026-11-30 사용자 결정: 이후 새 지적은 판단과 근거를 남기고 수용).**
  - 기기 시계가 크게 앞선 경우: 최신값이 10분 미래면 시험 시각도 10분 미래가 돼 호출 직후 `/status`는 `UNKNOWN`이고 `/emergency/recent`는 호출 뒤 약 25분 동안 위급이다. 맞는 지적이다. 다만 그 시니어의 실제 측정도 같은 이유로 `/status`에서 `UNKNOWN`이라 개발용 API만의 문제가 아니고, 시험 시각을 서버 시각으로 두면 3차 지적(위급 기록은 있는데 `/status`는 정상)이 되살아난다. 기기 시계 오차가 큰 시니어로 시험하지 않는 것으로 충분하다고 본다. E6 테스트가 미래 시각이 지날 때까지 기다리는 것도 이 때문이다.
  - 같은 시니어에게 같은 밀리초에 두 번 호출한 경우: 시험 시각을 회원 잠금 전에 정하므로 두 요청이 같은 시각을 고를 수 있고, 뒤 요청은 샘플과 위급 기록을 건너뛴 채 새 사건만 연다. 위급 이력은 두 번이 아니라 한 번 는다. 맞는 지적이지만 두 호출 모두 성공하고 화면은 위급으로 보이며 데이터가 깨지지 않는다. 사람이 누르는 개발용 API라 같은 밀리초 두 번 호출은 드물다.

## 9. 미결정 사항 (Open Questions)

- 없음

## 10. 참고

- `incident/application/DevIncidentService.java`
- `heart/application/HeartRatePersistenceService.java`(`saveMeasurement`, `updateLatestResult`, `notifyEmergency`)
- `heart/application/HeartRateService.java`(`getRecentEmergency`, `getHeartGraph`, `findActiveCycle`)
