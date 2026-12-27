# LLD-0221: 서버가 워치 가속에서 충격을 찾아 넘어짐 판정을 한 번 부르고 충격 앞뒤 자료를 넘긴다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1264 |
| 관련 ADR | [ADR-0033](../adr/ADR-0033-fall-decision-record.md)(결정 1 개정) |
| 선행 LLD | [LLD-0051](LLD-0051-fall-decision-record.md)(판정 창과 판정 기록), [LLD-0054](LLD-0054-incident.md)(본인확인 사건), [LLD-0188](LLD-0188-run-export-alert-and-impact-records.md)(충격 기록), [LLD-0212](LLD-0212-imu-batch-barometer.md)(기압 축) |
| 작성자 | Claude |
| 작성일 | 2026-12-12(같은 날 AI 담당, PM 답 반영. 2026-12-13 남은 답과 구현 반영) |

## 1. 목적 / 배경

넘어짐 판정 스위치(`sensor.fall-ai.enabled`)를 켜도 판정 서버(`POST {ai.server.url}/api/fall`)가 한 번도 불리지 않는다. 서버는 워치가 묶음에 붙인 충격 표시(`trigger`)가 있는 묶음에서만 판정을 부른다(`SensorBatchService.assessImpact`가 `trigger_kind`를, `FallAssessmentService.assessAfterImpact`가 `trigger_ts_ms`를 확인). 워치 앱은 11-19 팀 결정(「워치 충격 감지 끔, 충격은 AI가 서버 원값으로」, 판정 서버 `fall/judge.py` 머리 주석)으로 `trigger`를 늘 비워 보낸다.

불리더라도 알림 기준에 닿지 않는다. 지금 창은 `[trigger.ts_ms − 2초, 충격 묶음 끝]`이다. 판정 서버는 충격 뒤 칸(뒤 10초 움직임, 손목 기울기, 뒤 1분 가만히)과 충격 전 칸(직전 2분 세기, 앞 5분 걸음)이 없으면 그 칸을 빼고 점수를 더하는데, 충격 세기 칸만으로는 최댓값이 +0.57이라 알림 문턱(log10 0.798, 낙상 60% 띠)에 닿지 못한다(`fall/README.md`). 요청에는 판정 서버가 쓰는 기압(`baro`)과 판정 기록 칸용 화면 켜짐 기록(`screen`), 지역 시간 차(`local_offset_s`)도 없다. 같은 충격이 재전송으로 두 묶음에 실리면 판정이 두 번 불리고, 낙상 사건은 판정 ID로만 중복을 막으므로(`IncidentService.openForAlert`) 사건과 확인 푸시도 두 번 생긴다.

이 LLD는 서버가 워치 가속 원값에서 충격을 찾고, 같은 충격을 한 사건으로 묶어 회원당 판정을 한 번만 부르고, 충격 5분 전부터 15초 뒤까지의 가속, 심박, 기압, 화면 기록을 넘기게 한다. 범위는 판정을 부르고 `ALERT`면 사건을 여는 데까지다. 워치 앱은 바꾸지 않는다.

## 2. 범위

### In scope
- 변경 모듈: widyu-domain(엔티티 `FallImpact`, `DecisionRecord` 칸 둘), widyu-api, `docker-compose.yml`(새 환경변수 이름만)
- 워치 IMU 묶음(`imu_watch`) 저장 직후 가속에서 충격 초를 찾는다(5.1).
- 충격 대기 표 `fall_impact`(Flyway `V21__fall_impact.sql`)에 사건 한 행을 두고, 같은 충격(재전송, 60초 안 재충격, WS와 REST 동시 전송)은 그 행에 합친다(5.2).
- 가장 센 초 + 15초가 지나고 충격 뒤 10초 가속이 저장돼 있으면 바로, 아니면 가장 센 초 + 60초에 있는 자료로 판정을 부른다. 대기는 DB 행이라 서버 재시작에도 남는다. 폴링과 호출은 전용 단일 스레드에서 한다(5.3).
- 요청 창을 `[충격 첫 초 − 300초, 가장 센 초 + 15초]`로 바꾸고 `baro`, `screen`, `local_offset_s`, 서버가 찾은 충격(`trigger: {kind: "SERVER_ACC", ts_ms, smv_g}`)을 싣는다. 가속과 기압은 워치 묶음만 쓰고 자이로는 보내지 않는다(5.4).
- 기다린 시간과 충격 뒤 10초 가속 유무를 판정 기록에 남기고 회차 내보내기에 싣는다(4절, 5.5).
- 넘어짐 판정 주소를 심박 판정 주소와 따로 줄 수 있게 한다(`sensor.fall-ai.url`, 비면 `ai.server.url`). 판정 호출은 리다이렉트를 따라가지 않는 전용 클라이언트로 하고 200이 아닌 응답은 판정으로 읽지 않는다(3.4).
- 낙상 입력 묶음 조회(`SensorBatchRepository.findFallInputBatches`)에 측정 시작 하한을 더한다(5.6).
- 탈퇴 30일 뒤 삭제 대상에 `fall_impact`를 더한다(`WithdrawnMemberPurgeStep`, LLD-0187).

### Out of scope
- **넘어짐 사건의 보호자 알림.** 별도 이슈로 한다. 요지와 지금 코드의 사실은 2.1절에 적는다.
- 워치 앱 변경. 옛 앱이 보내는 `trigger`는 지금처럼 `sensor_batch.trigger_*`에 저장만 하고 판정 시작 조건으로 쓰지 않는다(11-19 팀 결정, 5.1 끝).
- 폰 IMU(`imu_phone`)로 충격 찾기. 판정 서버는 가속을 손목 값으로 해석한다(`judge.py`의 기압 칸과 기울기 칸이 「손목」 기준).
- 같은 사건을 자료가 더 온 뒤 다시 부르는 일. 한 사건은 한 번만 부른다.
- 판정 서버 문턱 조정. 판정 서버 `config.ini [FALL]` 주석은 충격 5분 전부터 15초 뒤만 보내면 같은 문턱(0.798)으로 연출 낙상의 약 46%를 잡고, 60%를 잡으려면 `SCORE_THR` 약 0.51이 필요하다고 적는다. 판정 서버 설정이다.
- 충격 기록 내보내기(`impacts.csv`, LLD-0188)를 `fall_impact`로 채우는 일. 지금 `impacts.csv`는 `sensor_batch.trigger_*`로 만들어 새 워치 앱에서는 늘 비어 있다. 필요하면 후속 이슈로 한다.
- 보관 기간 정리(LLD-0136) 대상 편입. 같은 파생 표인 `activity_window`도 정리 대상이 아니다.
- 여러 서버 인스턴스. 회원 행 잠금과 조건부 UPDATE로 중복 호출은 막지만, 폴링과 판정 호출은 인스턴스마다 단일 스레드라 단일 인스턴스를 전제한다(`MemberLocationSequencer`와 같은 전제).

### 2.1 관계: 넘어짐 사건의 보호자 알림(별도 이슈)

**지금 코드.** 낙상 사건은 어르신이 답하지 않거나 도움을 요청해도 보호자에게 알림이 가지 않는다. 최초 보호자 알림(`IncidentEscalation.enqueueInitialAlert`)은 심박과 워치 도움 요청만 받고 낙상이면 예외를 던지며(126~129행), 무응답 처리(`IncidentRepository.escalateFallTimedOut`)는 상태를 `ESCALATED`로만 바꾼다. 응답 처리(`IncidentService` 349~355행)도 심박 사건만 후속 알림을 보낸다. 그런데 낙상 확인 푸시 문구는 「지금 상태를 알려주세요. 답이 없으면 가족에게 알립니다.」다(`IncidentService.selfCheckMessage`).

**PM이 정한 방향(별도 이슈 #1271로 구현, 보호자 앱을 고친 뒤 켠다).** 넘어짐(충격)마다 보내지 않는다. 판정 서버가 그 충격을 `ALERT`로 판단해 넘어짐 사건이 열린 경우에만, 어르신이 「괜찮으세요?」에 응답하지 않거나 「도움 요청」을 누르면 심박과 같이 방장에게 먼저, 3분 뒤 보호자 전원에게 보낸다. 위급이 아닌 충격은 기록만 한다. 문구는 PM이 따로 정한다.

**이 LLD와의 경계.** 이 LLD는 판정을 부르고 `ALERT`면 사건을 열어 어르신에게 확인 푸시를 보내는 데까지다(지금 `openIncident` 그대로). 위급이 아닌 충격은 `fall_impact` 행과 판정 기록만 남는다. 보호자 알림 이슈는 이 LLD가 여는 `FALL_SUSPECTED` 사건을 입력으로 쓴다.

**보호자 알림 전의 운영(PM 답).** 서버 기본값은 꺼짐이다. 개발 서버에서만 켠다. 팀원 시험 동안은 문구를 그대로 두고 팀원에게 「넘어짐은 아직 보호자에게 안 감」을 알린다. 12-16 미팅과 하루 현장 체험에서는 보호자 알림이 들어가기 전이면 넘어짐 판정을 켜지 않는다.

## 3. 인터페이스 / API

외부 API 변경 없음. 센서 묶음 수신 응답(ACK)은 그대로다. 바뀌는 것은 서버 → 판정 서버 내부 호출의 시점과 본문, 회차 내보내기 `decisions.jsonl`의 낙상 줄(5.5)이다.

### 3.1 판정 서버 요청 `POST {ai.server.url}{sensor.fall-ai.path}`

```json
{
  "user_id": "1023",
  "run_id": null,
  "window": { "start_ms": 1765500000000, "end_ms": 1765500317000 },
  "acc": { "fs_hz_requested": 50.0, "t0_ms": 1765500000003, "dt_ms": [20, 20, 21], "mg": [[12, -985, 104], [15, -990, 99], [2301, -1500, 300], [10, -980, 110]] },
  "baro": { "t0_ms": 1765500000010, "dt_ms": [100, 100], "hpa": [1013.25, 1013.26, 1013.31] },
  "hr": [ { "bpm": 71, "ts_ms": 1765500299000, "accuracy": "HIGH" } ],
  "screen": [ { "ts_ms": 1765500310500, "on": true } ],
  "local_offset_s": 32400,
  "wear_state": null,
  "trigger": { "kind": "SERVER_ACC", "ts_ms": 1765500302000, "smv_g": 2.77 },
  "input_cutoff_ms": 1765500318200
}
```

| 필드 | 지금 | 바뀐 뒤 | 근거 |
| --- | --- | --- | --- |
| `window` | `[trigger.ts_ms − 2초, 충격 묶음 끝]` | `[max(첫 초, 가장 센 초 − 60초) − 300초, 가장 센 초 + 15초]`(5.4) | 판정 서버가 앞 칸은 사건 첫 초, 뒤 칸은 가장 센 초를 기준으로 센다(`stage0_impact.impact_records`). 앞 5분 걸음 칸은 첫 초 앞 300초가 창 안에 없으면 `edge`로 모름이 된다 |
| `acc` | 창과 겹치는 워치와 폰 묶음 전체 | 창과 겹치는 **워치** 묶음에서 창 안 표본만 | 폰 가속을 같은 배열에 섞으면 손목 칸이 틀린다. 겹치는 묶음의 창 밖 표본은 뺀다 |
| `gyro` | 실음 | **키를 뺀다** | `judge.parse`가 읽지 않는다. 원문을 묶음마다 두 번 내려받던 원인이다 |
| `baro` | 없음 | 창 안 워치 기압. 없으면 키를 뺀다 | `judge.parse_baro`: `{t0_ms, dt_ms[n-1], hpa[n]}`, 없거나 깨지면 기압 칸을 모름으로 둔다 |
| `hr` | 창 안 심박 | 그대로(창만 넓어짐) | 직전 2분, 뒤 2분 심박 칸 |
| `screen` | 없음 | 창 안 워치 `SCREEN_ON`, `SCREEN_OFF` 기록. 없으면 키를 뺀다 | `judge.parse_screen`: `[{ts_ms, on(bool)}]`, 키가 없으면 기록 칸이 `noinput`. 판정, 점수에는 쓰지 않는다 |
| `local_offset_s` | 없음 | 가장 센 초의 `Asia/Seoul` 시간 차(초), 지금은 32400 | 판정 기록 칸 `period`(낮 08~22시). 판정 서버 기본값도 32400이다 |
| `trigger` | 워치 값 | `{kind: "SERVER_ACC", ts_ms: 가장 센 1초 칸의 시작, smv_g: 그 칸의 최대 크기(g)}` | AI 담당 답(5.4). 판정 서버는 `ts_ms`로 같은 사건을 고른다 |
| `user_id`, `run_id`, `wear_state`, `input_cutoff_ms` | 실음 | 그대로 | `user_id`, `run_id`는 판정 서버 기록 줄에 남는다. 나머지는 판정 서버가 읽지 않는다 |

- `wear_state`, `run_id`는 충격을 처음 찾은 묶음(`fall_impact.trigger_batch_id`)의 값이다.
- `acc.fs_hz_requested`는 첫 입력 묶음의 값이다(지금과 같음). `dt_ms`는 정렬한 표본 사이 간격(ms)이다(LLD-0051 3절, 보간 없음).
- `hr`, `screen`은 호출 시점에 DB에 있는 행을 읽는다. 심박은 지금도 `input_cutoff_ms`로 거르지 않는다.

응답 해석은 바뀌지 않는다(`FallAssessmentClient.assess`, LLD-0051 3절).

### 3.2 요청 크기와 읽기 타임아웃

| 항목 | 값 | 근거 |
| --- | --- | --- |
| 창 길이 | 315초(사건 안 첫 초와 가장 센 초가 60초 넘게 떨어진 긴 사건은 최대 375초) | 5.4 창 규칙 |
| 가속 표본 | 50 Hz × 315초 = 15,750개(최대 18,750개) | `sensor.config.acc-fs-hz: 50`. 11-25 기록의 도착률 92.9%(LLD-0205)면 그보다 적다 |
| 판정 서버 상한 | `MAX_SAMPLES = 400000` | `config.ini [FALL]`. 넘지 않는다 |
| 본문 크기(추정) | 약 0.35 MB: 가속 행 약 16 B × 15,750 ≈ 250 KB, 간격 약 3 B × 15,750 ≈ 47 KB, 기압 10 Hz 3,150개 약 38 KB, 심박 약 16 KB | 미측정. 구현 뒤 개발 서버에서 판정 기록 로그(5.5)로 확인한다 |
| 판정 서버 본문 상한 | 없음 | `app.py`가 Flask `MAX_CONTENT_LENGTH`를 두지 않는다 |
| 읽기 타임아웃 | 10초(`ai.server.read-timeout`, 심박과 같은 `aiRestTemplate`) | 바꾸지 않는다. 판정 서버의 계산 시간은 미측정이다. 넘으면 지금처럼 호출 실패로 남고 판정 기록이 없다(6절) |

### 3.3 설정(`application-sensor.yml`)

| 키 | 환경변수 | 기본 | 뜻 |
| --- | --- | --- | --- |
| `sensor.fall-ai.enabled` | `SENSOR_FALL_AI_ENABLED` | false | 기존. 꺼져 있으면 충격을 찾지도, 판정 스레드를 만들지도 않는다 |
| `sensor.fall-ai.url` | `SENSOR_FALL_AI_URL` | (빈 값) | 새. 넘어짐 판정 서버 주소. 비어 있으면 심박 판정과 같은 `ai.server.url`을 쓴다. AI 담당이 넘어짐 판정을 ver2에서 ver3 서버로 옮길 때 이 값만 준다 |
| `sensor.fall-ai.path` | `SENSOR_FALL_AI_PATH` | `/api/fall` | 기존 |
| `sensor.fall-ai.window-before-sec` | `SENSOR_FALL_AI_WINDOW_BEFORE_SEC` | **300**(지금 2) | 충격 첫 초 앞으로 넘기는 길이 |
| `sensor.fall-ai.window-after-sec` | `SENSOR_FALL_AI_WINDOW_AFTER_SEC` | 15 | 새. 가장 센 초 뒤로 넘기는 길이이자 가장 이른 호출 시각(가장 센 초 + 이 값) |
| `sensor.fall-ai.wait-max-sec` | `SENSOR_FALL_AI_WAIT_MAX_SEC` | 60 | 새. 충격 뒤 10초 가속을 기다리는 상한. **가장 센 초부터** 센다. 지나면 있는 자료로 부른다 |
| `sensor.fall-ai.late-sec` | `SENSOR_FALL_AI_LATE_SEC` | 300 | 새. 가장 센 초에서 이만큼 지나서야 부를 수 있는 사건은 부르지 않는다(9절 2번) |
| `sensor.fall-ai.server-decider-id`, `server-decider-version` | 기존 | 기존 | `ABSTAIN` 기록용(지금과 같음) |

- 15초와 60초는 AI 담당 답(「충격 15초 뒤에 부르되 … 충격 뒤 60초에 있는 것으로」)과 같다. `wait-max-sec`는 처음 초안의 「창 끝 뒤」에서 「가장 센 초 뒤」로 기준을 바꿨다.
- **「충격 뒤 10초」는 설정이 아니라 상수다**(`POST_READY_MS = 11_000`, 5.3). 판정 서버의 뒤 10초 움직임 칸 정의(`stage0_impact.POST10 = (1, 11, 8)`)에 묶인 값이라 서버가 따로 바꿀 일이 없다.
- 충격 문턱은 새 설정을 두지 않고 `sensor.config.impact-threshold-g`(1.8, 환경변수 없음)를 쓴다. 워치에 내려 보내는 값과 같은 뜻이고 판정 서버 `IMPACT_G = 1.8`과 같아야 한다.
- 사건 묶기 간격 60초(판정 서버 `MERGE_S`)와 폴링 주기 1초는 상수다.
- `FallAi` 생성자에서 `window-after-sec ≤ wait-max-sec < late-sec`가 아니면 기동하지 않는다(`Config.defaultCollectionMode` 검사와 같은 방식). 어기면 모든 사건이 기다림 없이 불리거나 부르기 전에 늦음 처리된다.

compose(8절): 이 이슈의 PR이 `docker-compose.yml`의 `environment:`에 `SENSOR_FALL_AI_URL`, `SENSOR_FALL_AI_WINDOW_AFTER_SEC`, `SENSOR_FALL_AI_WAIT_MAX_SEC`, `SENSOR_FALL_AI_LATE_SEC`를 더한다. `SENSOR_FALL_AI_ENABLED`, `_PATH`, `_WINDOW_BEFORE_SEC`, `_SERVER_DECIDER_ID`, `_SERVER_DECIDER_VERSION`은 PR #1268(#1265)이 이미 더했다.

### 3.4 판정 호출 클라이언트

판정 결과가 `ALERT`면 사건을 열고 어르신에게 확인 푸시를 보내므로 200이 아닌 응답이나 다른 본문을 판정으로 읽으면 안 된다.

- **클라이언트를 바꾼다.** 지금 `aiRestTemplate`은 요청 팩토리를 자동 감지해 의존성에 딸려 온 OkHttp를 쓰고, OkHttp는 리다이렉트를 따라간다(#1263 Codex 검수). 넘어짐 판정은 #1263과 같은 팩토리(`RestClientConfig.stage0RestTemplate`, JDK `HttpURLConnection`, POST 리다이렉트 끔, 소켓 읽기마다 시간 제한)로 만든 새 빈 `fallAiRestTemplate`을 쓴다. 시간 제한은 `ai.server.*`(연결 5초, 읽기 10초) 그대로다. 심박 판정의 `aiRestTemplate`은 이 이슈에서 바꾸지 않는다.
- **200만 판정으로 읽는다.** `postForEntity`로 받아 상태가 200이 아니면(3xx, 202 등) `IllegalArgumentException`, 4xx와 5xx는 `RestClientException`이다. 200이어도 `decision`, `decider_id`, `decider_version` 문자열이 없으면 `IllegalArgumentException`이고, `decision`이 세 값 밖이면 서비스가 거부한다. 셋 다 판정 기록 없이 실패로 센다(6절).
- 남는 한계: 읽기 시간 제한은 소켓 읽기마다 걸리므로 본문을 10초 안쪽 간격으로 조금씩 보내는 서버에는 더 오래 붙잡힐 수 있다. 판정 스레드가 전용이라 다른 알림 발송은 막지 않는다.

## 4. 데이터 모델

### 4.1 `fall_impact`(신규)

엔티티 `com.widyu.decision.FallImpact`, `BaseTimeEntity` 상속. 한 행이 판정 서버가 보는 「한 사건」(60초 안 충격 초 묶음) 하나다.

| 컬럼 | 타입 | 설명 |
| --- | --- | --- |
| `fall_impact_id` | BIGINT PK | |
| `member_id` | BIGINT NOT NULL | 회원. FK 없음(`activity_window`, `heart_baseline`과 같음) |
| `trigger_batch_id` | VARCHAR(26) NOT NULL | 이 사건을 처음 연 묶음. 판정 기록 `trigger_batch_id`, 요청의 `run_id`, `wear_state` 출처 |
| `first_over_ms` | BIGINT NOT NULL | 문턱을 넘은 가장 이른 1초 칸의 시작(epoch ms, 1000의 배수) |
| `last_over_ms` | BIGINT NOT NULL | 문턱을 넘은 가장 늦은 1초 칸의 시작 |
| `peak_ms` | BIGINT NOT NULL | 1초 칸 최대 크기가 가장 큰 칸의 시작(같으면 이른 칸) |
| `peak_mg` | INT NOT NULL | 그 칸의 최대 크기(mg, 반올림) |
| `status` | VARCHAR(16) NOT NULL | `PENDING`(부르기 전), `CALLED`(부르기로 잡음), `LATE`(늦게 알게 돼 부르지 않음) |
| `called_at_ms` | BIGINT NULL | `CALLED`로 바꾼 서버 시각 |
| `post_ready` | BOOLEAN NULL | 부를 때 충격 뒤 10초 가속이 저장돼 있었는지. `CALLED`일 때만 채운다 |
| `created_at`, `updated_at` | DATETIME(6) | |

- 인덱스 `idx_fall_impact_member_time (member_id, first_over_ms)`: 합칠 사건 찾기. `idx_fall_impact_status_peak (status, peak_ms)`: 폴링.
- `status`는 `@Enumerated(STRING)` + `@JdbcTypeCode(VARCHAR)` + `length = 16`, CHECK 제약 없음(LLD-0155).
- 판정 결과는 이 표에 두지 않는다. 결과는 `decision_record`(`trigger_batch_id`로 이어진다)와 `incident`에 있다.
- 탈퇴 30일 뒤 삭제에 `FALL_IMPACT("fall_impact", "member_id = :memberId")`를 더한다. FK가 없어 순서 제약은 없다.

### 4.2 `decision_record` 칸 둘(신규, 낙상 행만)

| 컬럼 | 타입 | 설명 |
| --- | --- | --- |
| `fall_peak_ms` | BIGINT NULL | 판정한 사건의 가장 센 1초 칸 시작(= 요청 `trigger.ts_ms`) |
| `fall_post_ready` | BOOLEAN NULL | 부를 때 충격 뒤 10초 가속이 저장돼 있었는지(`fall_impact.post_ready`와 같은 값) |

- **기다린 시간은 `input_cutoff_ms − fall_peak_ms`다.** `input_cutoff_ms`가 호출 시각이라 따로 칸을 두지 않는다.
- 심박 행은 두 칸 모두 null이다. 같은 V21에서 `ALTER TABLE decision_record ADD COLUMN` 두 개를 한다.
- 판정 기록에 두는 이유: AI 담당은 기다린 시간을 「기록」에 남기라고 했고, 판정 근거는 판정 기록 행에 두는 것이 기존 구조다(LLD-0053의 심박 근거 칸 `hr_*`, `reason`). 회차 내보내기는 `decision_record`를 읽고 `fall_impact`는 읽지 않는다.

## 5. 처리 흐름

### 5.1 충격 찾기 — 수신 스레드, `SensorBatchService.ingestImu` 저장 직후

지금의 `assessImpact(savedBatch)`(트리거가 있을 때 판정을 동기로 부르는 훅)를 `fallAssessmentService.detect(savedBatch, request.clock(), request.acc())` 호출로 바꾼다. `try/catch(Exception)`으로 감싸 WARN(회원 ID, 묶음 ID, 예외 클래스명)만 남기고 ACK는 그대로 `STORED`다. 판정 서버 호출과 S3 읽기는 더 이상 수신 스레드에서 하지 않는다.

1. 스위치가 꺼져 있거나, 스트림이 `imu_watch`가 아니거나, 가속이 없으면 끝.
2. 메모리에 있는 가속(mg 정수 n×3)을 한 번 돈다. 표본 시각은 `anchor_epoch_ms + floorDiv(t0 + 누적 dt − anchor_elapsed_ns, 1e6)`(`ActivityStateService.sumByWindow`와 같은 식), 1초 칸은 `floorDiv(시각, 1000) × 1000`이다. 판정 서버도 UTC 정수 초로 칸을 나누므로(`sec_cells`, `s0 = floor(첫 표본 초)`) 칸 경계가 같다.
3. 크기의 제곱 `x² + y² + z²`(double, `ActivityStateService`와 같이 넘침을 피함)이 `(문턱 g × 1000)²` 이상인 표본의 칸을 모아 `first_over`, `last_over`, `peak`(최대 크기 칸, 같으면 이른 칸), `peak_mg`를 구한다. 판정 서버의 「1초 칸 최대 ‖a‖ ≥ 1.8 g(같음 포함)」과 같은 조건이다.
4. 넘은 칸이 없으면 끝. DB를 건드리지 않는다. 대부분의 묶음은 여기서 끝난다.
5. 있으면 5.2로 간다.

옛 워치 앱이 `trigger`를 보내도 판정 시작 조건으로 쓰지 않는다(11-19 팀 결정). 워치 문턱은 같은 1.8 g이므로 같은 가속으로 서버가 찾는다. 서버가 못 찾는 충격이면 판정 서버도 창에서 사건을 찾지 못해 `NO_ALERT`(`trigger_path=no_impact`)를 낸다(`judge.judge`). 받은 값은 지금처럼 `sensor_batch.trigger_*`에 남는다.

### 5.2 한 사건으로 묶기 — 짧은 트랜잭션

`TransactionTemplate`(선례 `ActivityStateService.write`)으로 한 트랜잭션에서:

1. `memberRepository.findByIdForUpdate(memberId)`로 회원 행을 잠근다. 같은 회원의 충격 묶기를 줄 세운다(WS와 REST 동시 전송, 재전송 계보 묶음 동시 저장). 없는 `fall_impact` 행을 잠금 조회하면 빈자리 잠금끼리 INSERT에서 교착할 수 있어(#1093) 회원 행을 잠근다(선례 `IncidentService.attachOrOpen`).
2. 겹치는 사건을 찾는다: `first_over_ms ≤ last_over + 60초` 그리고 `last_over_ms ≥ first_over − 60초`, `first_over_ms` 오름차순. 판정 서버의 묶기(넘은 초 사이가 60초 이하면 한 사건)와 같다. 상태는 보지 않는다(`CALLED`, `LATE` 사건에 다시 온 충격도 합친다). 찾은 행은 쓰기 잠금으로 읽는다(`@Lock(PESSIMISTIC_WRITE)`). 잠금 없이 읽으면 그 사이 폴링이 `CALLED`로 바꾼 행을, 합치기의 엔티티 UPDATE가 읽어 둔 `PENDING`으로 되돌려 같은 사건을 두 번 부른다. 이 트랜잭션은 READ COMMITTED라 빈자리 잠금이 없고, 회원 행 잠금 뒤에만 사건 행을 잠가 잠금 순서가 한 방향이다(폴링은 사건 행 하나만 잠근다).
3. 있으면 가장 이른 행 하나에 합친다: `first_over_ms = min`, `last_over_ms = max`. 그 행이 `PENDING`이고 `peak_mg`가 더 크거나, 같은 크기에 `peak_ms`가 더 이르면 `peak_ms`, `peak_mg`를 바꾼다(같으면 이른 칸이라는 규칙이 도착 순서와 무관하게 지켜진다). 이미 부른 행은 판정 기록의 가장 센 초와 어긋나지 않게 가장 센 초를 두고 범위만 넓힌다(뒤 충격이 새 사건을 열지 않게). 새 행을 만들지 않는다. 한 묶음이 두 사건을 잇는 경우에도 두 행을 하나로 합치지는 않는다(한계, 8절).
4. 없으면 새 행을 넣는다. `지금 − peak > late-sec`이면 `LATE`, 아니면 `PENDING`이다.

같은 `batch_id` 재전송은 `sensor_batch` UK에서 `DUPLICATE`로 끝나 여기 오지 않는다(지금과 같음). 새 `batch_id` 재전송은 같은 표본이라 같은 칸이 나오고 2번에서 합쳐진다. 도착 순서나 도착 시각과 무관하게 표본 시각으로 묶으므로, 하루 뒤 온 재전송도 새 사건을 만들지 않는다.

### 5.3 부를 때 정하기 — 전용 단일 스레드, 1초 간격

공용 `@Scheduled` 스케줄러(`SchedulerConfig`, 스레드 수 = CPU 수)를 쓰지 않는다. 그곳에서 FCM 발송이 1초마다 도는데, 판정 한 번은 S3 원문 읽기와 판정 서버 호출(최대 10초) 동안 스레드를 쥐어 위급 알림 발송을 밀 수 있다. #1263의 `Stage0Sender`(LLD-0220)와 같이, 스위치가 켜져 있을 때만 `@PostConstruct`에서 전용 단일 스레드 실행기(`Executors.newSingleThreadScheduledExecutor`, 데몬 스레드 이름 `fall-assess`)를 만들고 `scheduleWithFixedDelay`로 1초마다 `pollDue()`를 돌리며, `@PreDestroy`에서 `shutdownNow()`한다. 구현은 #1263 병합본의 방식을 그대로 따른다. 스위치가 꺼져 있으면 스레드를 만들지 않는다. 한 스레드라 폴링과 판정이 겹치지 않고, 판정이 길어지면 다음 폴링이 그만큼 늦는다(5.6).

`pollDue()`:

1. `status = PENDING` 이고 `peak_ms ≤ 지금 − window-after-sec`인 행을 `peak_ms` 순으로 읽는다(가장 센 초 + 15초가 지난 사건).
2. 행마다:
   - `지금 − peak_ms > late-sec`이면 `PENDING → LATE` 조건부 UPDATE, 부르지 않는다. INFO(회원 ID, 사건 ID). 조건에 폴링이 읽은 `peak_ms`를 넣어, 읽은 뒤 더 센 충격이 합쳐졌으면 0건이고 다음 폴링이 다시 본다.
   - 아니면 **충격 뒤 10초 가속이 저장됐는지**(`ready`)를 본다(아래). `ready`이거나 `지금 ≥ peak_ms + wait-max-sec`이면 부른다. 둘 다 아니면 다음 폴링에 다시 본다.
3. 부를 행은 먼저 `PENDING → CALLED`(`called_at_ms = 지금`, `post_ready = ready`) 조건부 UPDATE로 잡는다. 조건은 `PENDING`이고 `peak_ms`, `peak_mg`, `first_over_ms`가 폴링이 읽은 값과 같을 것이다(요청의 창과 `trigger.smv_g`가 이 셋에서 나온다). 읽은 뒤 더 센 충격이 합쳐져 창이 달라졌으면 옛 창으로 부르지 않는다. 갱신 0건이면 넘어가고 다음 폴링이 새 값으로 다시 본다. 잡은 뒤 5.4를 부른다. 판정 도중 서버가 죽으면 그 사건은 `CALLED`로 남고 판정 기록이 없다. 두 번 부르는 것보다 한 번 놓치는 쪽을 고른다(확인 푸시 중복 방지).
4. 행 하나의 실패는 WARN만 남기고 다음 행으로 간다.

**「충격 뒤 10초 가속이 다 와 있다」의 판단.** 판정 서버의 뒤 10초 움직임 칸은 가장 센 초 칸 `e`의 다음 칸부터 10칸, `[e + 1초, e + 11초)`를 보고 그중 8칸 이상에 자료가 있어야 값이 생긴다(`stage0_impact.POST10 = (1, 11, 8)`). `peak_ms`가 칸 `e`의 시작이므로 서버는 `peak_ms + 11초`까지를 「충격 뒤 10초」로 본다(`POST_READY_MS = 11_000`). 지금 저장 구조에서 표본 단위 도착은 S3 원문에만 있고 `sensor_batch` 행에는 묶음의 측정 구간(`measured_at_start_ms`, `measured_at_end_ms`)만 있다. 그래서 다음 조건 하나로 본다.

- 같은 회원의 `imu_watch` 묶음 가운데 `peak_ms − 20초 ≤ measured_at_start_ms ≤ peak_ms + 11초`이고 `measured_at_end_ms ≥ peak_ms + 11초`이며 가속 표본이 있는(`acc_n > 0`) 행이 있다. 곧 `peak_ms + 11초` 시점을 걸친 묶음이다. 충격 뒤 구간을 건너뛰고 한참 뒤에 다시 재기 시작한 묶음은 세지 않는다. 묶음 경계가 꼭 그 시점의 표본 사이(20 ms)에 놓이면 걸친 묶음이 없어 60초까지 기다린다(`SensorBatchRepository.existsFallPostAcc`). 자이로만 담은 묶음(`gyro_backfill`)이 그 시각을 덮어도 가속이 도착한 것이 아니다. 인덱스 `(member_id, stream, measured_at_start_ms)`로 가장 센 초 20초 앞부터만 훑는다. 20초는 5.6절의 묶음 길이 상한과 같다.
- 뜻: `peak_ms + 11초`를 넘어선 구간을 잰 워치 묶음이 이미 저장됐다. 워치 묶음은 측정 순서대로 올라오므로 그 앞 묶음들도 저장됐다고 본다. 가운데 묶음 하나가 늦거나 빠진 경우는 가리지 못한다(한계, 8절). 표본 수까지 세려면 묶음마다 원문을 읽어야 해서 이 판단에 쓰지 않는다.

**정리하면 부르는 시각은**: 가장 센 초 + 15초가 지났고 충격 뒤 10초 가속이 저장돼 있으면 그다음 폴링(최대 1초 뒤). 아니면 기다리다 가장 센 초 + 60초가 지난 첫 폴링에서 있는 자료로 부른다. 그 사이 자료가 도착하면 그때 부른다. 부를 수 있게 된 시각이 가장 센 초 + 300초를 넘으면 부르지 않는다. 나중에 자료가 더 와도 다시 부르지 않는다. 기다린 시간과 `ready` 여부는 4.2절대로 남는다.

**대기를 DB 행으로 둔 이유**: 개발 서버는 develop push마다 다시 배포되고, ACK를 받지 못한 묶음은 새 `batch_id`로 다시 올 수 있다. 메모리 타이머와 메모리 중복 기억은 재시작 때 대기 중인 판정을 잃고, 재시작 뒤 도착한 재전송에 같은 충격을 다시 부른다. DB 행과 폴링은 이 둘을 한 표로 해결하고 기존 방식(`IncidentTimeoutScheduler`, 내보내기 큐 `run_export`)과 같다. 대가는 표 하나와 1초 폴링(대기 행이 없으면 인덱스 조회 한 번)이다.

### 5.4 요청 조립과 호출 — `FallAssessmentService.assess(FallImpact, boolean ready)`

지금의 `assessAfterImpact(SensorBatch)`를 대신한다. 트랜잭션 없음(지금과 같음).

1. `trigger_batch_id`로 충격 묶음을 읽는다(`findByBatchId`). 회원, `run_id`, `wear_state`를 여기서 얻는다.
2. `input_cutoff_ms = 지금`. `window_start = max(first_over_ms, peak_ms − 60초) − window-before-sec`, `window_end = peak_ms + window-after-sec`. 5.3이 `peak_ms ≤ 지금 − window-after-sec`인 행만 넘기므로 `window_end ≤ input_cutoff_ms`가 늘 성립한다. 기존 인과성 검사(`save`의 `windowEnd > inputCutoff` 예외)는 그대로 둔다. 가장 센 초 + 60초에 불러도 창 끝은 + 15초 그대로다.
3. 입력 묶음: `findFallInputBatches(memberId, ["imu_watch"], window_start, window_end, input_cutoff_ms)`. `persisted_at_ms ≤ input_cutoff_ms`(그 시각까지 저장된 묶음만) 의미는 그대로다.
4. 창 안에 가속 표본이 하나도 없으면(입력 묶음이 없거나 모두 창 밖) 지금처럼 판정 서버를 부르지 않고 `ABSTAIN_INSUFFICIENT_INPUT`을 기록한다(4.2절 두 칸도 채운다).
5. 묶음마다 S3 원문을 **한 번** 내려받아 `acc`와 `baro`를 함께 읽는다. 시각 환산은 충격 찾기와 같은 `anchor_epoch_ms + floorDiv(경과 − anchor_elapsed_ns, 1e6)`이다(지금 `axis()`의 나눗셈 버림과는 음수 차이에서만 다르다). 창 밖 표본은 버리고 시각순으로 정렬해 `t0_ms`, `dt_ms`, 값 배열을 만든다. 같은 시각 표본(재전송 계보)은 처음 하나만 둔다(판정 서버 `acc_clean`과 같음). 기압이 하나도 없으면 `baro` 키를 뺀다.
6. 심박: 지금 쿼리 그대로 창 안 `heart_rate_event`.
7. 화면 기록: `deviceEventRepository.findByMemberIdAndOccurredAtMsBetweenOrderByOccurredAtMsAsc(memberId, window_start, window_end)`(기존 메서드, 인덱스 `(member_id, occurred_at_ms)`)에서 `source = "watch"`이고 `kind`가 `SCREEN_ON`, `SCREEN_OFF`인 행만 `{ts_ms: occurred_at_ms, on: kind == SCREEN_ON}`으로 바꾼다. 한 건도 없으면 `screen` 키를 뺀다. 화면 기록은 연구 수집 모드에서만 오므로(LLD-0129) 평소에는 키가 없다.
8. `local_offset_s`: `ZoneId.of("Asia/Seoul")`의 `peak_ms` 시점 시간 차(초).
9. `trigger`: `{kind: "SERVER_ACC", ts_ms: peak_ms, smv_g: peak_mg / 1000.0}`(AI 담당 답).
10. `fallAssessmentClient.assess(본문)`. 결과 처리, 판정 기록, 사건 열기는 지금 `save`, `openIncident` 그대로다. `trigger_batch_id`는 `fall_impact.trigger_batch_id`이고, `fall_peak_ms = peak_ms`, `fall_post_ready = ready`를 함께 저장한다.

**`trigger`를 싣는 이유(AI 담당 답과 같음)**: 창이 315초라 앞선 다른 사건이 같은 창에 들어갈 수 있다. 예를 들어 사건 A(t)와 사건 B(t + 90초)는 60초 규칙으로 서로 다른 사건이다. B의 창 `[t − 210초, t + 105초]`에는 A가 들어가고, A는 뒤 칸까지 창에 있어 B보다 점수가 높게 나올 수 있다. `trigger`가 없으면 판정 서버는 점수가 가장 높은 사건을 고르므로 B를 부른 판정이 A를 다시 `ALERT`로 낼 수 있다.

**`ts_ms`를 1초 칸의 시작으로 둔 이유(판정 서버 코드로 확인).** 판정 서버는 사건마다 가장 센 초를 `peak_t_ms = (s0 + ep) × 1000`, 즉 그 1초 칸의 시작으로 잡는다(`emerg_fields.records`의 `t_peak = s0 + ep`, `judge.score_events`). `judge.pick`은 `|peak_t_ms / 1000 − trigger.ts_ms / 1000|`이 가장 작은 사건을 고르고, 그 거리가 `TRIGGER_MATCH_S`(60초) 이하일 때만 받는다. 서로 다른 두 사건은 넘은 초 사이가 60초를 넘으므로 가장 센 초끼리도 60초 넘게 떨어진다. 그래서 `ts_ms`를 칸의 시작으로 두든 칸 안 가장 센 표본의 시각(칸 시작 + 0~999 ms)으로 두든 같은 사건이 뽑힌다. 서버는 판정 서버의 `peak_t_ms`와 정확히 같은 값(거리 0)인 칸의 시작을 쓴다. `kind`, `smv_g`는 판정 서버가 읽지 않는다(`judge.parse`).

### 5.5 기록과 사건

- 판정 기록은 `decision_record`에 한 줄. **회차 밖(`run_id` null) 묶음의 충격도 판정 행을 남긴다**(`FallAssessmentService.save`에 회차 확인이 없음). 심박은 회차 안에서만 판정 행을 만든다(backend/CLAUDE.md `decision` 절). 이 LLD는 이 차이를 바꾸지 않는다.
- 낙상 행에는 4.2절 두 칸을 채운다. 회차 내보내기 `decisions.jsonl`은 그 줄의 `evidence` 객체에 `fall_peak_ms`, `fall_post_ready`를 싣는다(`RunExportAssembler.putEvidence`). 지금 `evidence`는 심박 값이나 사유가 있는 행에만 붙고 「낙상 행에는 없다」는 주석이 있는데, 낙상 행도 붙도록 바꾼다. 기다린 시간은 같은 줄의 `input_cutoff_ms − evidence.fall_peak_ms`로 읽는다.
- `ALERT`면 `IncidentService.openForAlert(record, FALL_SUSPECTED)`가 사건을 열고 어르신에게 확인 푸시를 보낸다(지금과 같음). 사건은 판정 ID로 한 건이므로, 한 사건에 판정이 한 번이면 사건과 확인 푸시도 한 번이다.
- 지표 `sensor.fall.assess{result}`가 결과마다 하나씩 센다. `result`는 판정 값을 소문자로 바꾼 `alert`, `no_alert`, `abstain_insufficient_input`과 `failed`(호출 실패, 응답 거부, 조립 예외), `late`(늦음 처리)다.
- 판정 기록 로그(`낙상 판정 기록: memberId, decisionId, output, batchCount`)에 조립 시간(ms), 가속 표본 수, 기다린 시간(ms), `ready`를 더한다. 원시 센서값과 판정 사유는 남기지 않는다(정책 1.6.7). 3.2절과 5.6절의 미측정 값을 개발 서버에서 이 로그로 잰다.

### 5.6 비용과 감수하는 한계

| 항목 | 값 | 올릴 조건과 방법 |
| --- | --- | --- |
| 시각 환산 공유 | 충격 찾기는 `ActivityStateService.sumByWindow`와 같은 식(ms, `floorDiv`)을 자기 메서드에 둔다. #1263 버퍼(`Stage0SampleBuffer.addAcc`)는 같은 원값을 마이크로초로 바꾸는 private 메서드이고, #1263이 리뷰 중이라 그 파일을 고치지 않았다(LLD-0220 8.3의 재사용 약속을 이 이슈에서 지키지 않은 이유) | 세 곳 중 하나의 식이 바뀌면 `SensorBatchRequest.Clock`에 epoch 환산 메서드 하나를 두고 세 곳이 쓴다 |
| 판정 한 번의 S3 GET | 창 안 워치 묶음 수. 설정은 1초 묶음(`sensor.config.batch-sec: 1`)이라 최대 약 315개, 11-25 워치 기록은 3시간 12분에 묶음 5,891개(LLD-0205, 초당 약 0.5개)라 약 160개. 재전송 계보 묶음이 있으면 그만큼 는다. 지금 코드는 폰 묶음까지 넣고 묶음마다 두 번(가속, 자이로) 받아 같은 창이면 약 4배다 | GET 하나의 지연은 미측정. 개발 서버 조립 시간이 3초를 넘거나 하루 충격 수(9절 5번)가 많으면, 묶음 GET을 작은 풀로 병렬로 하거나 최근 6분 워치 가속을 메모리에 둔다 |
| 수신 스레드 비용 | 표본 한 번 순회. 충격 묶음만 짧은 트랜잭션 하나(회원 행 잠금, 조회 하나, 쓰기 하나) | 충격이 잦아 회원 행 잠금 대기가 보이면 묶기를 폴링 쪽으로 옮긴다 |
| 폴링 | 1초마다 `(status, peak_ms)` 인덱스 조회 한 번, 대기 행마다 도착 확인 한 번 | 없음 |
| 판정 스레드 | 전용 단일 스레드라 공용 스케줄러를 막지 않는다. 판정 한 번(S3 읽기 + 최대 10초)이 끝날 때까지 다른 회원의 대기 사건은 기다린다 | 여러 회원의 충격이 몰려 대기 사건의 호출이 가장 센 초 + 60초를 넘겨 늦어지면 스레드를 늘린다(조건부 UPDATE가 있어 중복 호출은 없다) |
| 입력 묶음 조회 | 지금 `findFallInputBatches`는 인덱스 칸 `measured_at_start_ms`에 상한(`≤ window_end`)만 있어 그 회원 워치 묶음의 처음부터 훑는다. 보관 기간 정리가 `dry-run`이라 행이 계속 쌓인다 | 이 LLD에서 `measured_at_start_ms ≥ window_start − 20초` 하한을 더한다. 20초는 묶음 한 축 최대 1,000표본(`SensorBatchValidator.MAX_SAMPLES`) × 50 Hz 간격이다. 그보다 길게 걸친 묶음은 창 앞쪽 표본 몇 초를 잃는다 |

## 6. 예외 / 에러 처리

새 ErrorCode 없음. 판정은 센서 묶음 저장의 부수 작업이라 어떤 실패도 저장과 ACK를 막지 않는다(ADR-0033 결정 5).

| 상황 | 결과 |
| --- | --- |
| 충격 찾기, 사건 묶기 실패(DB 오류, 잠금 대기 초과) | WARN(회원 ID, 묶음 ID, 예외 클래스명), ACK `STORED`. 같은 사건의 다음 묶음이 다시 찾는다. 그 사건의 마지막 묶음이었으면 그 충격은 판정되지 않는다 |
| 폴링 한 번 전체가 예외 | WARN(예외 클래스명). 실행기 작업이 예외로 끝나면 `scheduleWithFixedDelay`가 다음 실행을 멈추므로 `pollDue()`는 모든 예외를 잡는다 |
| 충격 묶음 행을 못 찾음(호출 시점) | WARN, 사건은 `CALLED`로 남고 판정 기록 없음 |
| 창에 가속 묶음 없음 | `ABSTAIN_INSUFFICIENT_INPUT` 기록(지금과 같음) |
| S3 읽기 실패, 원문 파싱 실패 | WARN(예외 클래스명), 판정 기록 없음. 다시 부르지 않는다 |
| 판정 서버 호출 실패, 타임아웃, 응답 형식 오류, 세 값 밖 결정 | 지금과 같다. WARN, 판정 기록 없음(ADR-0033 결정 2). 사건은 `CALLED` |
| 판정 서버에 `/api/fall`이 없음(404, 옛 이미지) | 호출 실패와 같다. 충격 사건마다 WARN 한 줄(`낙상 AI 호출 실패: memberId, impactId, errorType=NotFound, status=404`)과 `sensor.fall.assess{result=failed}` 하나가 남고, 사건은 `CALLED`로 남아 다시 부르지 않는다. 그래서 옛 이미지에 스위치를 켜도 실패가 충격 수만큼만 쌓이고 재시도 폭주는 없다. 8절 배포 선행 조건 |
| 인과성 위반(`window_end > input_cutoff_ms` 등) | 지금과 같다. 예외를 잡아 WARN, 판정 기록 없음 |
| 사건 열기 실패 | 지금과 같다. 판정 기록은 남고 WARN |
| 서버가 판정 도중 종료 | 사건은 `CALLED`, 판정 기록 없음. 재시작 뒤 다시 부르지 않는다 |
| 서버가 대기 중에 종료 | 행이 `PENDING`으로 남고 재시작 뒤 폴링이 5.3 규칙대로 부르거나 `LATE`로 둔다 |

로그에 가속, 기압, 심박 값과 판정 서버 응답 본문을 남기지 않는다. 식별자, 건수, 시간, 예외 클래스명만 남긴다.

## 7. 인수조건 (Acceptance Criteria)

테스트는 backend/CLAUDE.md 테스트 규칙(BDDMockito, AAA, 상태 검증, 한글 메서드명)을 따른다. 「MySQL」 표시는 기존 `*MySqlTest`처럼 일회용 MySQL에서 돈다.

충격 찾기와 묶기
- [x] 스위치가 꺼져 있으면 1.8 g를 넘는 워치 묶음도 `fall_impact` 행을 만들지 않고, 판정 스레드를 만들지 않는다.
- [x] `trigger`가 없는 워치 묶음에서 한 1초 칸의 최대 크기가 1.8 g 이상이면 `PENDING` 행 하나가 생기고 `first_over_ms`, `last_over_ms`, `peak_ms`가 1초 칸 시작, `peak_mg`가 그 칸 최대 크기다. 정확히 1.8 g(1800 mg)도 포함한다.
- [x] 최대 크기가 1.8 g 미만인 묶음은 행을 만들지 않는다.
- [x] `imu_phone` 묶음은 크기와 무관하게 행을 만들지 않는다.
- [x] 옛 앱의 `trigger`만 있고 가속이 1.8 g 미만인 묶음은 행을 만들지 않고, `trigger_*` 칸은 지금처럼 저장된다.
- [x] 기존 사건의 마지막 충격 초에서 60초 안(60초 포함)의 충격은 새 행 없이 그 행의 범위와 가장 센 초를 넓힌다. 61초 뒤의 충격은 새 행이다.
- [x] 새 `batch_id`로 다시 보낸 같은 묶음(재전송 계보)은 원 묶음의 사건이 `CALLED`든 `PENDING`이든 새 행을 만들지 않는다.
- [x] (MySQL) 같은 충격을 담은 서로 다른 `batch_id` 묶음 둘을 두 스레드에서 동시에 수신하면(WS와 REST 동시 재전송) `fall_impact` 행이 하나다.
- [x] 충격 찾기나 묶기가 예외를 던져도 수신 결과는 `STORED`이고 묶음 행이 저장된다. (`SensorBatchServiceTest` 296행 근처 충격 훅 테스트를 이 동작으로 바꾼다.)

부르는 시점
- [x] 가장 센 초 + 15초가 지나지 않은 사건은 충격 뒤 10초 가속이 있어도 부르지 않는다.
- [x] 가장 센 초 + 15초가 지났고 `measured_at_end_ms ≥ peak_ms + 11초`인 워치 묶음이 저장돼 있으면 다음 폴링에서 한 번 부르고, 행이 `CALLED`, `post_ready = true`가 된다.
- [x] 그런 묶음이 없으면 가장 센 초 + 60초 전에는 부르지 않고, 지난 뒤 첫 폴링에서 있는 자료로 부르며 `post_ready = false`다.
- [x] 기다리는 사이 그런 묶음이 저장되면 가장 센 초 + 60초를 기다리지 않고 그다음 폴링에서 부른다.
- [x] 충격 뒤 시각을 덮는 묶음이 가속 없이 자이로만 담았거나, 충격 뒤 구간을 건너뛰고 `peak_ms + 11초` 뒤에 시작했으면 도착으로 보지 않는다.
- [x] 폴링이 읽은 뒤 더 센 충격이 합쳐진 사건은 옛 값으로 `CALLED`도 `LATE`도 되지 않고 `PENDING`으로 남는다.
- [x] 크기가 같은 충격이 늦은 것부터 도착해도 가장 센 초는 이른 쪽이다.
- [x] 폴링이 읽은 뒤 같은 초에 더 센 표본이 합쳐진 사건도 옛 크기로 `CALLED`가 되지 않는다.
- [x] 가장 센 초에서 300초 넘게 지나서야 알게 된(늦게 도착한) 충격은 `LATE`로 남고 부르지 않는다. 대기 중이던 사건도 폴링 시점에 300초가 넘었으면 `LATE`다.
- [x] `PENDING` 행을 직접 넣고 새 서비스 인스턴스에서 폴링하면 그 사건을 부른다(재시작 뒤 대기 유지).
- [x] 이미 `CALLED`인 행은 다시 부르지 않는다. 조건부 UPDATE가 0건이면 부르지 않는다.
- [x] 한 사건에 충격 묶음, 재전송 묶음, 60초 안 재충격 묶음이 모두 와도 판정 서버 호출, `decision_record`, `incident`, 확인 푸시가 각각 한 번이다.
- [x] 판정은 공용 `scheduling-` 스레드가 아니라 전용 스레드(`fall-assess`)에서 돈다. 폴링 한 번이 예외를 던져도 다음 폴링이 돈다.
- [x] 판정 서버가 404(옛 이미지), 5xx, 200이 아닌 상태, 판정 칸 없는 본문을 돌려주거나 리다이렉트하면 판정 기록과 사건이 없고 실패로 센다. 리다이렉트를 따라가지 않는다(`FallAssessmentClientTest`).
- [x] `sensor.fall-ai.url`이 있으면 그 주소, 비어 있으면 `ai.server.url`로 부른다.
- [x] `window-after-sec ≤ wait-max-sec < late-sec`가 아니면 기동하지 않는다.

요청 본문
- [x] 창이 `[첫 초 − 300초, 가장 센 초 + 15초]`이고, 첫 초가 가장 센 초보다 60초 넘게 이르면 `[가장 센 초 − 360초, 가장 센 초 + 15초]`다. 가장 센 초 + 60초에 불러도 창 끝은 + 15초다.
- [x] `acc`에는 창과 겹치는 워치 묶음의 창 안 표본만 시각순으로 들어가고 폰 묶음 표본은 없다. `gyro` 키가 없다. (`FallAssessmentServiceTest` 「가속도 두 배치가 있으면 AI 요청과 인과성 필드를 남긴다」의 `gyro` null 단언을 키 없음으로 바꾼다.)
- [x] 입력 묶음마다 S3 원문을 한 번만 내려받는다.
- [x] 기압이 있는 묶음이면 `baro`가 `{t0_ms, dt_ms, hpa}`로 실리고 `dt_ms` 길이가 `hpa` 길이 − 1이다. 기압이 없으면 `baro` 키가 없다.
- [x] 창 안에 워치 `SCREEN_ON`, `SCREEN_OFF` 기록이 있으면 `screen`이 `[{ts_ms, on}]`로 실리고, 폰 화면 기록과 다른 종류 기록은 빠진다. 없으면 `screen` 키가 없다.
- [x] `local_offset_s`가 32400이고, `trigger`가 `{kind: "SERVER_ACC", ts_ms: peak_ms, smv_g: peak_mg / 1000}`이다.
- [x] 창 안 심박이 `{bpm, ts_ms, accuracy}`로 실린다(지금과 같음).

기록과 인과성, 실패
- [x] 낙상 판정 기록에 `fall_peak_ms = peak_ms`, `fall_post_ready`가 부를 때의 도착 여부로 남고, `input_cutoff_ms − fall_peak_ms`가 기다린 시간이다. `ABSTAIN`도 같다. 심박 판정 기록은 두 칸이 null이다.
- [x] 회차 내보내기 `decisions.jsonl`의 낙상 줄 `evidence`에 `fall_peak_ms`, `fall_post_ready`가 실린다. 심박 줄의 `evidence`는 지금과 같다.
- [x] 판정 기록의 `feature_support_end_ms ≤ input_cutoff_ms ≤ decision_at_ms`이고 `model_available_at_server_max_ms ≤ decision_at_ms`다. 입력 묶음은 `persisted_at_ms ≤ input_cutoff_ms`인 것뿐이다.
- [x] 창에 가속 묶음이 없으면 판정 서버를 부르지 않고 `ABSTAIN_INSUFFICIENT_INPUT`을 기록한다(지금과 같음).
- [x] 판정 서버 호출이 실패하면 판정 기록이 없고 사건은 `CALLED`로 남아 다시 부르지 않는다.
- [x] `ALERT`면 사건이 열리고, `NO_ALERT`면 열리지 않는다(지금과 같음).
- [x] 회차가 없는 충격 묶음도 판정 기록을 남긴다(지금 동작 고정).

마이그레이션과 공통
- [x] 빈 MySQL에 V1~V21을 모두 적용하면 Hibernate validate를 통과한다(`FlywayMigrationMySqlTest`).
- [x] 탈퇴 30일 뒤 삭제가 그 회원의 `fall_impact` 행을 지운다.
- [x] `docker-compose.yml`의 앱 `environment:`에 새 키 넷(`SENSOR_FALL_AI_URL` 포함)이 있다.
- [x] `./gradlew :backend:widyu-api:test`가 통과한다.
- [x] 로컬에서 AI 저장소 main(`71b7258`)의 `HearRate_ver2/Dockerfile`로 만든 판정 서버에 실제 서비스 경로(전용 클라이언트 포함)로 합성 충격(315초 창, 가속 15,751개, 기압 3,151개, 워치 화면 켜짐 하나)을 보내면 400이 아니라 200으로 판정이 돌아오고(본문 285,478 B, 왕복 538 ms), 판정 서버가 `trigger.ts_ms`와 같은 가장 센 초의 사건을 고르며(`trigger_path=emerg_layer`, `peak_t_ms = trigger.ts_ms`) 기압 칸과 화면 기록 칸을 읽는다(2026-12-13, S3와 DB는 목, 임시 테스트는 지웠다).
- [ ] 개발 서버에서 판정 서버를 `/api/fall`이 있는 이미지로 바꾸고 스위치를 켠 뒤, 실제 충격(손목을 세게 내림) 한 번에 판정 기록 한 줄이 남고 로그의 조립 시간, 가속 표본 수, 기다린 시간을 기록한다(배포 뒤).

## 8. 영향 범위 / 마이그레이션

- **스키마**: `V21__fall_impact.sql`(V21 예약, 현재 최신 V20). 새 표 `fall_impact`와 `decision_record`의 nullable 칸 둘(`fall_peak_ms`, `fall_post_ready`). dev와 prod는 `ddl-auto: validate`라 Flyway가 먼저 만든다. 기존 행은 두 칸이 null이다.
- **고칠 파일**
  - widyu-domain: `decision/FallImpact.java`(신규), `decision/DecisionRecord.java`(칸 둘)
  - `decision/repository/FallImpactRepository.java`(신규): 겹치는 사건 조회(`@Query` JPQL), 폴링 조회(메서드 이름 쿼리), `PENDING`에서 바꾸는 조건부 UPDATE 둘
  - `decision/application/FallAssessmentService.java`: `detect`, `pollDue`, `assess`로 개편, 전용 실행기 시작과 종료, 요청 조립 변경
  - `sensor/application/SensorBatchService.java`: 저장 직후 훅 한 줄(`assessImpact` → `detect`). **#1263이 같은 구간에 훅 한 줄을 더하므로 이 이슈 구현은 #1263 병합 뒤 시작한다.**
  - `sensor/repository/SensorBatchRepository.java`: `findFallInputBatches` 하한 추가, 충격 뒤 10초 도착 확인 메서드
  - `run/application/RunExportAssembler.java`: 낙상 줄 `evidence`
  - `decision/application/FallAssessmentClient.java`: 주소 선택, 200 확인, 전용 클라이언트. `global/config/RestClientConfig.java`: `fallAiRestTemplate` 빈 하나(#1263이 만든 팩토리 메서드를 그대로 부른다)
  - `docs/erd/ERD-0001-initial-domain.md`: `fall_impact` 인덱스, `decision_record` 칸, 마이그레이션 이력
  - `global/properties/SensorProperties.java`(`FallAi`에 네 필드와 생성자 검사), `application-sensor.yml`. **#1263, #1265도 센서 설정을 더해 겹칠 수 있다.**
  - `docker-compose.yml`: 앱 `environment:`에 `SENSOR_FALL_AI_URL`, `SENSOR_FALL_AI_WINDOW_AFTER_SEC`, `SENSOR_FALL_AI_WAIT_MAX_SEC`, `SENSOR_FALL_AI_LATE_SEC`. 기존 `SENSOR_FALL_AI_*` 다섯 키는 PR #1268(#1265)이 더했다. 병합 순서에 따라 rebase한다.
  - `retention/application/WithdrawnMemberPurgeStep.java`: `FALL_IMPACT` 한 줄
  - 테스트: `FallAssessmentServiceTest`(진입점과 요청 단언 변경), `SensorBatchServiceTest`(충격 훅), `SensorBatchBaroTest`(목 대상 메서드 이름), `RunExportAssemblerTest`(낙상 줄 `evidence`), `FallAi` 생성자를 쓰는 `HeartRateBatchServiceTest`, `SensorConfigFixture`, `RunExportFixture`, 신규 `FallImpactFlowTest`(H2), `FallAssessmentClientTest`(JDK 내장 HTTP 서버), `FallImpactConcurrentDetectMySqlTest`(MySQL), `WithdrawnMemberPurgeServiceTest`
- **바뀌는 기존 동작**
  - 판정 시작 조건이 워치 `trigger`에서 서버가 찾은 충격으로 바뀐다. 옛 앱의 `trigger`는 저장만 한다.
  - 판정 호출이 수신 스레드(동기, ACK 전)에서 전용 판정 스레드(가장 센 초 + 15초 이후)로 옮겨진다. 지금 코드대로 창을 315초로 늘리면 S3 읽기와 판정 서버 호출(최대 10초) 동안 ACK가 늦어졌다.
  - 요청에서 폰 가속과 `gyro`가 빠지고 창 밖 표본이 빠진다.
  - `sensor.fall-ai.window-before-sec` 기본값이 2에서 300으로 바뀐다.
  - 회차 내보내기 `decisions.jsonl`의 낙상 줄에 `evidence`가 생긴다(이 변경 뒤의 낙상 판정 행만).
  - 넘어짐 판정 호출이 `aiRestTemplate`(OkHttp, 리다이렉트 따라감) 대신 `fallAiRestTemplate`(리다이렉트 안 따라감)을 쓰고 200만 판정으로 읽는다.
- **ADR-0033 결정 1 개정**: 「워치 충격 표시가 호출 조건」, 「뒤따르는 10초를 기다리지 않는다」를 대체한다. ADR에 개정 메모를 붙인다.
- **배포 선행 조건: 판정 서버 이미지.** AI 저장소 커밋 `1a2b53b`(2026-07-25)의 `HearRate_ver2`에는 `fall` 폴더가 없고 `app.py`에 낙상 경로가 없다(`gh api`로 확인). AI 담당에 따르면 지금 개발 서버 이미지 `ryuchanghoon/widyu-ai-ver7:latest`(07-25 빌드)는 `1a2b53b`의 `HearRate_ver2`와 판정 코드, 설정 값이 같다(이미지 자체는 이 문서에서 확인하지 않았다). 그렇다면 지금 이미지에는 `/api/fall`이 없어 스위치를 켜도 호출이 404로 실패한다(6절). AI 담당이 ver2 이미지를 AI 저장소 main으로 다시 만들어(넘어짐 판정 입구 포함, 심박 30초 지속 세는 법 변경도 함께 나간다) 새 태그로 올리고 지금 이미지는 되돌릴 수 있게 남긴다. 2026-12-13 현재 아직 올라오지 않았다. 넘어짐 판정 자체는 새 이미지가 올라오면 팀원 워치로 확인한다(PM). 넘어짐 판정을 ver3 서버로 옮기면 `SENSOR_FALL_AI_URL`만 준다.
- **켜는 순서**: (1) 이 변경 배포 (2) 판정 서버 ver2 새 태그 이미지로 교체(서버 `.env`의 판정 서버 이미지 값, #1265) (3) 개발 서버에서만 `SENSOR_FALL_AI_ENABLED=true`, 팀원에게 「넘어짐은 아직 보호자에게 안 감」 안내 (4) 팀원 시험에서 판정 기록, 확인 푸시 횟수, 조립 시간, 기다린 시간을 본다. 12-16 미팅과 하루 현장 체험에서는 보호자 알림(#1271)이 들어가기 전이면 켜지 않는다(2.1).
- **한계**
  - 묶기 중 한 묶음이 기존 두 사건을 이으면 이른 사건 하나만 넓히고 둘을 합치지 않는다. 판정 서버는 그 둘을 한 사건으로 볼 수 있다.
  - 한 묶음 안에서는 넘은 초를 하나의 범위로 본다. 묶음이 60초보다 길면 판정 서버와 묶기가 다를 수 있다(1초 묶음 설정에서는 생기지 않는다).
  - 입력 묶음 조회의 하한은 묶음 길이가 20초를 넘지 않는다고 본다(5.6). 수신 검증은 표본 수와 표본 간격만 막고 묶음 길이를 직접 막지 않는다. 기본 설정(앞 300초)에서는 충격을 찾은 묶음이 320초보다 길어야 입력에서 빠지므로 일어나지 않지만, `window-before-sec`를 몇 초로 줄이고 20초보다 긴 묶음이 오면 그 묶음이 빠져 판정 서버를 부르지 않고 `ABSTAIN`이 남는다. 판정 서버가 앞 5분을 쓰므로 그 설정은 쓰지 않는다.
  - 묶음 사이의 「더 센 충격」은 정수 mg(`peak_mg`)로 견준다. 한 묶음 안에서는 제곱합으로 견주므로, 크기가 1 mg 안쪽으로만 다른 두 충격은 묶음 경계에 따라 가장 센 초가 달라질 수 있다. 축 값이 정수 mg라 그 차이는 측정 눈금 아래이고, 판정 서버는 서버가 준 시각에 가장 가까운 사건을 60초 안에서 고르므로(9절 1번) 같은 사건이 뽑힌다. 제곱합을 남기려면 칸이 하나 더 필요해 두지 않았다.
  - 도착 확인이 보는 묶음의 측정 끝(`measured_at_end_ms`)은 가속과 자이로 중 늦은 쪽이다. 한 묶음 안에서 가속이 먼저 끊기고 자이로만 11초 넘게 이어지면 도착으로 읽는다. 묶음 규격(LLD-0041)에서 가속은 보강 묶음(`gyro_backfill`, 가속이 없어 도착 확인에서 빠진다)을 빼고 늘 실리고 자이로는 같은 묶음에 함께 실리므로, 두 끝이 11초씩 벌어지는 묶음은 예상하지 않는다(워치 앱에서 직접 확인한 것은 아니다). 가속 끝 시각을 따로 저장하게 되면 그 값으로 바꾼다.
  - 충격 뒤 10초 도착 확인은 `peak_ms + 11초`를 넘어선 묶음 하나로 본다. 그 앞 묶음 하나가 늦거나 빠지면 그 표본 없이 부르고 `post_ready`는 `true`로 남는다.
  - 판정 도중 서버가 죽은 사건은 판정되지 않는다.
  - 회차 밖 낙상 판정 기록은 어떤 내보내기에도 실리지 않는다(회차 내보내기는 `run_id`로 고른다). PM은 팀원 시험도 회차를 열고 하므로 따로 내보낼 필요가 없다고 정했다(9절 6번).

## 9. 미결정 사항 (Open Questions)

- [x] 1. **(AI 담당) `trigger`를 실을지.** 닫음: `{kind: "SERVER_ACC", ts_ms: 가장 센 초의 시각, smv_g: 그 크기}`를 싣는다. `ts_ms`는 가장 센 1초 칸의 시작이다. 판정 서버 코드상 칸 시작과 칸 안 표본 시각이 같은 사건을 고른다(5.4).
- [x] 2. **(AI 담당) 부르는 시점.** 닫음: 가장 센 초 + 15초 뒤에 부르되 충격 뒤 10초 가속이 저장돼 있으면 바로, 아니면 기다리다 가장 센 초 + 60초에 있는 자료로 부른다. 다시 부르지 않는다. 기다린 시간과 도착 여부는 판정 기록에 남긴다(5.3, 4.2).
  - 남은 것(제안 유지): 가장 센 초 + 300초(`late-sec`)를 넘겨서야 알게 된 충격은 부르지 않는다. 답에는 이 경우가 없다. 근거: 충격 뒤 5분이 지나 「괜찮으세요?」를 묻는 것이 맞는지 정해지지 않았다. PM이 다른 값을 정하면 `SENSOR_FALL_AI_LATE_SEC`만 바꾼다.
- [x] 3. **(PM) 하루 확인 알림 횟수 상한.** 닫음(2026-12-13): 상한 없음. 한 번의 넘어짐에 한 번만 띄우는 지금 방식 그대로다. 팀원 시험에서 잦으면 그때 임시 상한을 따로 요청한다. 판단 자료는 `decision_record`의 낙상 `ALERT` 건수와 `sensor.fall.assess{result=alert}`다.
- [x] 4. **(PM) 보호자 알림이 없는 상태의 문구 어긋남.** 닫음: 서버 기본값은 꺼짐, 개발 서버에서만 켠다. 팀원 시험 동안 문구는 그대로 두고 팀원에게 「넘어짐은 아직 보호자에게 안 감」을 알린다. 12-16 미팅과 하루 현장 체험에서는 보호자 알림 전이면 켜지 않는다(2.1).
- [ ] 5. **(PM, AI 담당) 하루 충격(1.8 g 이상, 60초 묶음) 횟수.** 답 없음(2026-12-13 현재). 5.6절의 S3 읽기 비용과 3번 상한의 근거다. 개발 서버에서 스위치를 켜면 `fall_impact` 행 수로 셀 수 있다.
- [x] 6. **(PM) 회차 밖 낙상 판정 기록 내보내기.** 닫음(2026-12-13): 필요 없다. 팀원 시험도 회차를 열고 한다.
- [x] 7. **(AI 담당) 「충격 뒤 10초」의 끝.** 닫음(2026-12-13): 가장 센 초의 시작에서 11초 뒤까지가 맞다(1초 칸 [+1, +11)의 움직임, 10초 중 8초 이상 자료 필요, +8~+11초의 손목 기울기). 서버 상수 `POST_READY_MS = 11_000` 그대로다.

## 10. 참고

- 이슈 #1264, 노션 요청(이슈 3, 4, 5): https://app.notion.com/p/433ba365717c81fcac5afbd4f6f36222
- 판정 서버(읽기 전용, `GB-able/WIDYU-ai`, main `410a01c` 기준): `HearRate_ver2/fall/README.md`, `fall/judge.py`(`parse`, `parse_baro`, `parse_screen`, `score_events`, `pick`), `fall/emerg_fields.py`(`events`, `records`), `fall/stage0_impact.py`(`IMPACT_G`, `MERGE_S`, `POST10`, `sec_cells`), `config.ini [FALL]`, `app.py`(`/api/fall`). 지금 개발 서버 이미지 기준 커밋 `1a2b53b`에는 `fall`이 없다.
- 관련 이슈: #1263(같은 훅 구간, 전용 실행기 선례 `Stage0Sender`), #1265와 PR #1268(compose 환경변수), 넘어짐 보호자 알림 #1271
