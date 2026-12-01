# LLD-0212: IMU 묶음의 기압 축 수신과 내보내기

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1203 |
| 관련 ADR | [ADR-0030 v2](../adr/ADR-0030-raw-sensor-batch-storage.md) |
| 작성자 | Claude |
| 작성일 | 2026-11-30 |

## 1. 목적 / 배경

낙상 때 손목이 갑자기 아래로 떨어지는 높이 변화를 보려면 기압이 필요하다(1 hPa는 약 8 m). 워치는 기압을 초당 10번 정도(안 되면 센서 최소 간격) 재고, 가속도와 같은 묶음 주기로 모아 가속도와 같은 시각 기준으로 서버에 보낼 예정이다. 서버는 그 값을 받아 저장하고 회차 내보내기와 기간 내보내기에 실어야 한다. 지금 앱은 기압을 보내지 않으므로 기압이 없는 묶음은 이전과 똑같이 받아야 한다.

## 2. 범위

### In scope
- 변경 모듈: widyu-api
- IMU 묶음(`imu_watch`, `imu_phone`)에 선택 필드 `baro`를 받는다. 형식 검증만 하고 원문은 지금처럼 S3에 바이트 그대로 저장한다.
- 수집 설정 `GET /api/v1/sensor/config` 응답에 `baroEnabled`, `baroFsHz`를 더한다.
- 묶음의 `baro.fs_hz_requested`가 설정과 다르면 `config_mismatch`로 표시한다(거부하지 않음, LLD-0046과 같은 규칙).
- 기간 내보내기(LLD-0108) `imu.csv`에 기압 행을 더한다.

### Out of scope
- 기압을 낙상 판정에 쓰는 일. AI 쪽 몫이다.
- `sensor_batch`에 기압 칸(`baro_n` 등)을 더하는 일. 지금 이 칸을 읽는 곳이 없고 원문에 값이 남는다. 질의가 필요해지면 Flyway 버전 파일로 더한다.
- 회차 내보내기 `sample_count`에 기압 표본을 더하는 일. 기대 표본 수(`expected-period-ms.imu_watch: 20`)가 가속도 기준이라 섞으면 비율이 틀어진다. 형식서 규칙(`acc.n + gyro.n`)을 유지한다.
- 워치 앱 구현.
- 회차 내보내기의 숫자 정밀도. 회차 내보내기는 원문을 트리로 읽어 다시 쓰므로 소수가 double을 거친다. 다른 소수 필드(`uncertainty_ms`, `smv_g`)와 같은 기존 동작이고, 소수 둘째 자리 hPa는 손실이 없다. 17자리를 넘는 표기는 반올림될 수 있다.

## 3. 인터페이스 / API

### 3.1 선택: 같은 IMU 묶음의 새 축 vs 별도 stream

같은 IMU 묶음에 세 번째 축으로 싣는다. 별도 stream(`baro_watch` 등)은 고르지 않았다.

- 워치가 가속도와 같은 묶음 주기, 같은 시각 기준으로 보낸다. 자이로도 같은 묶음에 오되 시간축이 독립인 선례가 있다(ADR-0030 v2). 기압도 같은 모양(`t0_elapsed_ns`, `dt_ns`)이면 시계 환산·회차 귀속·멱등(`batch_id`)·재전송 계보·버린 구간·빠진 번호 대조를 그대로 탄다.
- 별도 stream이면 기압 10 Hz에 묶음당 수십 바이트인데 메시지 수와 `sensor_batch` 행이 초당 하나씩 늘고, 새 DTO·검증·`seq` 공간·내보내기 기대 주기·빠진 번호 대조 대상까지 새로 정해야 한다.
- 감수한 점: 기압만 보내고 싶어도 가속도가 필수다(지금 IMU 규칙). 기압 표본 수는 `sensor_batch` 행에 없고 원문에만 있다.
- 묶음 측정 범위(`measured_at_start/end_ms`)와 시계 매핑 관측 범위는 지금처럼 가속도와 자이로만 덮는다. 낙상 판정 창 끝, 회차 귀속, 빠진 번호 대조가 이 범위를 쓰므로 보조 센서인 기압이 넓히면 AI 입력과 귀속이 달라진다. 대가로 기간 내보내기(측정 범위로 묶음을 고름)에서 가속도 범위가 여유 구간 밖이고 기압 표본만 안에 걸친 묶음은 `imu.csv`에 기압 행이 빠진다. 기본 여유가 10분이라 요청 구간 자체에는 영향이 없고, 원문은 S3와 회차 내보내기에 그대로 있다.

### 3.2 요청: IMU 묶음의 `baro`

`POST /api/v1/sensor/batches`, WebSocket `/app/sensor/batches/send` 본문에 다음을 더한다.

```json
"baro": {
  "fs_hz_requested": 10,
  "n": 10,
  "t0_elapsed_ns": "993847112340001",
  "dt_ns": [100000000, 100000000, 100000000, 100000000, 100000000, 100000000, 100000000, 100000000, 100000000],
  "hpa": [1013.25, 1013.26, 1013.24, 1013.25, 1013.27, 1013.26, 1013.25, 1013.31, 1013.30, 1013.29]
}
```

| 필드 | 타입 | 규칙 | 위반 시 |
| --- | --- | --- | --- |
| `baro` | object, 선택 | 생략하거나 `null`이면 기압을 재지 않은 묶음 | - |
| `fs_hz_requested` | number | `> 0`. 앱이 요청한 표본율 | 타입 `SENSOR_PAYLOAD_INVALID`, 값 `SENSOR_SAMPLE_INVALID` |
| `n` | int | `1 ≤ n ≤ 1000`. `3.9`를 잘라 받지 않는다 | 타입 `SENSOR_PAYLOAD_INVALID`, 값 `SENSOR_SAMPLE_INVALID` |
| `t0_elapsed_ns` | string | 10진 정수 문자열, 가속도와 같은 부팅 기준 나노초. number면 거절 | number `SENSOR_PAYLOAD_INVALID`, 누락, null, 숫자 아닌 문자열, 범위 밖 `SENSOR_SAMPLE_INVALID`(가속도 축과 같음) |
| `dt_ns` | int[] | 길이 `n-1`, 각 `1 ~ 4294967295`. 마지막 시각과 그 epoch 환산이 64비트를 넘으면 거절 | 타입 `SENSOR_PAYLOAD_INVALID`, 값 `SENSOR_SAMPLE_INVALID` |
| `hpa` | number[] | 길이 `n`, null 금지. 문자열은 `"1013.25"`도 거절(타입 `SENSOR_PAYLOAD_INVALID`). null 원소는 `SENSOR_SAMPLE_INVALID`. 받은 값을 `BigDecimal`로 읽어 기간 내보내기 CSV에 반올림 없이 숫자로 쓴다(`toString`). 실제 기압 범위에서는 평범한 십진수이고, `0.0000001`처럼 물리적으로 없는 값만 `1E-7` 같은 지수 표기가 된다. `toPlainString`은 `1E999999999`를 펼치다 힙을 다 쓰므로 쓰지 않는다. 값 범위는 보지 않는다(이상한 값도 저장, 정책 1.2.1) | `SENSOR_SAMPLE_INVALID` |

- 자이로 보강 묶음(`gyro_backfill: true`)은 자이로만 싣는다. `baro`가 있으면 `SENSOR_BATCH_INVALID`.
- 시각 환산은 가속도와 같다: `anchor_epoch_ms + floor((t0 + 누적 dt - anchor_elapsed_ns) / 1e6)`.

### 3.3 응답: 수집 설정

`GET /api/v1/sensor/config`의 `data`에 두 필드를 더한다. 묶음 주기는 가속도와 같은 `batchSec`다.

```json
{
  "code": "200",
  "message": "수집 설정을 조회했습니다.",
  "data": {
    "collectionMode": "product",
    "gyroMode": "continuous",
    "accFsHz": 50,
    "batchSec": 1,
    "refreshSec": 60,
    "baroEnabled": true,
    "baroFsHz": 10
  }
}
```

(다른 필드는 그대로라 줄였다.)

## 4. 데이터 모델

- 테이블·엔티티 변경 없음. 기압은 S3 원문에만 남는다.
- DTO: `SensorBatchRequest.Baro`(widyu-api `sensor/dto/request`), `SensorConfigResponse`에 `baroEnabled`, `baroFsHz`.
- 설정: `SensorProperties.Config`에 `baroEnabled`, `baroFsHz`. `application-sensor.yml`의 `sensor.config.baro-enabled`(`SENSOR_BARO_ENABLED`, 기본 true), `sensor.config.baro-fs-hz`(`SENSOR_BARO_FS_HZ`, 기본 10).

## 5. 처리 흐름

1. `SensorBatchService.ingestImu`가 지금처럼 DTO로 읽고 `SensorBatchValidator.validate`를 부른다.
2. 검증기가 가속도·자이로 다음에 `baro`를 3.2 규칙으로 본다. 없으면 건너뛴다. DTO 변환이 소수를 자르고 문자열을 숫자로 바꾸므로 타입은 원문 JSON에서 보고, 타입 오류는 기존 계약대로 형식 오류(`SENSOR_4002`)다. 기압은 측정 범위에 들지 않으므로 마지막 표본 시각의 넘침을 따로 본다.
3. 설정 대조에서 `baro.fs_hz_requested`가 `baroFsHz`와 다르면 불일치 필드 목록에 `baro.fs_hz_requested`를 더한다. `baro`가 없으면 대조하지 않는다(지금 앱 묶음이 전부 불일치로 찍히지 않게).
4. S3 업로드, 인덱스 저장, 낙상 훅, 활동 상태 계산은 그대로다. 기압은 쓰지 않는다.
5. 회차 내보내기는 원문에 `_server{}`만 붙여 쓰므로 `streams/imu_watch_<기기>.jsonl` 줄에 `baro`가 그대로 실린다(코드 변경 없음).
6. 기간 내보내기 `imu.csv`는 기압 표본마다 한 줄: `sensor=baro`, `x=hPa 값`, `y`·`z` 빈칸, `unit=hPa`. 열 머리글은 바꾸지 않는다.

트랜잭션 경계는 LLD-0041과 같다(서비스에 `@Transactional` 없음). 로그에 기압 값을 남기지 않는다(정책 1.6.7).

## 6. 예외 / 에러 처리

새 에러 코드 없음. 3.2 표의 기존 코드(`SENSOR_4001` 표본, `SENSOR_4002` 형식, `SENSOR_4003` 묶음)를 쓴다. WebSocket은 지금처럼 `REJECTED` ACK다.

## 7. 인수조건 (Acceptance Criteria)

- [x] `baro`가 없는 묶음은 이전과 같이 저장된다(기존 `SensorBatchServiceTest` 전부 통과).
- [x] 형식이 맞는 `baro`가 있는 묶음은 `STORED`이고 S3에 원문 바이트가 그대로 올라간다.
- [x] `hpa` 길이가 `n`과 다르거나 `dt_ns`에 0이 있으면 `SENSOR_SAMPLE_INVALID`로 거절하고 S3·DB에 아무것도 남지 않는다.
- [x] `t0_elapsed_ns`를 number로 보내면 `SENSOR_PAYLOAD_INVALID`다.
- [x] 자이로 보강 묶음에 `baro`가 있으면 `SENSOR_BATCH_INVALID`다.
- [x] `n`이 소수이거나 `hpa`가 문자열(숫자로 바뀌든 아니든)이면 `SENSOR_PAYLOAD_INVALID`, 기압 마지막 시각이 64비트를 넘으면 `SENSOR_SAMPLE_INVALID`다.
- [x] 기압이 가속도보다 늦게 끝나도 묶음 측정 범위는 가속도 기준이다.
- [x] 기간 내보내기 `imu.csv`의 기압 값은 반올림 없는 숫자이고 음수에도 수식 방지 따옴표가 붙지 않는다.
- [x] `hpa`에 null 원소가 있으면 `SENSOR_SAMPLE_INVALID`다.
- [x] `baro.fs_hz_requested`가 설정과 다르면 저장하고 `config_mismatch=true`, 같으면 false다.
- [x] 수집 설정 응답에 `baroEnabled`, `baroFsHz`가 서버 설정값으로 나온다.
- [x] 회차 내보내기 IMU 줄에 원문 `baro`가 그대로 실린다.
- [x] 기간 내보내기 `imu.csv`에 구간 안 기압 표본이 `baro` 행으로 나온다.
- [x] Swagger(`SensorBatchDocs`, `SensorConfigDocs`)에 기압 필드가 반영된다.
- [x] `./gradlew :backend:widyu-api:test`가 통과한다.

## 8. 영향 범위 / 마이그레이션

- DB 변경 없음.
- 수집 설정 응답에 필드가 늘어난다. 지금 폰 앱은 필요한 필드만 골라 읽으므로 영향이 없다(앱 저장소 `ImuConfig` 대조, 읽기만).
- 새 환경변수 `SENSOR_BARO_ENABLED`, `SENSOR_BARO_FS_HZ`(둘 다 기본값이 있어 배포 설정 변경 불필요).
- 병렬 작업과 겹침: #1205(가속도 묶음 중복·역순 개수)는 `SensorBatchRequest.Axis`, `SensorBatchValidator.validateAxis`, `SensorWindowCsv.batch`를 고친다. 이 작업은 최상위 `baro` 필드, 레코드 끝 `Baro`, 새 메서드 `validateBaro`·`addBaro`, 새 테스트 파일에 두어 같은 줄을 고치지 않는다. 다만 `validate()`의 자이로 검사 바로 아래 한 줄과 `SensorWindowCsvTest` 새 테스트 위치는 가까워 먼저 머지되는 쪽에 맞춰 다시 맞출 수 있다. #1206(후속 설문)은 `SensorProperties.Followup` 생성자를 고쳐 `RunExportFixture`, `SensorConfigFixture`의 이웃 줄과 겹칠 수 있다.

## 9. 미결정 사항 (Open Questions)

- [ ] 기본값 `baroEnabled=true`, `baroFsHz=10`은 노션 요청 문구를 따랐다. 배터리 영향을 보고 기본을 끔으로 둘지는 제품 결정이다(현장 실기기 측정 전).

## 10. 참고

- [LLD-0041 원시 센서 배치](LLD-0041-sensor-batch-ingest.md), [LLD-0046 수집 설정](LLD-0046-sensor-config.md), [LLD-0050 회차 내보내기](LLD-0050-run-export.md), [LLD-0108 기간 내보내기](LLD-0108-admin-sensor-window-export.md)
- 노션 「워치가 기압도 모아 서버로 보내게 하기」 1-3
