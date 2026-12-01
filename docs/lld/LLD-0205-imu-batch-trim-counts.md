# LLD-0205: 워치가 묶음을 만들며 버리거나 바로잡은 가속도 표본 수

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1205 |
| 관련 ADR | ADR-0030(센서 배치 v2 원문 보존) |
| 선행 LLD | [LLD-0041](LLD-0041-sensor-batch-ingest.md)(센서 배치 수신), [LLD-0108](LLD-0108-admin-sensor-window-export.md)(기간 내보내기), [LLD-0166](LLD-0166-sensor-loss-attribution.md)(빠짐 원인 대조), [LLD-0050](LLD-0050-run-export.md)(회차 내보내기) |
| 작성자 | Claude |
| 작성일 | 2026-11-30 |

## 1. 목적 / 배경

11/25 워치 앱 버전 1000008 기록(3시간 12분)에서 가속도 묶음 5,891개 중 2,006개(34%)가 표본 1개짜리였고, 그중 94%는 옆 묶음에 이미 있는 표본이었다. 같은 시각 겹침 2,260개, 묶음 경계마다 0.2~1.4초 빈틈, 도착률 92.9%였다. 워치 묶음기(`ImuBatcher.add`)는 시각이 같거나 이른 표본이 오면 묶음을 닫고 그 표본을 다음 묶음 첫 값으로 넣는다. 서버 검증은 묶음 안 간격이 0이거나 음수면 묶음을 통째로 거절한다(`SensorBatchValidator.validateAxis`, `SENSOR_SAMPLE_INVALID`).

워치 앱은 묶음 안에서 정렬하고, 같은 시각 중복을 버리고, 마지막으로 보낸 시각보다 이르거나 같은 표본을 버리기로 했다(앱 몫). 그러면 앱이 버린 표본은 서버에 오지 않는다. 앱이 묶음마다 버리거나 바로잡은 개수를 실어 보내고 서버가 남기면, 기대 표본 수와 받은 표본 수의 차이 중 「앱이 중복이라 버린 몫」을 빼고 「정말 빠진 몫」을 셀 수 있다.

## 2. 범위

### In scope
- 변경 모듈: widyu-api, widyu-domain, Flyway 버전 파일
- 축 객체(`acc`, `gyro`)의 선택 필드 셋: `dup_dropped`, `reordered`, `stale_dropped`(3절)
- `sensor_batch`에 가속도 몫 세 칸 `acc_dup_dropped`, `acc_reordered`, `acc_stale_dropped`
- 기간 내보내기 `sensor_batches.csv` 끝에 세 열

### Out of scope
- **정렬, 중복 제거, 마지막 보낸 시각 기억, 센서 칩 비우기(flush), 칩 모음 시간 설정, 앱 로그.** 워치 앱 몫이다
- **자이로 몫의 인덱스 칸.** 자이로는 실서비스에서 충격 뒤에만 모으고(`gyro_mode=trigger`) 11/25 문제도 가속도에서 나왔다. 앱이 `gyro`에 같은 필드를 실어 보내면 검증하고 원문(S3, 회차 내보내기)에는 남지만 인덱스 칸은 만들지 않는다. 연속 자이로 분석이 필요해지면 같은 방식으로 세 칸을 더한다
- **서버 쪽 묶음 경계 중복 제거.** 5.2절 판단 참고
- **기존 행 백필.** 이 변경 전 묶음과 필드를 싣지 않은 앱의 묶음은 세 칸이 NULL이다. 0으로 채우지 않는다(「버린 것이 없다」와 「앱이 세지 않았다」를 가르기 위해)
- 서버가 원문 표본 배열을 고치거나 정렬하는 일. 원문 바이트 보존이 우선이다(ADR-0030)

## 3. 인터페이스 / API

엔드포인트는 그대로다. REST `POST /api/v1/sensor/batches`와 WebSocket `/app/sensor/batches/send`가 같은 `SensorBatchService.ingest`를 타므로 두 경로 모두 적용된다.

축 객체에 선택 필드 셋을 더한다. 생략, `null` 모두 허용한다(지금 앱 하위 호환).

```json
"acc": {
  "fs_hz_requested": 50,
  "n": 3,
  "t0_elapsed_ns": "993847112340001",
  "dt_ns": [19998417, 20003005],
  "mg": [[20, -980, 110], [22, -979, 108], [21, -981, 109]],
  "dup_dropped": 1,
  "reordered": 0,
  "stale_dropped": 2
}
```

| 필드 | 타입 | 뜻 |
| --- | --- | --- |
| `dup_dropped` | 정수 ≥ 0, 선택 | 이 묶음을 만드는 동안 **이 묶음에 이미 있는 표본과 시각이 같아** 버린 표본 수 |
| `reordered` | 정수 ≥ 0, 선택 | 이 묶음에 실린 표본 중 **도착 순서에서 바로 앞 표본보다 시각이 일러** 정렬로 자리를 옮긴 표본 수. 버린 수가 아니다 |
| `stale_dropped` | 정수 ≥ 0, 선택 | 이 묶음을 만드는 동안 **같은 축에서 마지막으로 보낸 표본 시각보다 이르거나 같아** 버린 표본 수 |

- 단위는 표본 개수다. 「이 묶음을 만드는 동안」은 앞 묶음을 닫은 뒤부터 이 묶음을 닫을 때까지다.
- 한 표본은 한 칸에만 센다. 앱은 `stale_dropped`를 먼저 판정하고 남은 표본에서 `dup_dropped`를 판정한다.
- 시각은 센서 표본의 경과 시각(`elapsedRealtimeNanos` 기준, `t0_elapsed_ns`와 같은 시간축)이다.
- 음수면 묶음을 `SENSOR_BATCH_INVALID`로 거절한다. 형 변환은 `n`, `watch_battery_pct` 같은 기존 정수 필드와 같은 Jackson 기본 규칙이다(숫자로 읽을 수 없는 문자열은 `SENSOR_PAYLOAD_INVALID`). 앱은 JSON 정수로 보낸다.
- 응답 형식은 바뀌지 않는다.

앱 전달용 요약은 저장소 밖 `apiDocs/api/sensor/imu-batch-trim-counts-contract.md`에 둔다.

## 4. 데이터 모델

`sensor_batch`(widyu-domain `SensorBatch`)에 세 칸을 더한다.

| 컬럼 | 타입 | 값 |
| --- | --- | --- |
| `acc_dup_dropped` | INT NULL | 요청 `acc.dup_dropped`. 없으면 NULL |
| `acc_reordered` | INT NULL | 요청 `acc.reordered`. 없으면 NULL |
| `acc_stale_dropped` | INT NULL | 요청 `acc.stale_dropped`. 없으면 NULL |

- Flyway: `db/migration/V15__sensor_batch_acc_trim_counts.sql`. 기존 행은 NULL이다.
- 요청 DTO: `SensorBatchRequest.Axis`에 `dupDropped`, `reordered`, `staleDropped`(Integer) 세 성분.
- 심박 묶음, 자이로 보강 묶음(`acc` 없음)은 세 칸이 NULL이다.

## 5. 처리 흐름

### 5.1 수신

1. 컨트롤러(REST, WS)가 원문 바이트를 `SensorBatchService.ingest`에 넘긴다(기존).
2. `SensorBatchValidator.validateAxis`가 축마다 세 값이 있으면 0 이상인지 본다. 음수면 `SENSOR_BATCH_INVALID`로 거절하고 거절 기록이 남는다(LLD-0128 기존 흐름).
3. `toEntity`가 `acc`가 있을 때 세 값을 그대로 인덱스 행에 옮긴다.
4. S3 원문에는 앱이 보낸 필드가 바이트 그대로 남는다(기존).

트랜잭션 경계, 멱등, 회차 귀속은 바뀌지 않는다.

### 5.2 이미 저장된 묶음끼리의 경계 중복: 서버가 할 일 판단

현재 서버 동작(코드 확인):

| 자리 | 묶음 경계 중복(앞 묶음 끝 = 다음 묶음 첫 값)을 어떻게 다루나 |
| --- | --- |
| 수신 검증 | 묶음 **안**만 본다. 묶음끼리는 대조하지 않으므로 경계 중복 표본도 각자 저장된다 |
| 인덱스 행, S3 원문 | 묶음마다 원문 그대로. 중복을 지우지 않는다 |
| 낙상 판정 입력(`FallAssessmentService.axis`) | 창 안 묶음들의 표본을 환산 시각으로 정렬해 이어 붙인다. 같은 시각을 지우지 않아 `dt_ms` 0이 생길 수 있다. 중복 처리는 AI 쪽에 맡겨져 있고 서버에서는 AI 코드를 확인하지 못했다 |
| 활동 상태(`ActivityStateService`) | 5초 구간마다 크기 합계와 표본 수를 더한다. 경계 중복 표본은 두 번 더해진다. 표본 수도 같이 늘어 평균 크기의 치우침은 작다 |
| 기간 내보내기 `imu_*.csv`, 회차 내보내기 | 원문 표본을 그대로 싣는다. 같은 시각 행이 두 번 나온다 |

판단: **이번에 서버 쪽 중복 제거를 더하지 않는다.**

- 원인은 앱 묶음기이고 앱이 `stale_dropped`로 경계 중복을 보내기 전에 버린다. 고친 앱부터는 경계 중복이 서버에 오지 않는다.
- 서버가 수신 때 묶음끼리 대조하려면 같은 기기, 세션의 직전 묶음 마지막 시각을 알아야 한다. 묶음은 늦게, 역순으로, 재전송으로 오므로(LLD-0128, LLD-0166) 「직전」이 확정되지 않고, 묶음마다 조회가 하나 는다. 원문은 고치지 않으니 결국 판정 입력, 활동 상태, 내보내기 각각에서 따로 걸러야 한다.
- 이미 쌓인 11/25 이전 자료는 내보내기 원문의 `(device_id, 표본 환산 시각)`으로 분석 쪽에서 걸러 셀 수 있다. 세 칸이 NULL인 묶음은 「앱이 세지 않았다」로 본다.
- 고친 앱 배포 뒤에도 경계 중복이 보이면(세 칸이 있는데도 같은 시각 행이 남으면) 낙상 판정 입력의 같은 시각 제거부터 검토한다. 그때 별도 이슈로 연다.

### 5.3 내보내기

- 기간 내보내기(LLD-0108) `sensor_batches.csv`: 마지막 열 `ingest_channel` 뒤에 `acc_dup_dropped`, `acc_reordered`, `acc_stale_dropped`. 값이 없으면 빈 칸이다.
- 회차 내보내기(LLD-0050) `streams/imu_watch_<기기>.jsonl`: 원문을 그대로 싣고 `_server{}` 봉투만 붙이므로 `acc.dup_dropped` 등이 앱이 보낸 그대로 나온다. 서버 코드 변경은 없다. 형식서(`EXPORT_FORMAT.md`)는 「모르는 필드는 원문 그대로」라 고치지 않는다.

## 6. 예외 / 에러 처리

| 조건 | 결과 |
| --- | --- |
| 세 필드 중 하나라도 음수(가속도, 자이로 모두) | `SENSOR_BATCH_INVALID`, 거절 기록 남음 |
| 숫자로 읽을 수 없는 값(예: `"abc"`) | 기존 정수 필드와 같이 `SENSOR_PAYLOAD_INVALID` |
| 필드 없음, `null` | 정상 저장, 칸은 NULL |

새 에러 코드는 없다. 음수를 저장 대신 거절하는 이유: 개수 계산이 틀린 앱을 조용히 받아들이면 빠짐 집계가 틀어진다. 기존 `watch_battery_pct` 범위 밖 값과 같은 처리다.

## 7. 인수조건 (Acceptance Criteria)

- [x] `acc`에 세 필드를 실은 묶음을 저장하면 인덱스 행 세 칸에 같은 값이 남는다
- [x] 세 필드가 없는 묶음은 세 칸이 NULL이다(0이 아니다)
- [x] 세 필드 중 하나가 음수면 `SENSOR_BATCH_INVALID`로 거절하고 S3에 올리지 않는다
- [x] 기간 내보내기 `sensor_batches.csv` 머리글 끝에 세 열이 있고 묶음 값이 실린다
- [x] Swagger 설명에 세 필드가 반영된다
- [x] 기존 센서 수신, 내보내기 테스트가 통과한다
- [x] `FlywayMigrationMySqlTest`로 V15가 일회용 MySQL에 적용된다(로컬 Docker)

## 8. 영향 범위 / 마이그레이션

- DB: `V15__sensor_batch_acc_trim_counts.sql`(NULL 허용 INT 세 칸 추가, 기존 행 영향 없음). V11(#1162), V12(#1203), V13(#1206), V14(#1204)가 먼저 예약되어 V15를 쓴다. 앞 번호가 머지되지 않은 채 이 PR이 먼저 머지되면, 늦게 머지되는 쪽은 V15보다 큰 번호로 바꿔야 한다. Flyway는 순서 밖 적용을 허용하지 않는다.
- 앱: 필드를 보내지 않는 지금 앱은 그대로 동작한다. 앱이 필드를 보내기 시작하면 바로 저장된다.
- 함께 바뀌는 파일 중 `SensorBatchRequest`, `SensorBatchValidator`, `SensorWindowCsv`, `SensorBatchDocs`는 기압 센서 작업(#1203)도 고친다. 이 변경은 `Axis` 성분, `validateAxis` 끝, `BATCH_HEADER`/`batch()` 끝, 설명 문단 하나로 좁혔다.

## 9. 미결정 사항 (Open Questions)

없음. 필드 이름과 뜻(3절)은 앱 담당과 맞출 계약이며, 앱이 다른 이름을 원하면 이 문서와 DTO를 함께 고친다.

## 10. 참고

- 앱 묶음기: 위듀 앱 `android/wear/.../data/util/ImuBatcher.kt`(읽기만)
- 노션 「워치 가속도가 겹치거나 빠지지 않게 묶음 정렬, 센서 칩 비우기 넣기」 1-2, 1-3
