# LLD-0222: 심박 판정 서버 호출이 계속 실패하면 개발 서버 Discord로 알린다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review (2026-12-12 구현, 로컬 검증 완료. 개발 서버 알림 확인 전) |
| Issue | #1266 |
| 관련 ADR | [ADR-0024](../adr/ADR-0024-development-observability-stack.md)(개발 서버 관측 스택) |
| 관련 LLD | [LLD-0213](LLD-0213-dev-anomaly-alerts.md)(지표 알림 형식), [LLD-0084](LLD-0084-discord-alert-ai-analysis.md)(에러 로그 알림과 relay), [LLD-0019](LLD-0019-heart-rate-personalized-ai-integration.md)(판정 서버 호출 계약) |
| 작성자 | Claude / WIDYU-server-feature-1266 |
| 작성일 | 2026-12-12 |

## 1. 목적 / 배경

심박 묶음 처리(`HeartRateBatchService.storeAndAssess`)는 판정 서버(`POST /api/hr`) 호출이 한 번 실패하면 `aiAvailable=false`로 두고, 그 묶음의 남은 표본을 판정 없이 `UNKNOWN`으로 저장한다. 판정 서버가 멈춰 있는 동안에는 위급 판정이 하나도 나오지 않으므로 보호자 위급 알림도 나가지 않는다. 그런데 이 상황을 따로 알리는 규칙이 없다.

지금 각 상황이 어떻게 드러나는지는 아래와 같다(`HeartRateAnomalyDetector` 기준).

| 상황 | 지표 `heart.ai.request` | 로그 | 지금 오는 알림 |
| --- | --- | --- | --- |
| 판정 서버 꺼짐, 연결 거부, 이름 풀이 실패 | `outcome=error` | ERROR `AI 서버 호출 실패` | 「DEV 기타 ERROR」에 로거 단위로 섞임. 계속되면 4시간마다 한 번 |
| 연결 5초 또는 읽기 10초 초과 | `outcome=timeout` | 위와 같음 | 위와 같음 |
| 응답 JSON을 못 읽음 | `outcome=error` | ERROR `AI 서버 응답 처리 실패` | 위와 같음 |
| `level`이 `NORMAL`, `CAUTION`, `EMERGENCY` 밖 | `outcome=error` | 없음 | 묶음 경로는 없음. 단건 경로는 예외가 올라가 「API 실패」나 「WebSocket 실패」 |
| `alert`나 `level`이 빠짐 | `outcome=error` | 없음 | 위와 같음 |
| 본문이 JSON `null` | `outcome=error` | 없음 | `readValue`가 null을 돌려줘 `response.alert()`에서 NullPointerException. 묶음 경로의 `catch`(`RestClientException`, `BusinessException`)에도 걸리지 않는다 |

`outcome`의 기본값이 `"error"`이고 `finally`에서 기록하므로, 응답 계약 위반도 `outcome=error`로 남는다(기존 테스트 `AI_서버가_지원하지않는_level을_반환하면_예외가_발생한다`가 확인한다). 지표는 모든 실패를 이미 세고 있고, 빠진 것은 그 지표를 보는 규칙과 계약 위반의 로그다.

## 2. 범위

### In scope
- 변경 모듈: monitoring(Grafana 알림 규칙), widyu-api(`HeartRateAnomalyDetector` 로그)
- `widyu-development-anomalies` 그룹에 규칙 1개(`heart-ai-failing`)를 더한다
- 판정 서버 응답이 계약에 맞지 않는 경우(모르는 `level`, `alert`나 `level` 없음, 본문이 JSON `null`)에 ERROR 로그 한 줄을 남긴다
- 운영 문서 표(`docs/operations/development-observability.md`, `docs/architecture/alerting.md`)에 규칙 한 줄을 더한다

### Out of scope
- 묶음 경로가 호출 실패 뒤 남은 표본의 판정을 건너뛰는 동작. 재시도를 더하지 않는다. 판정 서버가 멈췄을 때 표본마다 시간 초과를 기다리면 센서 실행기가 밀리므로 지금 동작에는 이유가 있고, 바꾸려면 따로 설계한다
- 시간 초과(10초)보다 짧은 지연. 평소 지연을 볼 근거가 없다. `heart.ai.request`는 앱 안에서 계산한 p95, p99 값(`quantile` 시계열)만 내보내고 히스토그램 버킷이 없어 `histogram_quantile`이 결과를 내지 않는다(2026-12-12 개발 서버 확인). 필요해지면 `management.metrics.distribution.percentiles-histogram.heart.ai.request=true`로 히스토그램을 켜고 기준을 본 뒤 규칙을 더한다(10절 5)
- 판정 서버 컨테이너 상태 수집(Prometheus 수집 대상 추가, blackbox, Docker 상태 exporter). compose 변경은 #1265 담당이다(5.3)
- ver3 판정 서버(#1263) 지표의 규칙. #1263 병합 뒤 이 문서에 더한다(9절)
- 넘어짐 판정 서버 호출(`FallAssessmentClient`, `/api/fall`). 기본 꺼짐이고 지표가 없다
- alert-relay 코드, `policies.yml`, `contact-points.yml`. relay는 `kind=metric` 알림을 레이블 값과 관계없이 처리한다(`process`, `build_metric_embed`)
- 운영(prod) 알림(#607). 운영 구축 때 반영할 것은 8.1절에 모은다

## 3. 인터페이스 / API

외부 API 변경은 없다.

### 3.1 알림 레이블과 annotation

LLD-0213 3절 형식을 그대로 쓴다.

| 키 | 값 |
| --- | --- |
| `environment`, `service` | `dev`, `widyu-api-dev` (기존 규칙과 같다. 알림 레이블이고 Prometheus 시계열 레이블이 아니다) |
| `kind` | `metric` |
| `anomaly` | `heart-ai-failing` |
| `severity` | `critical` (빨강). 위급 알림이 멈추는 상황이라 앱 응답 없음과 같은 등급으로 둔다(10절 3) |
| `summary` | `심박 판정 서버 호출이 계속 실패합니다` |
| `description` | 아래 |
| `unit` | `건 / 2분` |
| `grafana_url` | `{{ externalURL }}d/widyu-development-errors` (기존 규칙과 같다. 이 대시보드에서 `AI 서버 호출 실패` 로그를 본다) |

description 문안:

> 5분 넘게 심박 판정 서버(/api/hr) 호출의 실패나 시간 초과가 되풀이되고 있습니다. 호출이 실패한 묶음은 남은 심박의 위급 판정을 건너뜁니다. `docker ps --filter name=widyu-ai`로 판정 서버 컨테이너 상태를, 대시보드에서 「AI 서버 호출 실패」(통신 실패, 시간 초과)와 「AI 서버 응답 처리 실패」(응답 계약 위반) 로그를 확인하세요.

provisioning 파일은 `$`를 환경변수로 치환하고, annotation은 Go 템플릿으로 해석된다. 그래서 문안에 `$`와 중괄호 두 개를 쓰지 않는다. `docker inspect --format '{{.State.Health.Status}}'` 같은 안내는 넣을 수 없어 `docker ps`(상태 칸에 health가 나온다)로 대신한다.

### 3.2 응답 계약 위반 로그

기존 파싱 실패 로그와 같은 접두어를 써서 검색과 「기타 ERROR」 묶음이 한곳에 모이게 한다.

```text
AI 서버 응답 처리 실패: problem=UNKNOWN_LEVEL, levelLength=<정수>
AI 서버 응답 처리 실패: problem=MISSING_FIELD, alertPresent=<true|false>, levelPresent=<true|false>
```

남기지 않는 것: `level` 값, `alert` 값, 응답 본문, `reason`, bpm, memberId. `level`은 판정 서버가 그 사람의 심박에 내린 판정이고, 응답 본문의 일부다. 로그에 응답 본문과 판정 상태를 남기지 않는 규칙(#639, 정책 1.6.7, `logAnalysis` 주석)을 따른다. 어떤 값이 왔는지는 개발자가 판정 서버에 같은 요청을 직접 보내 확인한다.

## 4. 데이터 모델

변경 없음. 지표 이름과 `outcome` 값도 바꾸지 않는다.

## 5. 처리 흐름

### 5.1 지표 이름

Micrometer Prometheus 변환 규칙으로 Timer `heart.ai.request`는 아래 이름이 된다. 2026-12-12 개발 서버 Prometheus에서 Q2가 `heart_ai_request_seconds_count`로 값을 돌려줘 이름을 확인했다.

| 시계열 | 뜻 |
| --- | --- |
| `heart_ai_request_seconds_count{job="widyu-api", outcome, application, instance}` | 호출 수(카운터) |
| `heart_ai_request_seconds_sum`, `heart_ai_request_seconds_max` | 걸린 시간 합, 최대 |
| `heart_ai_request_seconds{quantile="0.95"}`, `{quantile="0.99"}` | 백분위(`application-actuator.yml` 설정) |

Timer는 `requestAnalysis`의 `finally`에서 처음 기록할 때 등록된다. 그래서 앱이 다시 뜬 뒤 첫 판정 호출 전에는 `outcome=success` 시계열도 없고, `error`, `timeout` 시계열은 첫 실패 때 생긴다. 2026-12-12 즉시 조회(Q1)와 `heart_ai_request_seconds_max`가 「결과 없음」이었던 것이 이 상태다.

### 5.2 규칙

| 항목 | 값 |
| --- | --- |
| uid, title | `widyu-development-heart-ai-failing`, `DEV 심박 판정 서버 호출 실패` |
| 식(A) | `sum(increase(heart_ai_request_seconds_count{job="widyu-api", outcome=~"error\|timeout"}[2m]))`, `instant: true`, `relativeTimeRange.from: 120` |
| B, C | B는 `reduce last`, C는 `threshold gt <문턱>`. 데이터 블록 구조는 「DEV 요청 끊김」과 같다 |
| 문턱 | `0` 초과 (10절 1) |
| `for` | `5m` (10절 1) |
| `noDataState`, `execErrState` | `OK`, `Error` |

YAML에서 `|`는 작은따옴표 문자열 안이라 그대로 쓴다(위 표의 `\|`는 Markdown 표 때문이다).

**비율이 아니라 실패 수로 본다.**
- 묶음 경로는 한 번 실패하면 남은 표본을 부르지 않는다. 판정 서버가 멈추면 묶음마다 실패 1건, 성공 0건이 남고, 정상 묶음은 표본 수만큼 성공이 남는다. 호출 실패 비율이 판정 못 한 표본 비율과 맞지 않는다.
- 호출이 없는 시간에는 비율이 0/0이 된다.
- 개발 서버 호출은 7일에 약 32,656건(하루 약 4,700건)으로 적어 비율이 한두 건에 크게 흔들린다.

**2분 창과 5분 지속.** 실패 한 건은 2분 창에만 머문다. `for: 5m`은 5분 동안 매 평가(1분)마다 최근 2분에 실패가 있어야 울리므로, 한 번의 시간 초과로는 울리지 않고 실패가 되풀이될 때만 울린다. 판정 서버가 멈추면 판정 대상 표본이 있는 묶음마다 실패가 생겨 조건이 계속 참이다. 한 번의 실패는 기존 「DEV 기타 ERROR」가 이미 알린다.

**호출이 없는 시간.**

| 상태 | A 값 | 결과 |
| --- | --- | --- |
| 앱 시작 뒤 실패가 한 번도 없음(시계열 없음) | 빈 결과 | NoData, `noDataState: OK`라 Normal |
| 실패 시계열은 있고 최근 2분 실패 없음 | 0 | Normal |
| 착용자가 없어 호출이 0 | 위 둘 중 하나 | Normal. 비율을 쓰지 않으므로 0/0이 없다 |
| 앱이 내려감 | 호출 없음 | 이 규칙은 조용하고 「DEV 앱 응답 없음」만 울린다 |
| 재배포 직후 | 시계열 없음 | 자료 없음 상태. `noDataState: OK`라 거짓 알림이 나지 않는다 |
| 재배포 뒤 첫 실패 | 첫 표본 값 1 | `increase`는 구간 안 표본끼리의 차이만 센다. 새 시계열의 첫 표본은 앞 표본이 없어 증가분이 아니고, 뒤 표본이 같은 값이면 0이다. 정확히는 수집(5초) 한 번 사이에 쌓인 실패가 모두 빠지므로 첫 실패 1~2건이 이 규칙에 안 잡힌다. 실패가 이어져 값이 더 오를 때부터 잡힌다 |

묶음 경로는 묶음마다 판정 서버를 다시 부르므로 판정 서버가 멈춘 상태에서는 실패가 계속 쌓여 위 첫 1~2건이 빠져도 규칙이 잡는다. 그 첫 발생은 `AI 서버 호출 실패` ERROR 로그가 「DEV 기타 ERROR」로 알린다.

**알림까지 걸리는 시간.** 실패가 이어지기 시작한 뒤 평가 간격 1분, `for` 5분, `group_wait` 30초를 더해 약 7분이다. 인수조건은 10분 안으로 둔다.

같은 사건에 알림이 두 개 온다. 「DEV 기타 ERROR」(로거 `HeartRateAnomalyDetector`, 첫 실패 뒤 1~2분, 예외와 원인 이름, AI 분석)와 이 규칙(약 7분, 실패가 이어진다는 판단)이다. 앞의 것은 원인을, 뒤의 것은 지속을 알려 역할이 달라 「기타 ERROR」에서 `AI 서버 호출 실패`를 빼지 않는다. 재알림은 공통 정책대로 계속 발생하면 4시간마다이고, 해소 메시지는 보내지 않는다(`disableResolveMessage: true`).

### 5.3 판정 서버가 죽은 것과 심박이 없는 것

이 규칙에서는 둘을 구분하지 않아도 된다. 규칙은 실패만 센다. 심박이 들어오지 않으면 실패도 없어 울리지 않고, 그 동안에는 놓칠 위급 판정도 없다. 심박이 다시 들어오면 첫 묶음부터 실패가 생겨 규칙이 잡는다.

저장소 안에서 판정 서버 상태를 직접 볼 방법은 compose healthcheck뿐이다(`docker-compose.yml`의 `widyu-ai`, 컨테이너 안에서 5000번 포트 TCP 연결, 30초 간격). Prometheus는 `widyu-api`, node-exporter, 자기 자신만 수집하고 Docker 상태를 내보내는 exporter가 없어 healthcheck 결과는 지표로 오지 않는다. healthcheck는 포트 연결만 보므로 연결을 받고 응답하지 않는 판정 서버는 healthy로 남는다. 이 경우는 이 규칙이 `outcome=timeout`으로 잡는다. 그래서 알림 문안에서 `docker ps`를 먼저 보게 한다.

### 5.4 응답 계약 위반 로그

1. `parseResponse`에서 응답이 null(본문이 JSON `null`)이거나 `alert`, `level`이 null이면 `problem=MISSING_FIELD` 로그를 남기고 `invalidResponse()`를 던진다. 응답이 null이면 `alertPresent`, `levelPresent` 둘 다 false다. null 응답도 `BusinessException`이 되어 묶음 경로가 다른 계약 위반과 같이 남은 표본을 판정 없이 저장한다.
2. `parseStatus`의 `default` 분기에서 `problem=UNKNOWN_LEVEL` 로그를 남기고 던진다.
3. 두 분기 모두 `requestAnalysis`의 `try` 안에서 처음 걸리므로 호출 한 번에 로그 한 줄이다. `detect`의 두 번째 `parseStatus` 호출은 검사를 통과한 응답만 받아 `default`에 오지 않는다.
4. 기존 `JsonProcessingException`, `IllegalArgumentException` 로그는 그대로 둔다. `MISSING_FIELD` 분기에서 던진 `BusinessException`은 그 `catch`에 걸리지 않으므로 로그가 두 번 남지 않는다.

전용 지표는 만들지 않는다. 계약 위반은 이미 `outcome=error`로 세어지므로 이어지면 5.2 규칙이 잡고, 첫 발생은 새 ERROR 로그가 「DEV 기타 ERROR」(`for: 0s`)로 1~2분 안에 알린다. `outcome=invalid` 같은 값을 따로 두면 지표에서 원인을 가를 수 있지만 기존 시계열의 뜻과 테스트가 바뀌고, 원인은 로그 문구로 이미 갈린다.

## 6. 예외 / 에러 처리

| 상황 | 동작 |
| --- | --- |
| Prometheus 조회 실패 | 기존 규칙과 같이 `execErrState: Error` |
| 지표 이름이 5.1과 다르게 나옴 | 규칙이 늘 NoData라 조용히 Normal로 남는다. 2026-12-12 Q2로 이름을 확인했다. 지표 이름을 바꾸는 변경은 이 규칙도 함께 고쳐야 한다 |
| 판정 서버가 연결을 받고 응답하지 않음 | 읽기 10초 초과, `outcome=timeout`, 같은 규칙 |
| webhook에 `values`가 없음 | relay가 현재 값 줄을 빼고 보낸다(LLD-0213 6절) |
| 계약 위반 로그를 남기다 예외 | 로그 호출만 더하므로 새 예외 경로가 없다. 던지는 예외와 지표는 지금과 같다 |

## 7. 인수조건 (Acceptance Criteria)

- [x] 1. 규칙 파일이 YAML로 읽히고, Grafana가 프로비저닝해 규칙 10개(로그 5, 지표 5)가 API로 보인다(7.1 절차, 2026-12-12 실행)
- [x] 2. 개발 서버 Prometheus에 `heart_ai_request_seconds_count{job="widyu-api"}`가 있다(2026-12-12 Q2). 규칙 식(A)의 개발 서버 평가는 배포 뒤 Grafana 규칙 상태로 본다
- [ ] 3. 판정 서버 호출 실패나 시간 초과가 이어지면 10분 안에 Discord에 빨간 「심박 판정 서버 호출이 계속 실패합니다」가 온다(개발 서버, 배포 뒤 사용자 승인으로 7.2 절차)
- [ ] 4. 호출이 없는 시간에 거짓 알림이 나지 않는다. 식에 비율이 없고 `noDataState: OK`다. 배포 뒤 판정 서버가 정상인 24시간 동안 규칙이 Normal을 유지하고, 그 기간에 호출이 없는 분이 있었음을 Q6로 확인한다
- [x] 5. 판정 서버가 모르는 `level`을 주면 ERROR 로그가 한 줄 남고, 그 로그에 `level` 값과 심박 값이 없다(단위 테스트)
- [x] 6. 응답에 `alert`나 `level`이 없거나 본문이 JSON `null`이면 ERROR 로그가 한 줄 남고 `BusinessException`이 난다(단위 테스트)
- [x] 7. 계약 위반 응답은 계속 `heart.ai.request{outcome=error}`로 세어진다(기존 테스트 유지)
- [x] 8. 기존 규칙 9개와 relay 테스트(`python3 -m unittest discover -s monitoring/alert-relay -p 'test_*.py'`)는 바뀌지 않는다

### 테스트 (HeartRateAnomalyDetectorTest)

`backend/CLAUDE.md` 테스트 규칙대로 `// given / when / then`, BDDMockito `given`, `@BeforeEach` 없이 기존 `detector()` 도우미를 쓰고, 로그는 기존 사유 테스트처럼 `ListAppender`로 잡는다.

| 메서드 | `@DisplayName` | 확인 |
| --- | --- | --- |
| `판정_서버가_모르는_level을_주면_ERROR_로그를_남기고_level과_심박_값은_남기지_않는다` | 판정 서버가 모르는 level을 주면 ERROR 로그를 한 줄 남기고 level 값과 심박 값은 남기지 않는다 | 응답 `level="synthetic-level"`, bpm 173. `BusinessException`, ERROR 이벤트 1건, `problem=UNKNOWN_LEVEL` 포함, `synthetic-`과 `173` 미포함 |
| `판정_서버_응답에_alert나_level이_없으면_ERROR_로그를_남긴다` | 판정 서버 응답에 alert나 level이 없으면 ERROR 로그를 한 줄 남긴다 | 응답 `{"alert":true}`. `BusinessException`, ERROR 이벤트 1건, `problem=MISSING_FIELD`, `levelPresent=false` |
| `판정_서버_응답_본문이_null이면_ERROR_로그를_남기고_실패로_센다` | 판정 서버 응답 본문이 null이면 ERROR 로그를 한 줄 남기고 실패로 센다 | 응답 `null`. `BusinessException`, ERROR 이벤트 1건, `alertPresent=false`, `levelPresent=false`, `outcome=error` 1건 |

### 7.1 로컬 확인 (구현 때 실행, 저장소 루트)

```bash
# YAML 구문. 이 기기에는 PyYAML이 없고 ruby는 있다(2026-12-12 확인)
ruby -ryaml -e 'd=YAML.load_file(ARGV[0]); puts d["groups"].map{|g| [g["name"], g["rules"].size]}.inspect' \
  monitoring/grafana/provisioning/alerting/alert-rules.yml
# 기대: [["widyu-development-errors", 5], ["widyu-development-anomalies", 5]]

# Grafana 프로비저닝 형식. 개발 서버와 같은 grafana/grafana:latest에 alerting, datasources만 올린다
docker run --rm -d --name grafana-rule-check -p 127.0.0.1:3300:3000 \
  -e GF_SECURITY_ADMIN_PASSWORD=<가짜 비밀번호> \
  -v "$PWD/monitoring/grafana/provisioning/alerting:/etc/grafana/provisioning/alerting:ro" \
  -v "$PWD/monitoring/grafana/provisioning/datasources:/etc/grafana/provisioning/datasources:ro" \
  grafana/grafana:latest
docker logs grafana-rule-check 2>&1 | grep -E 'level=(error|crit)'   # 비어 있어야 한다
curl -s -u admin:<가짜 비밀번호> http://127.0.0.1:3300/api/v1/provisioning/alert-rules \
  | python3 -c 'import json,sys; r=json.load(sys.stdin); print(len(r), sorted(x["uid"] for x in r))'
# 기대: 10개, widyu-development-heart-ai-failing 포함
docker rm -f grafana-rule-check
```

로컬 `scripts/docker/dev-up.sh`는 alerting을 마운트하지 않으므로(`docker-compose.yml`은 datasources, dashboards만, alerting은 `docker-compose.dev-server.yml`) 위처럼 따로 띄운다. Prometheus가 없어 규칙 평가는 오류 상태가 되지만 프로비저닝 확인과는 무관하다. 관리자 비밀번호는 `GF_SECURITY_ADMIN_PASSWORD`로 가짜 값을 준다.

2026-12-12 실행 결과(Grafana 13.4.0): ruby 결과 `[["widyu-development-errors", 5], ["widyu-development-anomalies", 5]]`. `level=error`나 `level=crit` 로그 없음. 프로비저닝 API가 규칙 10개를 돌려주고 새 규칙은 `for 5m`, `noDataState OK`, `severity critical`로 읽혔다. 첫 번째 `grep provision | grep error`는 기능 토글 줄(`rejectProvisionedLBACRules`, `newPanelQueryErrorsUI`)에 걸리므로 `grep -E 'level=(error|crit)'`로 본다.

### 7.2 개발 서버 확인 (배포 뒤, 사용자 승인 후)

전제: 시험 워치가 심박 묶음을 보내고 있다(Q5를 최근 5분으로 좁혀 호출이 0보다 큰지 본다). 판정 서버를 멈춘 동안 개발 서버의 모든 위급 판정이 멈춘다는 점을 미리 알린다.

1. 개발 서버에서 `docker stop widyu-ai`. 호출은 연결 실패로 `outcome=error`가 된다.
2. 10분 안에 Discord 알림과 Grafana 규칙 상태 Firing을 확인한다. 시각을 기록한다.
3. `docker start widyu-ai` 뒤 `docker ps --filter name=widyu-ai`로 healthy를 확인하고 규칙이 Normal로 돌아오는지 본다(해소 메시지는 오지 않는다). `restart: unless-stopped`라 멈춘 컨테이너는 손으로 띄워야 한다.
4. 선택: `docker pause widyu-ai`로 시간 초과를 재현하고 `outcome=timeout`이 느는지 본다. 일시정지된 컨테이너가 연결을 받고 응답하지 않아 읽기 초과가 날 것으로 추정하며 확인하지 않았다. 끝나면 `docker unpause widyu-ai`.

## 8. 영향 범위 / 마이그레이션

- 배포: 개발 배포 워크플로가 grafana를 `--force-recreate`로 다시 띄워(`deploy-dev.yml` 222행) 규칙을 다시 읽는다. `widyu-ai`는 `--force-recreate` 없이 `up -d --wait`라 배포마다 재시작하지 않는다(174행).
- 한계: 판정 서버 상태를 직접 수집하지 않으므로 호출이 없을 때의 판정 서버 장애는 모른다(5.3).
- 한계: 재배포 뒤 첫 수집 전까지 쌓인 실패(보통 1~2건)는 `increase`에 잡히지 않는다(5.2). 그 첫 발생은 「DEV 기타 ERROR」가 알린다.
- 한계: 시간 초과보다 짧은 지연은 잡지 않는다.
- 한계: Grafana, Prometheus, relay가 앱과 같은 서버에 있어 서버 전체 장애 때는 이 알림도 멈춘다(LLD-0213 8절과 같다).

### 8.1 운영 구축 때 반영할 것

- 운영 Grafana에는 알림 프로비저닝이 없다. alerting 마운트는 `docker-compose.dev-server.yml`에만 있다. 운영 규칙 파일과 마운트를 #607에서 만든다.
- `environment`, `service` 레이블과 알림 채널을 운영 값으로 나눈다. `severity=critical`을 받을 사람과 경로를 정한다.
- 문턱, 창, 지속 시간을 운영 호출량으로 다시 정한다. 착용자가 많으면 비율 규칙이 의미를 가질 수 있다.
- 판정 서버 상태를 호출과 관계없이 보는 수집(판정 서버의 지표 엔드포인트 제공 여부 확인 뒤 Prometheus 수집, 또는 blackbox 검사).
- 시간 초과보다 짧은 지연 규칙(p95 기준).
- critical 알림의 해소 메시지를 받을지.

## 9. 후속: ver3 판정 서버 지표 (#1263)

#1263이 ver3 전송 지표를 더한다(이름 미정). #1263 병합 뒤 그 지표 이름과 결과 값이 정해지면 이 문서와 같은 그룹에 규칙을 더하고 이 절을 고친다. ver3는 처음에 판정을 기록만 하고 알림에 잇지 않으므로 실패해도 위급 알림이 멈추지 않는다. 그래서 `severity=warning`이 후보다. 기준은 Q1~Q5와 같은 조회를 그 지표로 돌려 정한다.

## 10. 미결정 사항 (Open Questions)

없음. 아래 다섯 항목은 2026-12-12 사용자 결정과 개발 서버 조회로 닫았다.

**조회 결과(2026-12-12, 개발 서버 `widyu-prometheus`, 사용자 실행).**
- Q2 최근 7일: `outcome=success` 약 32,656건. `error`, `timeout` 시계열 없음(실패 0건).
- Q3 2분 창 실패 수의 7일 최대: 0. Q4: 0(후보 규칙이 한 번도 울리지 않았을 것).
- Q1 즉시 조회와 `heart_ai_request_seconds_max`: 결과 없음. 조회 시점에 Timer가 등록되지 않은 상태였다(5.1).
- `histogram_quantile`: 결과 없음. 버킷 시계열이 없다(히스토그램 꺼짐).

1. **문턱, 창, 지속.** 2분 창 실패 수 0 초과, 5분 지속으로 정했다. 7일 동안 한 번도 울리지 않았을 값이다(Q3, Q4). 그 7일에 실패가 0건이라 「실제 장애 때 울리는가」는 조회로 확인되지 않았고 7.2 절차로 본다.
2. **지표 이름.** `heart_ai_request_seconds_count`(Q2로 확인).
3. **severity.** `critical`(빨강). 지표 알림 가운데 빨강은 앱 응답 없음과 이 규칙이다(로그 알림은 API, WebSocket, 스케줄러 실패와 위급 푸시 실패가 빨강이다).
4. **재알림 간격.** 공통 정책 4시간 그대로. `policies.yml`은 바꾸지 않는다.
5. **시간 초과보다 짧은 지연 규칙.** 넣지 않는다. 버킷이 없어 평소 지연을 볼 수 없다. 필요해지면 그때 히스토그램을 켠다(2절 범위 밖).

### 개발 서버에서 돌릴 조회 (기준을 다시 정할 때)

Prometheus(Grafana Explore, Prometheus 데이터소스, 기간 7일)에서 돌린다. Prometheus 보관 기간은 기본 15일이다(`docker-compose.yml`에 `--storage.tsdb.retention` 없음).

```promql
# Q1 지표 이름과 outcome별 시계열
count by (__name__, outcome) ({__name__=~"heart_ai_request_seconds.*", job="widyu-api"})

# Q2 최근 7일 outcome별 호출 수
sum by (outcome) (increase(heart_ai_request_seconds_count{job="widyu-api"}[7d]))

# Q3 2분 창 실패 수의 7일 최대
max_over_time((sum(increase(heart_ai_request_seconds_count{job="widyu-api", outcome=~"error|timeout"}[2m])) or vector(0))[7d:1m])

# Q4 후보 규칙(문턱 0, 지속 5분)이 7일 동안 한 번이라도 울렸을지. 1이면 울렸을 구간이 있다
max_over_time(min_over_time((((sum(increase(heart_ai_request_seconds_count{job="widyu-api", outcome=~"error|timeout"}[2m])) or vector(0)) > bool 0))[5m:1m])[7d:1m])

# Q4b 언제였는지. 범위 조회(간격 1분)로 그려 1인 시각을 본다
min_over_time((((sum(increase(heart_ai_request_seconds_count{job="widyu-api", outcome=~"error|timeout"}[2m])) or vector(0)) > bool 0))[5m:1m])

# Q5 분당 호출 수의 7일 최대와 최소
max_over_time((sum(rate(heart_ai_request_seconds_count{job="widyu-api"}[5m])) * 60)[7d:5m])
min_over_time(((sum(rate(heart_ai_request_seconds_count{job="widyu-api"}[5m])) * 60) or vector(0))[7d:5m])

# Q6 7일 중 호출이 없던 분 수
sum_over_time((((sum(increase(heart_ai_request_seconds_count{job="widyu-api"}[2m])) or vector(0)) == bool 0))[7d:1m])

# Q7 성공 호출 p95의 7일 최대(지연 규칙 판단용)
max_over_time(max(heart_ai_request_seconds{job="widyu-api", outcome="success", quantile="0.95"})[7d:5m])
```

`or vector(0)`은 실패 시계열이 없는 시각을 0으로 채운다. 빼면 시계열이 잠깐만 있었던 구간에서 `min_over_time`이 있는 점만 보고 1을 낼 수 있다.

Loki(같은 기간)로 실패 로그 수를 맞춰 본다.

```logql
sum(count_over_time({service="widyu-api-dev", environment="dev"} |= "AI 서버 호출 실패" [7d]))
sum(count_over_time({service="widyu-api-dev", environment="dev"} |= "AI 서버 응답 처리 실패" [7d]))
```

## 11. 참고

- [docs/architecture/alerting.md](../architecture/alerting.md)
- [docs/operations/development-observability.md](../operations/development-observability.md)
- 코드: `heart/application/HeartRateAnomalyDetector.java`(`requestAnalysis`, `parseResponse`, `parseStatus`), `heart/application/HeartRateBatchService.java`(`storeAndAssess`의 `aiAvailable`)
