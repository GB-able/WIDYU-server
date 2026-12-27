# LLD-0213: 개발 서버에서 오류 로그 없이 생기는 이상도 Discord로 알린다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1215 |
| 관련 ADR | [ADR-0024](../adr/ADR-0024-development-observability-stack.md)(개발 서버 관측 스택) |
| 관련 LLD | [LLD-0084](LLD-0084-discord-alert-ai-analysis.md)(에러 로그 알림과 relay), [LLD-0112](LLD-0112-development-deploy-lifecycle.md)(배포 중단·재가동 알림) |
| 작성자 | Claude / feature-1215 |
| 작성일 | 2026-12-01 |

## 1. 목적 / 배경

개발 서버의 Discord 알림(LLD-0084)은 ERROR 로그를 센다. 그래서 로그가 남지 않는 이상은 알림이 오지 않는다.

| 이상 | 지금 알 수 있는가 | 이유 |
| --- | --- | --- |
| 앱 컨테이너가 죽음, 재시작 반복 | 아니다 | 죽은 앱은 로그를 남기지 않는다 |
| 요청이 들어오지 않음 | 아니다 | 앱이 다른 서버를 보거나 nginx, 인증서 문제면 앱에는 아무 일도 없다 |
| 401, 400 급증 | 아니다 | 4xx는 알림 대상이 아니다(LLD-0084 2절) |
| 응답이 느려짐 | 아니다 | 5xx가 나지 않으면 로그가 없다 |

Prometheus가 이미 앱의 `up`과 `http_server_requests_seconds_*`를 5초마다 수집한다. 새 수집이나 앱 코드 변경 없이 Grafana 규칙과 relay만 바꿔 위 네 가지를 알린다.

## 2. 범위

### In scope
- 변경 모듈: monitoring만(Grafana provisioning 규칙, alert-relay). widyu-api, widyu-domain은 바꾸지 않는다
- Grafana 규칙 그룹 `widyu-development-anomalies`에 규칙 4개(앱 응답 없음, 요청 끊김, 4xx 급증, 응답 지연)
- alert-relay가 `kind=metric` 알림을 로그 재조회와 AI 분석 없이 Discord 메시지로 보낸다

### Out of scope
- 운영(prod) 알림(#607)
- 응답 시간 백분위(p95). 앱이 histogram을 내보내지 않아 평균으로 판단한다(8절 한계)
- 기능 로직 이상(예: 한 회원에게 같은 푸시가 몰림). 발송 성공 로그가 없어 지표로 판단할 근거가 없다
- 하루 단위 WARN 흐름 요약. 개인 Orca 봇이 아침 정리에서 맡으며 저장소 범위가 아니다

## 3. 인터페이스 / API

외부 API 변경은 없다. relay의 Grafana webhook(`POST /grafana`)은 그대로이고, 새 알림 종류를 레이블로 구분한다.

| 레이블 | 값 | 의미 |
| --- | --- | --- |
| `kind` | `metric` | relay가 지표 메시지로 처리한다 |
| `anomaly` | `app-down`, `no-traffic`, `client-error-surge`, `slow-responses` | 규칙 구분, 알림 묶음 키 |
| `severity` | `critical`(앱 응답 없음), `warning`(나머지) | Discord 색(빨강, 주황) |
| `status` | `401` 등 | 4xx 급증만. 상태 코드별로 따로 알린다 |

annotation은 `summary`(Discord 제목), `description`(의미와 먼저 볼 곳), `unit`(현재 값 단위), `grafana_url`을 쓴다. 현재 값은 webhook 본문의 `values.B`(reduce 결과)에서 읽는다. provisioning 파일은 `$`를 환경변수로 치환하므로 annotation에 `$values` 템플릿을 쓰지 않는다.

## 4. 데이터 모델

변경 없음. relay SQLite 작업 큐를 그대로 쓴다. 지표 알림은 분석 단계가 없어 보낸 즉시 `done`이 된다.

## 5. 처리 흐름

### 5.1 규칙과 기준값

기준값은 2026-11-24~12-01 개발 서버 지표로 정했다. 그 기간 동안 아래 기준으로는 한 번도 울리지 않았을 값이다.

| 규칙 | 식(요약) | 조건 | 지속 | 관측값(7일) |
| --- | --- | --- | --- | --- |
| 앱 응답 없음 | `max(up{job="widyu-api"})` | < 1, 데이터 없음도 알림 | 5분 | 배포 중 다운 최대 약 2분 |
| 요청 끊김 | 30분 요청 수(101 제외) `and on() up == 1` | < 100 | 10분 | 최소 459건 |
| 4xx 급증 | 상태별 10분 4xx 수 | > 30 | 즉시 | 최대 16건 |
| 응답 지연 | 5분 평균 응답 시간(101 제외) | > 1초 | 5분 | 최대 0.50초 |

- **앱 응답 없음 5분**: 배포는 앱을 내렸다 올리며, 그 사실은 LLD-0112가 따로 알린다. 배포 다운(최대 약 2분)에 울리지 않게 5분으로 둔다.
- **요청 끊김 `and on() up == 1`**: 앱이 죽으면 요청도 0이 된다. 같은 사건에 두 알림이 가지 않게 앱이 살아 있을 때만 값을 내고, 값이 없으면 OK로 본다.
- **101 제외**: WebSocket 업그레이드 응답은 연결 시간이 응답 시간으로 잡혀 평균을 왜곡한다.
- 밤에도 기기 요청이 시간당 약 1,000건 들어와 요청 끊김 규칙에 시간대 예외가 필요 없다.

### 5.2 relay

1. webhook을 받아 작업으로 저장한다(기존과 같다).
2. `kind=metric`이면 Loki를 조회하지 않고 `build_metric_embed`로 메시지를 만든다. 제목은 `📉 [DEV] <summary>`, 본문은 description, 현재 값과 단위, 상태 코드, 대시보드 링크다.
3. Discord로 보내고 작업을 `done`으로 바꾼다. AI 분석은 하지 않는다. 지표 알림에는 분석할 스택이 없다.

중복 제거와 재알림 간격(같은 묶음 5분, 계속 발생 시 4시간)은 기존 정책(`policies.yml`)을 그대로 따른다.

## 6. 예외 / 에러 처리

| 상황 | 동작 |
| --- | --- |
| Prometheus 조회 실패 | 기존 규칙과 같이 `execErrState: Error`. Grafana가 오류 상태로 표시한다 |
| 앱 수집 대상이 사라짐 | 앱 응답 없음 규칙이 데이터 없음을 알림으로 본다 |
| webhook에 `values`가 없음 | 현재 값 줄을 빼고 보낸다 |
| Discord 전송 실패 | 기존 작업 재시도(지수 백오프, 최대 6회)를 따른다 |

## 7. 인수조건 (Acceptance Criteria)

- [x] 규칙 4개가 provisioning 파일에 있고 YAML로 읽힌다. 각 식은 개발 서버 Prometheus에서 오류 없이 값을 돌려준다
- [x] `kind=metric` 알림은 Loki를 조회하지 않고 Discord에 한 번 보내며 AI를 호출하지 않는다(`test_metric_alert_is_sent_once_without_loki_lookup_or_ai`)
- [x] 메시지에 요약, 현재 값과 단위, 상태 코드, 대시보드 링크가 있다. 앱 응답 없음은 빨강, 나머지는 주황이다
- [x] 기존 로그 규칙 5개와 그 메시지, relay 테스트는 바뀌지 않는다
- [ ] 개발 서버 배포 뒤 Grafana에 규칙 4개가 Normal로 로드된다(배포 후 확인)

## 8. 영향 범위 / 마이그레이션

- 배포: `docker-compose.dev-server.yml`의 Grafana가 provisioning을 다시 읽어야 한다. 개발 배포 워크플로가 컨테이너를 다시 띄우면 적용된다. relay 이미지도 다시 빌드된다.
- 한계: 평균 응답 시간은 소수의 느린 요청을 가린다. p95가 필요하면 `management.metrics.distribution.percentiles-histogram.http.server.requests=true`를 켜고 규칙을 바꾼다(지표 수가 늘어난다).
- 한계: Grafana, Prometheus, relay가 앱과 같은 서버에 있다. 앱 컨테이너만 죽으면 알리지만, 서버 전체가 멈추거나 네트워크가 끊기면 알림도 함께 멈춘다. 이를 막으려면 서버 밖의 외부 감시가 필요하며 이 문서 범위가 아니다.
- 한계: 기준값은 7일 관측에 맞췄다. 트래픽이 크게 바뀌면(실증 참가자 증가 등) 다시 정한다.

## 9. 미결정 사항 (Open Questions)

없음.

## 10. 참고

- [docs/architecture/alerting.md](../architecture/alerting.md)
- [docs/operations/development-observability.md](../operations/development-observability.md)
