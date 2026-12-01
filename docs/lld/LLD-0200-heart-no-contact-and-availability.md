# LLD-0200: 심박의 「피부에 안 닿음」과 「측정 가능 상태 변화」를 받아 남긴다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1202 |
| 관련 ADR | ADR-0031(심박 배치 저장 우선), ADR-0042(활동 상태와 본인 기준) |
| 선행 LLD | [LLD-0047](LLD-0047-heart-rate-batch-v2.md), [LLD-0126](LLD-0126-heart-wear-gate.md), [LLD-0108](LLD-0108-admin-sensor-window-export.md) |
| 작성자 | Claude |
| 작성일 | 2026-11-30 |

## 1. 목적 / 배경

심박 자료에서 「피부에 안 닿아 못 잰 시간」과 「전송이 빠진 시간」을 서버 자료로 구분하지 못한다.

1. 워치 Health Services는 표본마다 정확도를 주며 그중 `NO_CONTACT`가 있다. 서버 검사는 `HIGH`, `MEDIUM`, `LOW`, `UNRELIABLE`, `UNKNOWN`만 받아, `NO_CONTACT` 표본이 하나라도 있으면 묶음 전체를 `SENSOR_SAMPLE_INVALID`로 거절한다. 같은 묶음의 정상 표본도 함께 사라진다.
2. 심박을 못 잡는 동안 워치는 표본을 보내지 않는다. 워치는 운동 세션 콜백 `onAvailabilityChanged`로 측정 가능 상태를 받지만 서버로 보낼 자리가 없다.

서버를 먼저 배포하고 워치 앱이 나중에 보낸다. 지금 앱이 보내는 묶음은 그대로 처리해야 한다.

## 2. 범위

### In scope
- 변경 모듈: widyu-api
- 심박 묶음 검사: 정확도 `NO_CONTACT` 허용, 이 정확도일 때 `bpm == 0` 허용
- `NO_CONTACT` 표본은 S3 원문과 인덱스 행에만 남기고 `heart_rate_event`, AI 판정, 위급, 최신 심박에 넣지 않는다
- 심박 묶음의 선택 필드 `availability`(측정 가능 상태 변화 목록) 검사
- 시간대 센서 내보내기에 `hr_availability.csv` 추가

### Out of scope
- 워치 앱 변경(정확도 `NO_CONTACT` 싣기, `availability` 싣기). 앱 담당 몫이며 계약 문서는 저장소 밖에 둔다
- 표본 없이 `availability`만 있는 묶음 수신. 지금처럼 표본 1건 이상이어야 한다(9절)
- `NO_CONTACT`가 섞인 묶음의 나머지 표본까지 착용 불확실로 보는 정책(9절)
- `availability`를 별도 테이블에 행으로 저장. 원문(S3)이 저장 원본이고 내보내기가 원문에서 펼친다(4절)
- 빠진 묶음 번호 대조(`seq_gaps.csv`, LLD-0166)에 측정 가능 상태를 섞는 일
- 이미 있는 `UNRELIABLE`·`bpm 0` 표본이 최신 심박과 그래프에 들어가는 문제

## 3. 인터페이스 / API

엔드포인트는 그대로다(`POST /api/v1/sensor/batches`, `/app/sensor/batches/send`, `stream: "hr"`).

```json
{ "v": 2, "stream": "hr", "batch_id": "…", "…": "…",
  "samples": [
    { "bpm": 71, "ts_ms": 1760000000123, "accuracy": "HIGH" },
    { "bpm": 0,  "ts_ms": 1760000001120, "accuracy": "NO_CONTACT" }
  ],
  "availability": [
    { "ts_ms": 1760000000900, "state": "UNAVAILABLE_DEVICE_OFF_BODY" }
  ],
  "on_body": true }
```

| 필드 | 타입 | 필수 | 규칙 |
| --- | --- | --- | --- |
| `samples[].accuracy` | string | O | `HIGH` \| `MEDIUM` \| `LOW` \| `UNRELIABLE` \| `UNKNOWN` \| **`NO_CONTACT`** |
| `bpm == 0` | | | `accuracy`가 `UNRELIABLE` 또는 **`NO_CONTACT`**일 때만 |
| `availability` | array | X | 없거나 null이면 지금과 같다. 0~60개 |
| `availability[].ts_ms` | long | O | 상태가 바뀐 벽시계 epoch ms. 0 이상. 표본 시각 범위 밖이어도 된다. 순서는 검사하지 않는다 |
| `availability[].state` | string | O | 대문자와 `_` 1~40자(`^[A-Z][A-Z_]{0,39}$`). 기대값은 `AVAILABLE`, `ACQUIRING`, `UNAVAILABLE`, `UNAVAILABLE_DEVICE_OFF_BODY`, `UNKNOWN`이며 그 밖의 대문자 값도 받는다 |

`state`를 값 집합으로 좁히지 않는 이유: Health Services가 값을 더하면 진단용 필드 하나 때문에 묶음 전체가 거절된다. 이번 이슈 1이 바로 그 문제다.

`availability` 위반은 `SENSOR_BATCH_INVALID`(400)다. 표본이 아니라 묶음 메타이기 때문이다. 타입이 틀려 본문을 읽지 못하면(`ts_ms`가 문자열, 항목이 객체가 아님 등) 다른 필드와 같이 `SENSOR_PAYLOAD_INVALID`다(LLD-0047 5절 1단계). 숫자 변환은 `samples[].ts_ms`와 같은 Jackson 기본 규칙을 따른다.

시간대 센서 내보내기(`GET /api/v1/admin/members/{memberId}/sensor-exports`)의 zip에 `hr_availability.csv`가 더해진다.

```
phase,ts_kst,ts_ms,device_id,batch_id,state
during,2026-10-30 09:11:00.000,1761783060000,gw-1,h1,UNAVAILABLE_DEVICE_OFF_BODY
```

`hr.csv`는 열이 그대로이며 `NO_CONTACT` 표본도 원문에서 펼쳐 `accuracy` 열에 그대로 나온다. 회차 내보내기의 심박 JSONL은 원문 레코드를 그대로 쓰므로 `availability`와 `NO_CONTACT` 표본이 변경 없이 실린다.

## 4. 데이터 모델

테이블 변경 없음. Flyway 버전 파일 없음.

- `heart_rate_event.accuracy`(VARCHAR(12))는 그대로다. `NO_CONTACT` 표본은 이 테이블에 쓰지 않는다.
- `HeartRateBatchRequest`에 `List<Availability> availability` 필드와 `Availability(Long tsMs, String state)` 레코드를 더한다.
- 저장 원본은 S3 원문이다(ADR-0031 결정 1). 서버는 받은 바이트를 그대로 올리므로 `NO_CONTACT` 표본과 `availability`가 손실 없이 남는다. `sensor_batch.sample_count`는 `NO_CONTACT` 표본을 포함한 원문 표본 수다.

`NO_CONTACT` 표본을 `heart_rate_event`에 쓰지 않는 이유: 이 테이블은 보호자 그래프(최대·최소·이벤트), 상태 조회, 최신 심박, 낙상 판정의 심박 입력(`FallAssessmentService`)이 모두 읽는다. 값 0인 비접촉 표본이 들어가면 그래프 최소가 0이 되고, 홈 카드가 「방금 잰 심박 0」으로 착용 중처럼 보이며, 낙상 판정 입력에 들어간다. 걸러 읽으려면 이 테이블을 읽는 쿼리(그래프 이벤트, 최대·최소, 상태 조회 두 곳, 낙상 입력 등)를 모두 고쳐야 하고 하나를 빠뜨리면 이상 판정에 들어간다. 쓰지 않으면 읽는 쪽은 바뀌지 않는다.

## 5. 처리 흐름

### 5.1 검사(`SensorBatchValidator.validateHeartRate`)

1. 표본마다 `accuracy`가 6개 값 중 하나인지 본다.
2. `bpm == 0`이면 `accuracy`가 `UNRELIABLE` 또는 `NO_CONTACT`여야 한다.
3. `availability`가 있으면 60개 이하, 각 항목이 null이 아니고 `ts_ms >= 0`, `state`가 3절 패턴인지 본다. 위반이면 `SENSOR_BATCH_INVALID`.

검사 실패 시 S3, DB에 아무것도 남지 않는 기존 순서는 그대로다.

### 5.2 저장과 판정(`HeartRateBatchService.storeAndAssess`)

샘플 루프 맨 앞에서 `accuracy == NO_CONTACT`인 표본은 `aiSkipped`만 올리고 다음 표본으로 간다. 그래서 이 표본은:

- `heart_rate_event` 행, AI 호출, `heart.decision` 카운터, 위급 행, 판정 기록 행이 없다.
- 최신 심박(Redis) 갱신 대상이 아니다. 같은 묶음의 다른 표본이 저장되면 그중 마지막 표본으로만 갱신한다.
- 중복 조회(`existsByMemberIdAndMeasuredAt`)도 하지 않는다.

묶음의 판정 보류(`ABSTAIN_INSUFFICIENT_INPUT`) 조건은 그대로다. 저장된 표본 수에 `NO_CONTACT`가 들어가지 않으므로, 표본이 모두 `NO_CONTACT`인 묶음은 판정 보류 행을 남기지 않는다. 그 사실은 원문과 내보내기의 `accuracy`로 확인한다.

### 5.3 착용 판정과의 관계(LLD-0126)

- 착용 게이트는 지금처럼 **묶음 단위**로 `on_body`, `wear_state`만 본다. `NO_CONTACT` 표본은 게이트 입력이 아니다. 표본에 `NO_CONTACT`가 있어도 게이트가 켜지거나 꺼지지 않는다.
- 게이트가 켜진 묶음에서도 `NO_CONTACT` 표본은 5.2대로 저장하지 않는다. 게이트가 착용 불확실로 본 다른 표본은 지금처럼 `UNKNOWN`으로 저장한다.
- 착용 불확실 카운터 `heart.wear_uncertain`은 지금처럼 「착용 불확실이고 저장 1건 이상」일 때 오른다. 표본이 모두 `NO_CONTACT`이면 저장이 0건이라 오르지 않는다.
- ADR-0042의 본인 기준 재계산은 `heart_rate_event`를 입력으로 하므로 `NO_CONTACT`는 자연히 빠진다.
- 「무맥」처럼 값 0을 이상으로 읽는 판정은 서버에 없다. AI는 0을 400으로 거부하며 서버는 원래 0을 AI에 보내지 않는다.

### 5.4 내보내기(`SensorWindowExportService`)

`hr.csv`를 펼치려고 내려받은 원문에서 `availability`도 함께 읽는다. 구간 안 항목을 `hr_availability.csv` 행으로 모아 `hr.csv` 뒤에 쓴다. S3를 두 번 받지 않는다. 원문이 손상된 묶음(표본 손상, 또는 상태 변화 항목에 `ts_ms`나 `state`가 없음)은 지금처럼 요약의 `skipped_batch`에 남고 두 파일 모두에서 빠진다. `summary.csv`에 `rows:hr_availability.csv`가 더해진다.

내보내기는 측정 범위(`measured_at_start_ms`~`measured_at_end_ms`, 표본 기준)가 구간과 겹치는 묶음만 고른다. 상태 변화가 표본보다 한참 앞서 일어나 늦게 온 묶음에 실리면, 그 묶음의 표본이 구간 밖일 때 상태 변화도 빠진다. 앱은 상태가 바뀐 뒤 처음 보내는 묶음에 싣는다.

### 5.5 로그

심박 값, 정확도, 측정 가능 상태는 로그에 남기지 않는다(#639). 기존 배치 수신 로그의 `aiSkipped`에 `NO_CONTACT` 표본 수가 더해질 뿐이다.

## 6. 예외 / 에러 처리

새 ErrorCode 없음.

| 상황 | 결과 |
| --- | --- |
| `accuracy: "NO_CONTACT"`, `bpm: 0` | 통과. 원문, 인덱스 행만 남고 판정 없음 |
| `accuracy`가 6개 값 밖 | `SENSOR_SAMPLE_INVALID`(지금과 같음) |
| `bpm: 0`인데 `HIGH` 등 | `SENSOR_SAMPLE_INVALID`(지금과 같음) |
| `availability` 61개 이상, 항목 null, `ts_ms` 없음·음수, `state` 없음·패턴 밖 | `SENSOR_BATCH_INVALID` |
| `availability` 없음·null·빈 배열 | 통과, 지금과 같음 |

## 7. 인수조건 (Acceptance Criteria)

- [x] 새 값, 새 필드가 없는 묶음은 지금과 같이 저장되고 판정된다(기존 테스트 통과).
- [x] `bpm 0`, `NO_CONTACT` 표본이 섞인 묶음은 `STORED`이고 S3 원문과 인덱스 행이 남는다.
- [x] `NO_CONTACT` 표본은 `heart_rate_event`에 저장되지 않고 AI가 호출되지 않으며, 최신 심박은 같은 묶음의 다른 마지막 표본으로 갱신된다.
- [x] 표본이 모두 `NO_CONTACT`인 묶음은 심박 행, 최신 심박 갱신, 판정 보류 행이 없다.
- [x] `bpm 0`인데 `HIGH`이면 여전히 `SENSOR_SAMPLE_INVALID`다.
- [x] `availability`가 있는 묶음은 `STORED`다. 기대값 밖 대문자 상태도 받는다.
- [x] `availability` 항목의 `state`가 없거나 소문자이거나, `ts_ms`가 없거나, 61개 이상이면 `SENSOR_BATCH_INVALID`이고 S3, DB에 아무것도 남지 않는다.
- [x] 시간대 내보내기 zip에 `hr_availability.csv`가 있고 구간 안 상태 변화가 `phase,ts_kst,ts_ms,device_id,batch_id,state`로 나오며, `summary.csv`에 행 수가 있다.
- [x] `hr.csv`에 `NO_CONTACT` 표본이 `accuracy` 그대로 나온다.

## 8. 영향 범위 / 마이그레이션

- DDL 없음.
- 배포 순서: 서버 먼저. 서버 배포 전에 앱이 `NO_CONTACT`를 보내면 지금처럼 묶음 전체가 거절된다. `availability`는 지금 서버도 모르는 필드로 무시하고 원문에 남기므로 순서와 무관하게 거절되지 않는다.
- 다른 소비자: 시간대 내보내기 zip을 파일 이름 목록으로 검사하는 도구가 있으면 새 파일 `hr_availability.csv`를 알아야 한다.
- 앱 전달 계약은 저장소 밖 개인 문서(`apiDocs/api/sensor/hr-no-contact-availability-spec.md`)에 둔다.

## 9. 미결정 사항 (Open Questions)

1. 표본이 0건이고 `availability`만 있는 묶음을 받을지. 지금은 표본 1건 이상이 필수라, 워치가 오래 벗겨진 채 세션이 끝나면 마지막 상태 변화가 서버에 오지 않을 수 있다. 받으려면 측정 범위, 회차 귀속, 인덱스 행의 기준 시각을 표본이 아닌 상태 변화 시각으로 정해야 한다.
2. `NO_CONTACT` 표본이 섞인 묶음의 나머지 표본을 착용 불확실로 보고 판정에서 뺄지. 헐겁게 찬 상태에서 비접촉과 틀린 저심박이 번갈아 올 수 있다. 지금은 표본 단위로만 빼고 묶음 게이트는 `on_body`, `wear_state`만 본다.

## 10. 참고

- 노션 요청 「워치 심박의 피부에 안 닿음과 심박 못 잡음을 서버에 따로 남기기」(이슈 1-1, 2-2)
- Android Health Services `DataPointAccuracy`(`HeartRateAccuracy.SensorStatus`), `ExerciseUpdateCallback.onAvailabilityChanged`, `DataTypeAvailability`
