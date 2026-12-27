# LLD-0220: 워치와 폰 원값을 회원별로 모아 새 심박 판정 서버(ver3)에 보낸다(기록만)

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1263 |
| 관련 ADR | [ADR-0045](../adr/ADR-0045-stop-location-raw-storage.md)(위치 원본 저장 중단), [ADR-0042](../adr/ADR-0042-heart-activity-state-and-personal-baseline.md) |
| 선행 LLD | [LLD-0041](LLD-0041-sensor-batch-ingest.md) 4.3(시각 환산), [LLD-0047](LLD-0047-heart-rate-batch-v2.md)(심박 묶음), [LLD-0138](LLD-0138-heart-activity-state.md)(활동 상태), [LLD-0200](LLD-0200-heart-no-contact-and-availability.md)(`NO_CONTACT`), [LLD-0208](LLD-0208-heart-personal-baseline-store.md)(본인 기준 서버 저장), [LLD-0143](LLD-0143-stop-location-raw-storage.md) |
| 작성자 | Claude |
| 작성일 | 2026-12-12 |

## 1. 목적 / 배경

새 심박 판정 서버(WIDYU-ai `HearRate_ver3`, 「0단계」)는 활동 상태, 회복 중, 이동 중, 본인 기준을 스스로 계산한다. 그 대신 워치 가속, 심박(피부 닿음 포함), 착용, 폰 위치 속도를 원값 묶음으로 `POST /api/stage0/ingest`에 받아야 한다. 지금 서버는 심박 한 건과 활동 상태만 ver2 `/api/hr`로 보내므로 ver3는 한 번도 불리지 않는다.

이 LLD는 서버가 이미 받는 원값을 수신 순간 회원별 메모리 버퍼에 넣고, 전용 송신 스레드가 회원 단위로 ver3에 보내는 경로를 만든다. 처음에는 ver3 응답을 사건이나 알림에 잇지 않고 보내기만 한다. ver3는 판정 기록을 자기 볼륨의 CSV에 남긴다. ver2 `/api/hr` 알림 경로는 바꾸지 않는다.

### ver3 계약에서 설계를 정한 사실

AI 저장소 `HearRate_ver3/app.py`, `stage0_engine.py`, `README.md`(2026-12-12 기준, 규칙판 `stage0-20261211`)에서 확인했다.

- 시각은 UTC 초(소수)다. 요청은 `member_id`, `until`, `fs_nominal`, `local_offset_s`, `acc[[t,x,y,z]]`(g), `hr[[t,bpm,contact(,accuracy)]]`, `worn[[t,worn]]`, `gps[[t,speed_mps,acc_m]]`이다. `steps`는 설정 `[STEPS] SOURCE = acc`(기본)라 쓰지 않는다.
- `until`은 「이 시각 앞(t < until)까지의 값을 모두 보냈다」는 약속이다. 판정기는 **스트림마다** 마지막으로 받은 시각을 기억하고, 그보다 이르거나 `until`보다 이른 표본을 버려 `dropped`로 센다(`add_acc`, `add_hr`, `add_worn`, `add_gps`의 `ti < self.*_last or ti < self.until`). 같은 시각 가속은 처음 하나만 남긴다(`acc_dup`).
- 입력 검사(`_parse`)는 요청 전체를 먼저 본다. 하나라도 어긋나면 400이고 그 요청은 하나도 반영하지 않는다. 시각은 숫자이고 `STAGE0_MIN_T`(기본 1577836800, 2020-01-01) 이상, AI 서버 시계 + `STAGE0_MAX_FUTURE_S`(기본 600초) 이하다. `contact`, `worn`은 0, 1, true, false만 받는다. 가속, bpm, 속도, 정확도는 숫자 또는 null(null은 빈 값으로 버림)이다. 심박 넷째 칸 `accuracy`는 40자 이하 문자열 또는 null이다.
- 착용: `worn` 행이 하나도 없으면 늘 착용으로 본다(`_worn_at` 기본값 `True`). 착용 아님인 시각의 유효 심박은 ①고정 안전선과 ②본인 기준 판정에 들어가지 않고(`_valid_sample` 호출 조건), ⑤신호 없음도 착용일 때만 센다.
- 심박: `bpm`이 유한하고 0보다 크며 `contact`가 1이면 유효 심박이다. `contact` 0은 「피부에 안 닿음」이라 ⑤에서 뺀다. `contact` 1인데 유효 심박이 2분 없으면 ⑤로 센다.
- 위치: 정확도 50m 이하이고 속도가 있는 점만 이동 중 판정에 쓴다(`[TRANSIT] MAX_ACCURACY_M`).
- 처리는 전역 잠금 하나(`with LOCK:`) 안에서 회원 한 명씩 한다. 서버가 동시에 여러 요청을 보내도 AI 안에서 줄을 선다.
- 400 응답의 `reason`에는 어긋난 값이 그대로 들어간다(`받은 값 ...`).

## 2. 범위

### In scope
- 변경 모듈: widyu-api
- 회원별 메모리 버퍼 `Stage0SampleBuffer`와 전용 송신 스레드 `Stage0Sender`(`com.widyu.heart.application`)
- 표본을 넣는 자리 세 곳: `SensorBatchService.ingestImu`(워치 가속, 착용), `HeartRateBatchIngest.ingest`(심박, 착용), `LocationIngestService`의 시니어 확인 뒤 두 곳(위치 시각, 속도, 정확도)
- 설정 `ai.stage0.*`(`application-ai.yml`, 새 record `Stage0Properties`). 별도 켜고 끄는 스위치는 두지 않고 ver3 주소가 있을 때만 동작한다(기본 빈 값)
- 지표 `heart.stage0.*`

### Out of scope
- ver3 응답(`alert`, `events`)을 사건, 판정 기록(`decision_record`), 보호자 알림에 잇는 일. 기록만 하는 단계다(사용자 결정 2).
- ver2 `/api/hr` 경로와 `HeartRateAnomalyDetector` 변경(#1266 담당). 이 LLD는 지표 분류 방식만 따른다.
- `docker-compose*.yml` 변경, ver3 컨테이너와 볼륨 추가(#1265 담당). 8.2절에 넘길 환경변수만 적는다.
- `application-sensor.yml` 변경(다른 이슈가 고친다).
- 단건 심박 경로(`/app/heart-rate/send-single`, REST 단건). 착용 정보가 없고 LLD-0126이 단건 트래픽 0을 전제로 한다.
- 폰 IMU(`imu_phone`), 자이로, 기압, 걸음 누적, `device_event`. ver3가 쓰지 않거나(자이로, 기압, 걸음) 착용 원천이 미결정이다(9절 1번).
- 버퍼의 영속화, 다중 인스턴스 지원, ver3 `POST /api/stage0/close` 호출, 탈퇴 때 AI 볼륨 정리(9절 5번).
- 본인 기준(LLD-0208) 변경. 관계는 8.3절에 적는다.

## 3. 인터페이스 / API

외부 API 변경 없음. 새로 생기는 것은 서버 → ver3 내부 호출 `POST {AI_STAGE0_URL}/api/stage0/ingest`다. **ver3 주소(`ai.stage0.url`)가 비어 있으면 버퍼에 아무것도 넣지 않고 송신 스레드를 만들지 않는다.**

### 3.1 요청

```json
{
  "member_id": "1023",
  "until": 1796000000.0,
  "fs_nominal": 50.0,
  "local_offset_s": 32400,
  "acc":  [[1795999985.012345, 0.012, -0.998, 0.031], [1795999985.032345, 0.010, -1.001, 0.029]],
  "hr":   [[1795999986.0, 72, 1, "HIGH"], [1795999987.0, 0, 0, "NO_CONTACT"], [1795999988.0, 0, 1, "UNRELIABLE"]],
  "worn": [[1795999985.0, 1]],
  "gps":  [[1795999990.5, 1.2, 8.0]]
}
```

| 필드 | 값 | 출처와 변환 |
| --- | --- | --- |
| `member_id` | 문자열 | 회원 ID(`Long.toString`) |
| `until` | number | 이번 송신의 기준 시각(5.3절). 늘 싣는다 |
| `fs_nominal` | number | `SensorProperties.config().accFsHz()`(기본 50). 매 요청 싣는다. ver3는 처음 값만 쓰고 다르면 `fs_nominal_differs` 경고만 낸다 |
| `local_offset_s` | 32400 | 상수. 회원 시간대 칸이 없고 서버는 심박 시각을 `Asia/Seoul`로 환산한다(`HeartRateAnomalyDetector.HEART_RATE_ZONE`). 한국 표준시는 일광 절약 시간이 없다 |
| `acc` | `[t, x, y, z]` | `imu_watch` 묶음의 `acc.mg` 각 축 ÷ 1000(g). `t`는 4.2절 |
| `hr` | `[t, bpm, contact, accuracy]` | 심박 묶음 표본. `t = ts_ms / 1000`. `contact`, `bpm`은 4.3절 |
| `worn` | `[t, worn]` | 워치 묶음(`imu_watch`, `hr`)마다 한 행(값이 정해지지 않으면 없음). 4.4절 |
| `gps` | `[t, speed_mps, acc_m]` | v2 위치의 `ts_ms / 1000`, `speed_mps`, `accuracy_m`. 좌표는 싣지 않는다. 4.5절 |

빈 스트림은 빈 배열이다. 행은 스트림마다 시각 오름차순이고 같은 시각은 하나다.

### 3.2 응답에서 쓰는 것

| 필드 | 쓰는 곳 |
| --- | --- |
| HTTP 상태와 본문 | 200이고 본문이 ver3 수집 응답(`processed_until` 키가 있는 JSON 객체)이면 보낸 표본을 지운다. 400이면 거절된 표본만 버리고 센다. 그 밖(수집 응답이 아닌 200 본문, 202 같은 다른 2xx, 5xx, 연결 실패, 시간 초과)은 남겨 다음 주기에 다시 보낸다(5.4절) |
| `dropped_now` | `heart.stage0.ai.dropped` 카운터에 더한다. 서버 재시작과 조용한 회원 항목 정리 직후를 빼면 0이어야 정상이다(5.3절) |
| `warnings[].code` | `heart.stage0.ai.warnings{code}` 카운터 |

`alert`, `level`, `reason`, `events`, `judged_until`은 읽지 않는다. 판정 결과는 ver3 볼륨의 CSV(`alerts.csv` 등)에 남는다. 응답 본문은 어떤 로그에도 남기지 않는다.

### 3.3 설정(`application-ai.yml`)

| 키 | 환경변수 | 기본 | 뜻 |
| --- | --- | --- | --- |
| `ai.stage0.url` | `AI_STAGE0_URL` | 빈 값 | ver3 주소. 비어 있으면 버퍼에 넣지 않고 보내지 않는다 |
| `ai.stage0.wait-time` | `AI_STAGE0_WAIT` | `60s` | 늦게 오는 묶음을 기다리는 시간. `until = 지금 − wait` |
| `ai.stage0.interval` | `AI_STAGE0_INTERVAL` | `5s` | 송신 주기(앞 주기가 끝난 뒤 이만큼 쉬고 다시 돈다) |

키 이름이 `wait`가 아니라 `wait-time`인 이유: Java record 칸 이름 `wait`는 `Object.wait()`와 겹쳐 컴파일되지 않는다. 환경변수 이름은 `AI_STAGE0_WAIT` 그대로다.

켜고 끄는 스위치를 따로 두지 않는다(사용자 결정). 주소가 곧 동작 조건이다. ver3는 ver2와 다른 컨테이너라 주소를 따로 받아야 하고(사용자 결정 3), 로컬과 테스트, ver3 컨테이너를 아직 띄우지 않은 서버에는 보낼 곳이 없으므로 기본값을 비워 둔다.

`wait` 60초의 근거(2026-12-21, #1293): 15초로 돌린 개발 서버에서 늦게 와 버린 표본(`heart.stage0.samples{result=late}`)이 7~13%였다(AI 담당 관찰). 기록만 하는 단계라 판정이 45초 늦어지는 것보다 표본을 덜 잃는 편을 골랐다. 60초면 버퍼는 가속 약 3,250개로 스트림 상한(9,000개, 3분)과 조용한 회원 정리(10분) 안이다. 처음 15초의 근거: 개발 서버 7일, 심박 묶음 표본 31,748개의 「측정 → 저장」 지연 p99가 9.8초다(`application.yml`의 `heart.status.live-delay` 주석). 워치 IMU 묶음과 위치의 같은 지연은 측정한 기록을 찾지 못했다. 실제 늦은 비율은 `heart.stage0.samples{result=late}`로 보고 고친다(9절 2번).

ver3 호출은 전용 빈 `stage0RestTemplate`(`RestClientConfig`)을 쓴다. JDK `HttpURLConnection`을 쓰는 Spring `SimpleClientHttpRequestFactory`로 만들고(리다이렉트를 따라가지 않게 `prepareConnection`에서 `setInstanceFollowRedirects(false)`를 명시한다. 6.1.14 기본도 GET이 아니면 따라가지 않는다), 주입된 `RestTemplateBuilder`에 요청 팩토리만 넣어 메시지 컨버터와 관측 설정은 다른 빈과 같다. 새 의존성은 없다. 연결과 읽기 시간 제한은 ver2와 같은 `ai.server.connect-timeout`(5초), `ai.server.read-timeout`(10초)이다. 읽기 제한은 소켓 읽기마다 걸려 본문을 읽는 동안에도 적용되고 `SocketTimeoutException`으로 온다. 앞서 고른 JDK `java.net.http.HttpClient`(`JdkClientHttpRequestFactory`)는 시간 제한이 응답 헤더까지만 걸려(spring-web 6.1.14 `JdkClientHttpRequest`는 `sendAsync(..., ofInputStream()).get(timeout)`만 쓴다), 헤더 뒤 본문 전송이 멈추면 단일 송신 스레드가 끝없이 기다려 바꿨다(내장 HTTP 서버로 재현). ver2가 쓰는 `aiRestTemplate`은 실행 클래스패스의 OkHttp를 자동으로 써서 리다이렉트를 따라가므로 ver3에 쓰지 않고, 그 빈은 바꾸지 않는다.

`Stage0Properties`는 `@ConfigurationProperties(prefix = "ai.stage0")` record다(`@ConfigurationPropertiesScan`이 등록한다). `AiProperties`에 넣지 않는 이유: 생성자를 쓰는 `HeartRateAnomalyDetectorTest`를 #1266이 고치는 중이라 겹치지 않게 한다.

## 4. 데이터 모델

DB 변경 없음. 메모리 구조만 있다.

### 4.1 버퍼

`Stage0SampleBuffer`(`@Component`)는 `ConcurrentHashMap<Long, MemberBuffer>`를 가진다. `MemberBuffer`는 회원 한 명의 상태다. 넣기, 복사, 지우기, 항목 정리를 모두 `ConcurrentHashMap.compute`(또는 `computeIfPresent`) 안에서 해 같은 회원의 변경이 겹치지 않는다. 항목 정리와 넣기가 같은 잠금을 거치므로 정리된 항목에 표본을 넣어 잃는 일이 없다.

| 필드 | 뜻 |
| --- | --- |
| `acc`, `hr`, `worn`, `gps` | 스트림마다 `TreeMap<Long, 행>`. 키는 UTC 마이크로초다. 정렬과 같은 시각 중복 제거, 기준 시각 앞자르기(`headMap`)를 이 자료형이 한다 |
| `sentUntilMicros` | ver3가 200으로 받은 마지막 `until`. 처음에는 없음 |
| `lastAddedAtMs` | 마지막으로 표본을 넣은 서버 시각. 조용한 회원 정리에 쓴다 |

상수(설정으로 두지 않는다. 바꿀 근거가 생기면 그때 설정으로 뺀다):

| 상수 | 값 | 근거 |
| --- | --- | --- |
| 스트림당 최대 표본 수 | 9,000 | 50Hz 가속 3분. 정상이면 `wait + interval` 약 65초(가속 약 3,250개)만 쌓인다. ver3가 3분 넘게 멈추면 오래된 표본부터 버리고 센다 |
| 조용한 회원 정리 | 10분 | 버퍼가 비었고 10분 동안 표본이 없으면 회원 항목을 지운다 |
| 시각 하한 | 1577836800초 | ver3 `STAGE0_MIN_T` 기본값 |
| 미래 허용 | 600초 | ver3 `STAGE0_MAX_FUTURE_S` 기본값 |

메모리(추정, 측정 아님): `TreeMap` 항목 하나에 키, 값 배열, 노드를 합쳐 약 100바이트로 보면 정상 상태는 회원당 약 100KB, 상한에 닿으면 회원당 약 1MB다. 개발 서버 API 컨테이너의 힙 크기는 확인하지 못했다(`Dockerfile` 기본은 `MaxRAMPercentage=75`, 로컬 `docker-compose.dev.yml`은 `-Xmx512m`).

### 4.2 가속 시각 환산

`imu_watch` 묶음의 가속은 기기 경과 나노초 축이다. LLD-0041 4.3 식을 마이크로초 정밀도로 쓴다.

```
elapsed_i = t0_elapsed_ns + Σ dt_ns[0..i-1]
t_us      = anchor_epoch_ms × 1000 + floorDiv(elapsed_i − anchor_elapsed_ns, 1000)
t(요청)   = t_us / 1e6
x, y, z   = mg[i][0..2] / 1000.0
```

`ActivityStateService.sumByWindow`가 같은 식을 밀리초로 쓴다. 50Hz 표본 간격(20ms)보다 충분히 작은 단위면 되므로 마이크로초로 둔다.

### 4.3 심박 행(결정, 2026-12-12 AI 담당 답)

| 표본 정확도 | `bpm` | `contact` | `accuracy` |
| --- | --- | --- | --- |
| `NO_CONTACT` | 받은 값(검사상 0) | 0 | `"NO_CONTACT"` |
| `UNRELIABLE` | 받은 값(0 포함) | 1 | `"UNRELIABLE"` |
| `HIGH`, `MEDIUM`, `LOW`, `UNKNOWN` | 받은 값 | 1 | 받은 값 |

`NO_CONTACT` 표본만 `contact` 0이고 나머지는 1이다. `UNRELIABLE`과 심박 0 표본도 받은 bpm 그대로 보낸다. ver3는 bpm 0을 「유효 심박 없음」으로 본다. 넷째 칸에 정확도 문자열을 늘 싣는다(9절 3번). ver2 경로는 `UNRELIABLE`을 판정에 넣지 않지만(`HeartRateBatchService.isAiTarget`) ver3에서 이 값을 어떻게 쓸지는 ver3가 정한다. `NO_CONTACT` 표본은 DB(`heart_rate_event`)에 없고 수신 중 메모리와 S3 원문에만 있으므로(LLD-0200) 저장 직후 훅이 아니면 보낼 수 없다.

### 4.4 착용 행(결정, 2026-12-12 AI 담당 답)

워치 묶음(`imu_watch`, `hr`)마다 그 묶음의 `on_body`, `wear_state`로 `[묶음 측정 시작 시각, worn]` 한 행을 넣는다. `device_event`의 `WEAR_CHANGED`는 쓰지 않는다. 바뀐 시각만 고르지 않고 묶음마다 넣는다. ver3는 같은 값이 이어져도 마지막 값만 쓰고 오래된 행을 정리한다(`_worn_at`, `_prune_worn`).

| 묶음의 `wear_state` | `worn` |
| --- | --- |
| `WORN_VALID`, `WORN_INVALID` | 1 |
| `ACTUAL_NOT_WORN`, `PLANNED_NOT_WORN` | 0 |
| `UNKNOWN` | 행을 넣지 않는다 |
| 없음(null) | `on_body` 그대로(true면 1, false면 0) |
| 그 밖의 값 | 행을 넣지 않는다 |

- 검증기는 `wear_state`를 `@Pattern("WORN_VALID|WORN_INVALID|PLANNED_NOT_WORN|ACTUAL_NOT_WORN|UNKNOWN")`로 받고 두 묶음 형식 모두 Bean Validation을 거치므로(`SensorBatchValidator.validate`, `validateHeartRate`) 지금은 다섯 값과 null만 들어온다. 그 밖의 값이 들어오게 바뀌어도 추측해 0이나 1로 보내지 않고 행을 뺀다. 착용 행이 없으면 ver3는 착용으로 보아 판정을 끄지 않는다(`Stage0SampleBuffer.wornOf`).
- 묶음 측정 시작 시각: `imu_watch`는 저장에 쓴 `measured_at_start_ms`(검증기 환산), `hr`는 첫 표본 `ts_ms`.
- `on_body`는 두 묶음 형식에서 필수 필드라 늘 있다. `wear_state`는 선택 필드라 옛 워치 앱은 비워 보낸다(LLD-0126).

### 4.5 위치 행

**시니어로 확인된** v2 위치(`v == 2`)가 `APPLIED`나 `SKIPPED`로 끝나면 `[ts_ms / 1000, speed_mps, accuracy_m]`을 넣는다. 보호자가 본인 ID로 보낸 위치는 시니어 확인에서 `REJECTED`가 되므로 넣지 않는다(ver3가 그 회원 ID로 상태 파일을 만들지 않게 한다). 좌표, 기기, 세션은 버퍼에 들어가지 않는다. 버퍼에 넣는 메서드의 인자가 시각, 속도, 정확도뿐이라 좌표가 들어갈 길이 없다(사용자 결정 1, ADR-0045).

- `speed_mps`, `accuracy_m`이 null이면 null로 보낸다(ver3가 그 점을 이동 판정에서 뺀다).
- 값이 무한대면 null로 바꾼다. Jackson 기본 설정은 `1e400` 같은 숫자를 무한대로 읽고, 쓸 때는 문자열 `"Infinity"`로 내보내는 것으로 알고 있다(코드로 확인하지 않았다. 구현 때 이 변환 테스트로 확인한다). ver3는 문자열 시각이나 값을 400으로 거절하고 그 요청 전체를 버린다. `NaN` 글자는 기본 설정의 Jackson이 읽을 때 거절하므로 위치 파싱에서 이미 막힌다.
- `is_mock == true`인 위치는 넣지 않는다. 서버의 기존 차량 판정도 모의 위치를 뺀다(`ActivityStateService.isUsable`). ver3 계약에는 모의 여부 칸이 없다.
- 구형 위치(`v`가 2가 아님)는 측정 시각과 속도가 없어 넣지 않는다.

## 5. 처리 흐름

### 5.1 표본 넣기(저장 경로의 스레드)

세 자리 모두 버퍼 메서드 한 줄을 부른다. **버퍼 메서드는 예외를 던지지 않는다.** 안에서 `Exception`을 잡아 WARN(`memberId`, 예외 클래스명)만 남긴다. 그래서 호출부에 `try/catch`를 따로 두지 않는다. 버퍼 메서드는 잠금 하나와 `TreeMap` 넣기만 하고 DB, Redis, HTTP를 부르지 않는다.

1. ver3 주소가 비어 있으면 바로 돌아간다. 회원 항목도 만들지 않는다.
2. 시각이 하한보다 이르거나 `지금 + 600초`보다 늦으면 버리고 `result=out_of_range`로 센다. 기기 시계가 앞선 표본이 상한 안에서 새 표본을 밀어내지 않게 넣을 때 거른다. 밀리초 시각(심박, 착용, 위치)은 **마이크로초로 곱하기 전에 밀리초로** 검사한다. 먼저 곱하면 큰 값이 `long`을 넘쳐 정상 범위로 돌아와 전송될 수 있다. 가속의 나노초 환산(기준점 곱하기, 경과 시각 더하기와 빼기)은 넘침을 검사하는 산술(`Math.*Exact`)로 하고, 넘치면 그 묶음의 가속을 모두 `out_of_range`로 센다.
3. 범위 안 표본을 마이크로초로 바꾼다. **한 묶음의 측정 행과 착용 행은 회원별 `compute` 한 번으로 함께 넣는다.** 따로 넣으면 그 사이에 뜬 스냅숏이 측정 행만 보내고 `until`을 올려, 뒤이어 넣은 착용 행이 `late`로 버려진다.
4. `sentUntilMicros`보다 이른 표본은 이미 그 시각까지 보냈다고 약속했으므로 버리고 `result=late`로 센다.
5. 스트림 `TreeMap`에 넣는다. 같은 키가 있으면 덮어쓴다(같은 측정의 재전송).
6. 스트림 표본 수가 상한을 넘으면 가장 오래된 것부터 지우고 `result=overflow`로 센다.

넣는 자리:

| 자리 | 위치 | 넣는 것 | 스레드 |
| --- | --- | --- | --- |
| `SensorBatchService.ingestImu` | `sensorBatchRepository.save` 성공 뒤, `activityStateService.record` 옆 | `imu_watch`이고 `acc`가 있을 때 가속, 착용 한 행 | WS 센서 실행기 또는 REST 요청 스레드 |
| `HeartRateBatchIngest.ingest` | 인덱스 행 `sensorBatchRepository.save` 성공 뒤, `STORED` 응답 앞 | 모든 표본(`NO_CONTACT` 포함), 착용 한 행 | 같음 |
| `LocationIngestService.process` | v2 위치가 시니어 확인을 통과해 `APPLIED`, `SKIPPED` ACK를 정한 직후 | 4.5절 행 | 위치 실행기(동기 경로는 호출 스레드) |

- `HeartRateBatchIngest`는 Spring 빈이 아니고 `SensorBatchService` 생성자가 `new`로 만든다. 버퍼를 `SensorBatchService` 생성자로 받아 넘긴다.
- 위치를 시니어 확인 뒤에 넣는 이유: `prepare`는 본인 확인만 하고 시니어 확인은 그 뒤에 한다. 반영한 위치는 판정 트랜잭션(`LocationJudgeService.judge`의 시니어 프로필 조회)이, 반영하지 않은 위치는 `requireSenior`가 확인한다. 이 결과를 그대로 쓰고 조회를 새로 더하지 않는다. 넣는 자리는 `process`의 도우미(`recordForStage0`) 한 곳이다. `process`에서 이 도우미에 닿는 것은 v2 위치뿐이고, 모두 판정(`judge`)이나 `requireSenior`를 거친다. 구형 위치는 시니어 확인 없이 `SKIPPED`로 끝날 수 있지만 그 전에 돌아가 도우미에 닿지 않는다.
- `SKIPPED`(15분 지남, 최신보다 먼저 잰 위치, 더 늦은 위치에 밀림)도 실제로 잰 위치라 넣는다. 우편함이 실행 없이 정리하는 밀린 위치는 넣지 않는다. 정리에 쓰는 결과(`SKIPPED`)가 시니어 확인 없이 끝난 구형 위치의 것일 수 있어 시니어임을 보장하지 못하기 때문이다(8.5절). 15분 넘게 지난 위치는 4번 단계에서 `late`로 빠진다. 기술 오류로 ACK 없이 끝난 위치는 넣지 않고, 앱이 다시 보내면 그때 넣는다. 같은 위치가 두 번 들어와도 같은 키라 덮어쓰거나 `late`로 빠진다.

**중복 묶음.** 같은 `batch_id` 재전송(`DUPLICATE`)은 저장 직후 자리에 오지 않는다. 새 `batch_id`로 다시 보낸 계보(`resend`)는 원 묶음과 표본이 겹친다. 이 경로는 `findEarlierInLineageForShare` 같은 DB 조회를 하지 않는다. 같은 시계 기준의 재전송은 시각 키가 같아 버퍼에서 하나가 되고, 원 묶음을 이미 보냈으면 4번 단계에서 `late`로 빠진다. 재전송이 다른 시계 기준(`clock_mapping_id`)으로 와서 같은 표본의 환산 시각이 몇 마이크로초 달라지면 가속이 두 번 들어간다. 이 경우는 감수한다(9절 6번).

### 5.2 송신 스레드

`Stage0Sender`는 ver3 주소가 있을 때만 시작 시 단일 스레드 `ScheduledExecutorService`를 만들어 `scheduleWithFixedDelay(sendCycle, interval)`로 돌리고, 종료 시 멈춘다.

공유 `@Scheduled` 스케줄러를 쓰지 않는 이유: `SchedulerConfig`의 스레드 수는 CPU 수이고, 같은 스케줄러에서 FCM 발송 대기열(`FcmOutboxDispatcher.poll`, 1초)과 저하 경로 소비자(`DegradedEmergencyAlertConsumer`, 1초)가 돈다. ver3가 읽기 제한 10초까지 걸리면 1~2코어 서버에서 위급 알림 발송이 그만큼 밀린다.

여러 스레드로 보내지 않는 이유: ver3는 전역 잠금 하나로 회원을 한 명씩 처리한다. 서버가 병렬로 보내도 ver3 안에서 줄을 선다.

### 5.3 한 주기(`sendCycle`, `synchronized`)

회원 항목마다 차례로:

1. `cutoff = max(sentUntilMicros, min(지금 − wait, 버퍼에서 가장 이른 표본 + 60초))`. 한 요청은 60초 이하다(AI 담당 답, 코드 상수 `MAX_REQUEST_SPAN_MICROS`, 설정 키 없음). ver3가 멈췄다 돌아오면 버퍼 상한(가속 180초 치)이 한 요청에 실리지 않고 다음 주기들에 60초씩 따라잡는다. `until`은 내려가지 않는다. 서버 시계가 뒤로 가도 같다.
2. 잠금 안에서 스트림마다 `headMap(cutoff)`(cutoff보다 이른 표본)을 복사한다. cutoff 이후 표본은 버퍼에 남는다.
3. 잠금 밖에서 요청을 만들어 보낸다. 표본이 없어도 `until`만 실어 보낸다. ver3가 판정 시각을 앞으로 옮기고(가속이 끊긴 구간은 「모름」), ②의 마지막 대기 표본을 닫는다.
4. 결과에 따라(5.4절) 지우거나 남긴다.
5. 버퍼가 비었고 `lastAddedAtMs`가 10분보다 오래됐으면 회원 항목을 지운다(`computeIfPresent` 안에서 다시 확인하므로 그 사이 넣은 표본을 잃지 않는다).

**cutoff보다 이른 표본만 보내는 이유.** ver3는 스트림마다 마지막으로 받은 시각보다 이른 표본을 버린다. 버퍼 전체를 보내면 마지막 가속 시각이 `지금`에 가까워지고, 그 뒤 대기 시간 안에 도착한 늦은 묶음이 `until`보다 늦어도 버려진다. cutoff 앞 표본만 보내면 한 요청의 표본은 모두 `[이전 until, 이번 until)` 안에 있고, 스트림마다 이전 요청보다 늦다. 그래서 `dropped_now`는 0이어야 하고, 0이 아니면 이 전제가 깨진 것이다.

예외가 둘 있다. 서버를 다시 켠 뒤와 조용한 회원 항목을 지운 뒤(5단계)에는 서버가 `sentUntilMicros`를 잃는다. 그 뒤 첫 요청의 `until`은 `지금 − wait`부터 다시 시작하는데, ver3는 그 회원의 이전 `until`을 기억한다. 그래서 첫 요청에 ver3의 `until`보다 이른 표본이 실리면 ver3가 버리고 `dropped_now`가 0보다 클 수 있다. 두 경우 모두 첫 요청 한 번에 그친다.

**회원당 동시 요청 하나.** 송신 스레드가 하나이고 `sendCycle`이 `synchronized`라 한 회원의 요청이 끝나기 전에 같은 회원의 다음 요청이 나가지 않는다.

### 5.4 결과 처리

| 결과 | 버퍼 | `sentUntilMicros` | 지표 |
| --- | --- | --- | --- |
| 200, 본문이 ver3 수집 응답 | 잠금 안에서 `headMap(cutoff)`를 지운다. 지운 키 가운데 스냅숏에 없던 키는 보내는 동안 들어온 cutoff 앞 표본이라 `late`로 센다(스냅숏이 보낸 키를 들고 있다). 「지운 수 − 보낸 수」로 세면 상한으로 밀려난 표본과 상쇄돼 늦은 표본을 놓친다 | `cutoff` | `outcome=success`, `samples{result=sent}`, `ai.dropped += dropped_now`, `ai.warnings{code}` |
| 200인데 본문이 ver3 수집 응답이 아님(본문 없음, JSON 아님, 객체 아님, `processed_until` 키 없음) | 그대로 둔다. ver3의 200 본문은 늘 `processed_until` 키를 가진 JSON 객체다(값은 null일 수 있다, `app.py _response`). 리다이렉트를 따라가 옮겨 간 페이지의 200이나 주소를 다른 서버로 잘못 준 경우의 200을 이렇게 가린다. 진짜 ver3 응답의 본문이 깨져 왔다면 같은 표본을 다시 보내고 ver3가 `dropped`로 버린다(두 번 판정되지 않는다) | 그대로 | `outcome=error`, WARN(`memberId`, 상태 코드, 본문 길이. 본문은 남기지 않는다) |
| 400 | 거절된 스냅숏의 행만 지우고 `rejected`로 센다. 다시 보내도 같은 400이라 그 회원 송신이 영영 멈추지 않게 한다. 응답을 기다리는 동안 들어온 cutoff 앞 표본은 요청에 실린 적이 없으므로 남겨 다음 주기에 보낸다 | 그대로. ver3는 400이면 `until`도 스트림별 마지막 시각도 옮기지 않는다. 올리면 남긴 표본이 `late`가 되어 보낼 수 없다 | `outcome=rejected`, WARN(`memberId`, 상태 코드) |
| 200이 아닌 2xx, 3xx(예외 없이 돌아온다) | 그대로 둔다. 202가 와도 ver3가 반영했다는 뜻이 아니다. `stage0RestTemplate`은 리다이렉트를 따라가지 않으므로 3xx가 상태 코드로 이 행에 닿고, 옮겨 간 곳은 부르지 않는다. 그래서 옮겨 간 곳의 200이나 400을 ver3 응답으로 보지 않는다(본문 확인은 주소를 다른 서버로 잘못 준 경우의 200을 막는다) | 그대로 | `outcome=error`, WARN(`memberId`, 상태 코드, 본문 길이) |
| 그 밖의 HTTP 오류, 연결 실패 | 그대로 둔다 | 그대로 | `outcome=error`, WARN(`memberId`, 예외 클래스명, 원인 클래스명) |
| 시간 초과 | 그대로 둔다 | 그대로 | `outcome=timeout`, WARN |

**다시 보내도 겹치지 않는다.** 시간 초과는 ver3가 이미 처리했을 수 있다. 다음 주기 요청은 같은 표본을 다시 싣지만 ver3의 `until`이 이미 그 시각이라 모두 `dropped`로 버려진다. 두 번 판정되지 않는다(실제 ver3로 확인: 같은 구간을 두 번 보내면 두 번째 요청의 표본을 ver3가 모두 버리고 `judged_until`은 내려가지 않는다. 버린 표본은 `dropped_now`로 세는데, 시각이 마지막 가속과 정확히 같은 가속 하나는 ver3가 `acc_dup`으로 센다). 재시도는 스냅숏을 새로 뜨므로, 시간 초과 뒤 더 이른 표본이 도착하면 재시도는 그 이른 60초 구간만 싣고 `until`이 첫 요청보다 앞설 수 있다. 그래도 첫 요청의 표본은 지우지 않았으므로 이어지는 요청들에 다시 실리고, ver3가 첫 요청을 이미 반영했다면 ver3의 `until`은 내려가지 않아(`stage0_engine.py` `advance`의 `self.until = max(self.until, until)`) 다시 실린 표본과 늦은 표본을 `dropped`로 버린다. 앞 스냅숏을 보관해 그대로 다시 보내도 결과가 같아 그렇게 하지 않는다.

시간 초과 분류는 `HeartRateAnomalyDetector.classifyAiRequestFailure`와 같다(원인 사슬에 `SocketTimeoutException`이 있으면 `timeout`). 400은 `HttpClientErrorException.BadRequest`로 가른다. 응답은 `postForEntity`로 받아 상태 코드를 본다.

### 5.5 요청 객체와 로그

- 요청은 `Stage0Sender` 안의 `private record Stage0Request`이고 정적 팩토리 `of(...)`로 만든다(서비스에서 DTO `new` 금지 규칙).
- RestTemplate은 DEBUG에서 요청 본문을 `toString()`으로 남긴다. `toString()`은 `member_id`, `until`, 스트림별 행 수만 담고 심박, 가속, 속도 값을 담지 않는다(`HeartRateAnomalyDetector.AiHeartRateRequest`와 같은 방식, LLD-0208 6절).
- 로그에는 `memberId`, 결과, 상태 코드, 예외 클래스명, 행 수만 남긴다. 응답 본문은 남기지 않는다. 400 본문의 `reason`에 어긋난 값이 그대로 들어 있기 때문이다.

### 5.6 지표

| 이름 | 종류 | 태그 |
| --- | --- | --- |
| `heart.stage0.request` | Timer | `outcome` = `success`, `rejected`, `error`, `timeout` |
| `heart.stage0.samples` | Counter | `stream` = `acc`, `hr`, `worn`, `gps` / `result` = `sent`, `late`, `out_of_range`, `overflow`, `rejected` |
| `heart.stage0.ai.dropped` | Counter | 없음. 응답 `dropped_now`의 합 |
| `heart.stage0.ai.warnings` | Counter | `code` = `acc_unit_suspect`, `fs_nominal_differs`, `state_reset`, `log_write_failed`, `state_save_failed`, 그 밖은 `other` |

이름마다 태그 키 집합을 고정한다(Prometheus 등록기는 같은 이름에 다른 키 집합을 버린다, `SensorBatchService.countReceived` 주석). ver2 지표 `heart.ai.request`와 이름이 달라 #1266의 알림 규칙에 섞이지 않는다.

### 5.7 트랜잭션

새 트랜잭션 없음. 버퍼 메서드는 DB를 부르지 않으므로 `LocationIngestService`(`NOT_SUPPORTED`)의 「트랜잭션 없는 조회 금지」 규칙(LLD-0139)에 걸리지 않는다. 송신 스레드는 DB를 쓰지 않는다.

## 6. 예외 / 에러 처리

새 ErrorCode 없음. ver3 전송은 저장과 응답의 부수 작업이다.

| 상황 | 결과 |
| --- | --- |
| 버퍼 메서드 안의 예외(형식 이상, 환산 오버플로 등) | WARN(`memberId`, 예외 클래스명). 묶음 저장, ACK, ver2 판정, 위치 처리는 그대로 |
| ver3 400 | 5.4절. 거절된 표본만 버림 |
| 200이지만 ver3 수집 응답이 아닌 본문(리다이렉트를 따라간 페이지, 다른 서버) | 5.4절. 표본과 `until`을 남겨 다음 주기에 다시 보냄 |
| ver3 5xx, 연결 실패, 시간 초과 | 5.4절. 다음 주기에 다시 보냄 |
| ver3가 오래 멈춤 | 스트림당 9,000개를 넘는 오래된 표본부터 버리고 `overflow`로 셈. 송신 스레드는 회원마다 최대 읽기 제한(10초)씩 기다린다 |
| 서버 재시작 | 버퍼(약 20초 치)와 `sentUntilMicros`를 잃는다. 재시작 뒤 첫 요청의 `until`은 `지금 − wait`이고, ver3의 `until`보다 이른 표본은 ver3가 버려 `dropped_now`가 0보다 클 수 있다(5.3절) |
| 조용한 회원 항목 정리 뒤 다시 들어온 회원 | 재시작과 같다. `sentUntilMicros`가 없어 첫 요청에서 `dropped_now`가 0보다 클 수 있다 |

## 7. 인수조건 (Acceptance Criteria)

테스트는 `backend/CLAUDE.md` 테스트 규칙(JUnit 5, BDDMockito, AAA 주석, 한글 메서드명, `@DisplayName` 「~하면 ~한다」)을 따른다. 버퍼는 상태(버퍼 내용, 카운터 값)로 검증하고, 외부 호출(RestTemplate, 버퍼 호출)은 `verify`와 `ArgumentCaptor`로 본다.

주소와 저장 경로
- [x] ver3 주소가 비어 있으면 세 자리 모두 버퍼에 회원 항목을 만들지 않고, 송신 스레드가 없어 ver3를 부르지 않는다.
- [x] `imu_watch` 묶음이 저장되면 가속과 착용 한 행이 버퍼에 들어간다. `imu_phone` 묶음, `DUPLICATE` 묶음은 들어가지 않는다.
- [x] 심박 묶음이 저장되면 `NO_CONTACT` 표본을 포함한 모든 표본과 착용 한 행이 들어간다. `DUPLICATE`는 들어가지 않는다.
- [x] 시니어로 확인된 v2 위치는 시각, 속도, 정확도만 들어가고(실시간 결과가 `APPLIED`든 `SKIPPED`든), 입력 오류 위치, 시니어가 아닌 회원(보호자)의 위치, 구형 위치, 모의 위치, 우편함이 실행 없이 정리한 밀린 위치(`SKIPPED`, `REJECTED` 모두)는 들어가지 않는다.
- [x] 한 묶음의 측정 행과 착용 행은 한 번에 들어가, 그 사이에 뜬 스냅숏 때문에 착용 행이 `late`로 버려지지 않는다.
- [x] 버퍼 메서드에 형식이 어긋난 값(예: `dt_ns` 길이가 표본 수와 맞지 않음)을 넣어도 예외가 나지 않는다.
- [x] ver3 호출이 실패하거나 읽기 제한까지 지연돼도 센서 묶음 저장과 ACK, ver2 심박 판정, 위치 ACK가 그대로다(송신이 별도 스레드라 저장 경로에 호출이 없음을 확인한다).

변환과 요청 형식
- [x] `mg` 정수가 1000으로 나눈 g로, 경과 나노초가 4.2절 식의 UTC 초로 바뀐다(알려진 시계 값으로 기대 시각을 계산해 비교).
- [x] 요청 JSON이 3.1절 형식이다: `member_id` 문자열, `until`, `fs_nominal`, `local_offset_s` 32400, 스트림별 행 배열, 시각 오름차순, 같은 시각 하나.
- [x] 심박 행의 `contact`, `bpm`이 4.3절 표와 같다(`UNRELIABLE`, 심박 0도 받은 bpm 그대로). 착용 행이 4.4절 표와 같다(`UNKNOWN`과 모르는 값은 행 없음).
- [x] 한 요청은 60초 이하다. 밀린 표본은 가장 이른 표본부터 60초씩 다음 요청들이 이어서 싣고, 줄인 cutoff도 보낸 `until`보다 내려가지 않는다.
- [x] 위치 속도, 정확도가 무한대면 null로 나간다.

`until`과 동시성
- [x] cutoff보다 이른 표본만 보내고 나머지는 버퍼에 남는다.
- [x] `until`은 내려가지 않는다(서버 시계를 뒤로 돌린 경우 포함).
- [x] 200 뒤 보낸 표본이 지워지고, 보내는 동안 들어온 cutoff 앞 표본은 `late`로 세고 지운다. 상한이 찬 스트림에서 그 표본이 오래된 표본을 밀어내도 `late`와 `overflow`를 따로 센다.
- [x] `sentUntil`보다 이른 표본은 넣을 때 `late`로 버린다.
- [x] 두 스레드가 동시에 `sendCycle`을 불러도 한 회원의 요청은 한 번에 하나다.

실패와 상한
- [x] 5xx, 연결 실패, 시간 초과, 200이 아닌 2xx와 3xx 응답, 200이지만 본문이 ver3 수집 응답(`processed_until` 키가 있는 JSON 객체)이 아닌 응답(HTML, 빈 본문, 키 없는 JSON, 배열)이면 버퍼와 `sentUntil`이 그대로이고 다음 주기 요청이 같은 표본을 다시 싣는다. 첫 JSON 값 뒤에 내용이 더 붙은 200 본문(`{"processed_until":null}{}` 등)도 같다. 시간 초과는 `outcome=timeout`으로 센다. 헤더를 보낸 뒤 본문 전송이 멈춰도 읽기 제한 뒤 `timeout`으로 끝나고, 송신 스레드가 붙잡히지 않아 다음 회원 전송이 이어진다(`Stage0SenderHttpTest`).
- [x] ver3 호출은 리다이렉트를 따라가지 않는다. 수집 경로가 302로 옮겨 가면 옮겨 간 곳(200이든 400이든)을 부르지 않고 표본과 `until`을 남긴다. 읽기 제한이 실제로 걸린다(JDK 내장 HTTP 서버로 확인, `Stage0SenderHttpTest`).
- [x] 시간 초과 뒤 더 이른 표본이 와서 재시도가 더 이른 구간만 실어도, 첫 요청에 실렸던 표본은 버퍼에서 사라지지 않고 이어지는 요청들에 모두 실린다.
- [x] 400이면 거절된 표본만 지우고 `rejected`로 센다. 응답을 기다리는 동안 들어온 표본은 남고 `until`은 그대로라 다음 주기에 나가며, 거절된 표본은 다시 실리지 않는다.
- [x] 시각이 2020-01-01 이전이거나 지금 + 600초 이후인 표본은 `out_of_range`로 버리고 요청에 싣지 않는다. 마이크로초 환산에서 `long`이 넘쳐 범위 안으로 돌아오는 시각(밀리초, 가속 나노초 모두)도 `out_of_range`다.
- [x] 스트림당 9,000개를 넘으면 가장 오래된 표본부터 지우고 `overflow`로 센다.
- [x] 버퍼가 비고 10분 동안 표본이 없는 회원 항목은 지워진다.
- [x] 응답의 `dropped_now`와 `warnings[].code`가 지표로 남는다(모르는 코드는 `other`).
- [x] ver3 응답의 `processed_until` 값이 null이어도 키가 있으면 반영한다.

로그
- [x] 요청의 문자열 표현(RestTemplate DEBUG 로그)에 심박, 가속, 속도 값이 없다.
- [x] 400 응답 본문이 어떤 로그에도 남지 않는다.

빌드와 실제 검증
- [x] `./gradlew :backend:widyu-api:test`가 통과한다.
- [x] (로컬, 실제 ver3) Spring 컨텍스트 없이 `Stage0SampleBuffer`와 `Stage0Sender`를 직접 만들어, AI 저장소 `HearRate_ver3/Dockerfile`로 띄운 컨테이너에 합성 표본(50Hz 가속 1분 넘게, 1초 심박, 착용, 위치)을 보낸다. 응답이 모두 200이고, `GET /health`의 그 회원 `judged_until`이 앞으로 가고, `dropped_now`가 0이고, `acc_unit_suspect` 경고가 없고, 이미 보낸 구간에 일부러 늦게 넣은 표본이 서버에서 `late`로 빠지는지 본다. 같은 구간을 두 번 보내면 두 번째 요청의 표본을 ver3가 모두 버리고(`dropped_now`, 마지막 가속과 같은 시각 하나는 `acc_dup`) `judged_until`이 내려가지 않는지도 본다. 실제 빈과 같은 `RestClientConfig.stage0RestTemplate`(`HttpURLConnection`)으로 보낸다. 테스트 `Stage0SenderContainerTest`는 `@Tag("stage0-ai")`이고 환경변수 `STAGE0_TEST_URL`이 있을 때만 돈다(`HeartBatchResendMySqlTest`와 같은 방식). 앱 전체를 띄우지 않는 이유: DB, Redis, 비밀 설정이 필요하고, 확인할 핵심은 요청 계약이다. 세 저장 자리에서 버퍼까지는 단위 테스트가 본다.
  - 2026-12-12 실행(AI 저장소 `410a01c`, 규칙판 `stage0-20261211`): 90초 합성 표본, 송신 19번 모두 200, 가속 4,500개 전송, `dropped_now` 합 0, `acc_unit_suspect` 0, 늦게 넣은 심박 1개가 서버에서 `late`로 빠짐. `judged_until`은 시작 + 74.96초(루프 마지막 `until` 시작 + 75초)에서 마지막 송신 뒤 시작 + 95.0초로 나아갔고 `lag_s`는 0.04초, 0초였다.
  - 2026-12-12 Codex 검수 수정 뒤 다시 실행: 같은 결과(19번 모두 200, 가속 4,500개, `dropped_now` 0, 경고 0, 늦은 심박 1개 `late`, `judged_until` 시작 + 74.96초에서 + 95.0초).

## 8. 영향 범위 / 마이그레이션

### 8.1 코드

| 파일 | 변경 |
| --- | --- |
| `heart/application/Stage0SampleBuffer.java` | 신규 |
| `heart/application/Stage0Sender.java` | 신규(요청 record 포함) |
| `global/properties/Stage0Properties.java` | 신규 |
| `resources/application-ai.yml` | `ai.stage0.*` 세 키 |
| `sensor/application/SensorBatchService.java` | 생성자에 버퍼, `ingestImu` 한 줄, `HeartRateBatchIngest` 생성에 버퍼 전달. **#1264(LLD-0221)도 `ingestImu`의 같은 구간(`assessImpact` 근처)과 가속 환산을 고친다** |
| `sensor/application/HeartRateBatchIngest.java` | 생성자에 버퍼, `ingest` 한 줄 |
| `location/realtime/application/LocationIngestService.java` | 필드에 버퍼(`@RequiredArgsConstructor`), `process`의 시니어 확인 뒤 한 자리에서 도우미 호출. **#1239도 같은 자리에 시각, 속도, 정확도를 짧게 보관하는 훅을 넣는다** |
| 테스트 | `SensorBatchServiceTest`, `SensorBatchBaroTest`, `LocationServiceFixture`(생성자 인자), 신규 `Stage0SampleBufferTest`, `Stage0SenderTest`, `Stage0Fixture`, `LocationIngestStage0Test`, `Stage0SenderHttpTest`(JDK 내장 HTTP 서버), `Stage0SenderContainerTest`(태그, 환경변수 있을 때만) |
| `global/config/RestClientConfig.java` | ver3 전용 빈 `stage0RestTemplate`(리다이렉트를 따라가지 않고 본문 읽기에도 시간 제한이 걸리는 `HttpURLConnection` 팩토리). `aiRestTemplate`은 그대로 |
| `backend/CLAUDE.md`, `backend/AGENTS.md` | `heart` 절에 한 줄(주소 조건, 버퍼, 기록만) |

ver3 주소가 비어 있으면 동작이 지금과 같다. 버퍼 메서드 첫 줄에서 돌아간다.

### 8.2 #1265(compose)에 넘길 환경변수

| 환경변수 | 기본 | 비고 |
| --- | --- | --- |
| `AI_STAGE0_URL` | 없음(비움) | 값이 있어야 동작한다. ver3 서비스 이름과 포트로 준다. 서비스 이름은 #1265가 정한다 |
| `AI_STAGE0_WAIT` | `60s` | Spring Duration 형식 |
| `AI_STAGE0_INTERVAL` | `5s` | Spring Duration 형식 |

ver3 컨테이너 쪽 설정은 AI 저장소 `Dockerfile`이 정한다: `STAGE0_STATE_DIR=/data/state`, `STAGE0_LOG_DIR=/data/logs`, `/data` 볼륨. 볼륨이 없으면 재시작 때 본인 기준 7일 치와 판정 기록을 잃는다(ver3 README 「배포와 운영」). 정상 종료에 상태를 저장하므로 `docker stop -t 30` 정도의 종료 유예가 필요하다(README 예시).

### 8.3 다른 설계와의 관계

- **LLD-0208(본인 기준 서버 저장).** ver3는 본인 기준(7일, 낮과 밤)을 스스로 계산해 자기 볼륨의 상태 파일에 둔다. ver3에서는 이 상태 파일이 정본이다(사용자 결정 4). `heart_baseline` 테이블과 `ai.baseline-sync-enabled`는 ver2 `/api/hr` 전용으로 남기고 스위치는 꺼 둔다. 이 LLD는 `heart_baseline`을 읽거나 쓰지 않는다. ver3가 ver2를 대신하게 되면 그때 `heart_baseline`을 지울지 정한다.
- **LLD-0138(서버 활동 상태).** ver3는 활동 상태, 회복 중, 이동 중을 원값으로 직접 계산한다. 서버의 `activity_window` 계산과 `sensor.heart-ai.activity-context-enabled`는 ver2용으로 그대로 둔다.
- **ADR-0045(위치 원본 저장 중단).** 서버는 좌표를 버퍼에도 넣지 않고 위치를 DB에 저장하지 않는다. 시각, 속도, 정확도는 송신 전까지 메모리에만 있다(정상 약 20초, ver3가 멈추면 최대 상한까지). 다만 ver3는 받은 속도와 시각을 판정 상태에 들고 있고, 그 상태를 5분마다 볼륨의 상태 파일로 저장한다. 오래된 점은 1,000개가 넘게 쌓일 때만 정리한다(`advance`의 `if k > 1000`). 좌표는 없다.
- **#1264(넘어짐 판정).** 같은 워치 가속을 g와 UTC로 환산한다. 먼저 머지되는 쪽의 환산을 뒤쪽이 재사용한다. 이 LLD는 공용 도구를 미리 만들지 않는다.
- **#1239(차량 판정).** 같은 위치 수신 자리에서 시각, 속도, 정확도, 모의 여부를 짧게 보관한다. 같은 메서드에 훅 두 줄이 들어가므로 뒤에 머지하는 쪽이 한 자리로 모은다.

### 8.4 켜는 순서

1. `AI_STAGE0_URL` 없이 배포한다(동작 변화 없음).
2. #1265로 ver3 컨테이너와 `/data` 볼륨을 띄운다.
3. 개발 서버에 `AI_STAGE0_URL`을 준다. 개발 서버는 워치 묶음을 올리는 모든 회원을 보낸다(9절 4번).
4. `heart.stage0.request`, `heart.stage0.samples{result=late}`, `heart.stage0.ai.dropped`, ver3 `GET /health`의 `lag_s`를 하루 본다. 늦은 비율이 크면 `AI_STAGE0_WAIT`를 고친다.
5. **운영 서버에 `AI_STAGE0_URL`을 주기 전 선행 조건 두 가지.** (1) 전송 대상을 실증 참여 등록 회원으로 한정한다(9절 4번, 후속 이슈). (2) 탈퇴 30일 삭제에서 ver3 `POST /api/stage0/forget`을 부른다. [LLD-0225](LLD-0225-withdrawn-member-ai-forget.md)(#1275)로 구현했다. ver3 주소를 준 서버의 ver3 컨테이너는 삭제 입구가 있는 이미지(AI 저장소 main `6ba1abc` 이후)여야 한다. 입구가 없으면 탈퇴 삭제가 매일 미뤄진다(LLD-0225 8.1).

### 8.5 감수하는 한계와 올릴 조건

- **우편함이 정리한 밀린 위치의 속도 점 누락.** 밀려서 실행 없이 끝난 위치는 시니어임을 보장하지 못해 넣지 않는다. 위치가 몰릴 때의 중간 점만 빠진다. ver3 이동 판정(120초 창, 2점 이상)에서 표본이 모자라는 것이 확인되면 정리 경로에 시니어 확인을 더해 넣는다.
- **단일 인스턴스 전제.** 버퍼와 `sentUntil`이 프로세스 메모리에 있다. 인스턴스가 둘이면 같은 회원의 표본이 나뉘고 `until`이 서로 앞서 ver3가 상대 표본을 버린다. `MemberLocationSequencer`, `MemberLocationMailbox`와 같은 전제다. 수평 확장 때 회원별 송신 담당을 한 인스턴스로 모으거나 Redis로 옮긴다.
- **재시작 때 버퍼 유실.** 약 `wait + interval`(65초) 치를 잃는다. 기록만 하는 단계라 감수한다. ver3 응답을 알림에 잇는 단계에서 다시 본다.
- **송신 스레드 하나.** ver3가 응답하지 않으면 한 주기가 회원 수 × 10초까지 걸린다. 그동안 버퍼는 상한까지 쌓인다. 회원 수 × 평균 응답 시간이 `interval`을 넘으면(`heart.stage0.request` 합으로 확인) 시간 초과 뒤 남은 회원 건너뛰기와 시작 회원 돌리기를 넣는다. ver3가 전역 잠금이라 스레드를 늘려도 빨라지지 않는다.
- **회원 수 상한 없음.** 회원당 최대 약 1MB(추정)다. 개발 서버는 모든 회원을 보낸다(9절 4번). 회원 수가 수백을 넘으면 전체 상한을 둔다.
- **운영 전 미구현 한 가지.** 운영 서버의 참가자 한정은 결정됐지만 이번에 구현하지 않았다(운영 서버가 아직 없다). 운영에서 `AI_STAGE0_URL`을 주기 전에 후속 이슈로 구현한다(8.4절 5번). 탈퇴 때 ver3 `forget` 호출은 [LLD-0225](LLD-0225-withdrawn-member-ai-forget.md)(#1275)로 구현했다.

## 9. 미결정 사항 (Open Questions)

1~5번과 5-1번은 2026-12-12 AI 담당과 PM의 답으로 결정했다. 6번만 미결정이다.

1. **착용(`worn`)의 원천과 값: 결정(2026-12-12, AI 담당 답).** 「worn은 묶음마다 그 묶음의 on_body, wear_state로 한 줄씩 보내 주세요(WEAR_CHANGED는 안 써도 됩니다). WORN_VALID, WORN_INVALID → 1, ACTUAL_NOT_WORN, PLANNED_NOT_WORN → 0, UNKNOWN은 그 줄을 보내지 않음, wear_state가 없는 묶음은 on_body 그대로.」 → 4.4절로 구현했다.
2. **늦게 온 값: 결정(2026-12-12, AI 담당 답).** 「until = 지금 − 15초로 해 주세요. 오프라인 뒤 늦게 올린 묶음이 실시간 판정에서 빠지는 것은 받아들입니다(첫 단계는 기록만). 응답의 dropped_now를 로그나 지표로 남겨 주세요.」 → `AI_STAGE0_WAIT` 기본 15초, `heart.stage0.ai.dropped` 지표(이미 구현). 2026-12-21 AI 담당 제안으로 기본 60초로 늘렸다(#1293). 늦은 표본 7~13%.
3. **심박 `contact`와 `bpm`: 결정(2026-12-12, AI 담당 답).** 「정확도 NO_CONTACT 표본만 contact 0, 나머지 1. UNRELIABLE, 심박 0 표본도 그대로 보내 주세요. 네 번째 칸에 정확도 문자열을 실어 주세요([t, bpm, contact, accuracy]).」 → 4.3절로 구현했다. `UNRELIABLE`의 bpm을 비우던 제안은 버렸다.
4. **전송 대상: 결정(2026-12-12, PM 답).** 「개발 서버는 워치 묶음을 올리는 모든 회원, 운영 서버는 실증 참여 등록된 회원만 보내 주세요.」 → 개발 서버 동작은 지금 구현 그대로다. 운영 서버의 참가자 한정은 이번에 구현하지 않는다. 운영 서버가 아직 없고 ver3 주소는 개발 서버에만 준다. 운영에서 `AI_STAGE0_URL`을 주기 전에 후속 이슈로 구현한다(8.4절 5번).
5. **탈퇴 30일 삭제 때 ver3 볼륨의 자료: 결정(2026-12-12, AI 담당과 PM 답).** 「판정 서버에 회원 삭제 입구(POST /api/stage0/forget {member_id}: 상태 파일과 판정 기록의 그 회원 줄을 지움)를 만들겠습니다. 탈퇴 30일 삭제 때 함께 불러 주세요. 만들면 알려 드립니다. 평소 심박 기준은 기록만 하는 동안 판정 서버 볼륨(/data)에 둡니다.」 → 이 문서에서는 구현하지 않았다. AI 쪽 입구(WIDYU-ai PR #11, main `6ba1abc`)가 생겨 [LLD-0225](LLD-0225-withdrawn-member-ai-forget.md)(#1275)로 구현했다(8.4절 5번).
   - 5-1. **크기와 주기: 결정(2026-12-12, AI 담당 답).** 「크기 상한은 따로 없습니다. 요청당 60초 이하, 5초마다 보내면 좋습니다. 가속은 g(정수 mg ÷ 1000), 시각은 UTC 초(부팅 뒤 경과 ns를 실제 시각으로 바꿔서), fs_nominal 50, local_offset_s 32400으로 맞춰 주세요.」 → 한 요청 60초 이하는 5.3절 1번으로 구현했다. 주기 5초(`AI_STAGE0_INTERVAL` 기본), `fs_nominal`(`sensor.config.acc-fs-hz` 기본 50), `local_offset_s` 32400, 가속 단위와 시각 환산(4.2절)은 이미 답과 같다.
6. **다른 시계 기준으로 온 재전송의 가속 중복 (AI 담당 확인, 미결정).**
   재전송 묶음이 원 묶음과 다른 `clock_mapping_id`로 오면 같은 표본의 환산 시각이 조금 달라져 가속이 두 번 들어갈 수 있다. ver3는 정확히 같은 시각만 하나로 합친다. 실제로 이런 재전송이 오는지와 판정 영향(5초 창 표본 수가 늘어남)이 문제가 되는지 확인이 필요하다. 답이 오기 전 동작(제안): 감수한다.

## 10. 참고

- WIDYU-ai `HearRate_ver3/app.py`(맨 위 설명: 요청, 응답, 입력 검사), `stage0_engine.py`(`add_*`, `advance`, `_worn_at`, `_valid_sample`), `README.md`(「배포와 운영」, 「실시간이라 참고 판과 다르게 둔 것」, 「아직 안 된 것」), `config.ini`, `Dockerfile`
- `HeartRateAnomalyDetector`(지표 분류, 요청 `toString`), `ActivityStateService.sumByWindow`(시각 환산), `SchedulerConfig`(공유 스케줄러 크기)
- 이슈 #1263, #1265, #1266, #1264, #1239
