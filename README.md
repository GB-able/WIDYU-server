# WIDYU-server

[![CI](https://github.com/GB-able/WIDYU-server/actions/workflows/ci.yml/badge.svg?branch=develop)](https://github.com/GB-able/WIDYU-server/actions/workflows/ci.yml)

시니어(부모)와 보호자(자녀, 가족)가 사진과 영상을 공유하고, 보호자가 어르신의 실시간 위치와 심박 이상을 알림으로 받는 서비스의 백엔드입니다. 시니어 앱(위듀), 보호자 앱(위듀케어), 관리자 화면이 이 서버를 씁니다.

## 기술 스택

| 영역 | 사용 기술 |
| --- | --- |
| 서버 | Java 21, Spring Boot 3.3.5, Spring Data JPA, Spring Security(OAuth2 Client), WebSocket(STOMP) |
| 저장소 | MySQL 8(Flyway 이관), Redis 7, AWS S3 |
| 외부 연동 | Firebase Cloud Messaging, Toss Payments, 심박 판정 AI 서버 |
| 배포, 관측 | Docker Compose, Nginx, GitHub Actions, Prometheus, Grafana, Loki |
| 관리자 화면 | React 19, TypeScript, Vite |

## 전체 구조

```mermaid
flowchart TB
    Mobile[모바일 앱] -->|HTTPS / WebSocket| Nginx[Nginx]
    Admin[관리자 SPA] -->|HTTPS| Nginx
    Nginx --> API[Spring Boot API]
    API --> DB[(MySQL: 업무 상태 / Outbox)]
    API --> Redis[(Redis: 인증 임시 데이터 / 위치)]
    API --> PG[Toss Payments]
    API --> S3[S3: 미디어]
    API --> AI[심박 AI]
    API --> FCM[FCM]
    FCM --> Mobile
```

`widyu-api`는 Controller, Service, Repository와 외부 연동을, `widyu-domain`은 엔티티와 도메인 타입을 담습니다. 보호자가 어르신 데이터에 접근하는 API는 가족 관계를 검증합니다. 흐름별 상세는 [Architecture](docs/architecture/README.md)에 있습니다.

## 대표 문제 해결

### 1. 밀린 위치가 몰리면 DB 커넥션 풀이 교착됐습니다

- **문제**: 개발 서버에서 1~2시간 통신이 끊겼던 폰이 재연결하며 위치 84건을 20초 안에 보내자, 커넥션 풀(10개)이 몇 초씩 고갈돼 위치 갱신, FCM 발송, 인증 확인이 함께 실패했습니다. 위치 원본도 84건 중 35건만 남았습니다.
- **원인**: 위치 한 건이 실시간 처리 트랜잭션에서 커넥션을 쥔 채, 원본 저장(`REQUIRES_NEW`)으로 커넥션을 하나 더 요청했습니다. 동시 처리 수가 풀 크기를 넘자 모든 요청이 첫 커넥션을 쥐고 두 번째를 기다렸습니다.
- **선택**: 풀 크기를 늘리지 않고, 원본 저장을 실시간 처리 커밋 뒤로 옮겨 위치 한 건이 커넥션 하나만 쓰게 했습니다. 풀을 늘려도 동시 처리 수가 그 크기를 넘으면 같은 교착이 납니다.
- **결과**: 실제 MySQL 재현(회원 20명 × 40건)에서 실패가 800건 중 296건에서 0건으로, 처리 시간이 151.5초에서 1.0초로 줄었습니다.
- 근거: [PR #927](https://github.com/GB-able/WIDYU-server/pull/927), [LLD-0114](docs/lld/LLD-0114-location-burst-single-connection.md)

### 2. DB가 응답하지 않아도 심박 위급 알림은 보호자에게 가게 했습니다

- **문제**: 위급 알림은 FCM outbox(DB)에 저장한 뒤 발송하므로, DB가 응답하지 않으면 알림이 하나도 가지 않았습니다. 수신자 조회(어르신, 가족, 보호자, 기기 토큰)도 DB에 묶여 있어 메시지 브로커만 바꿔서는 해결되지 않습니다.
- **선택**: 수신자 목록을 Redis에 미리 만들어 두고, DB 예외가 나면 위급 알림을 Redis Stream에 넣어 DB 없이 발송합니다. 정상 경로와의 중복은 Redis 표식으로 막고, DB가 복구되면 발송 기록을 알림 이력으로 한 번만 옮깁니다. Kafka는 단일 서버 배치에서 장애 지점만 늘고 수신자 조회 문제를 풀지 못해 택하지 않았습니다.
- **결과**: DB 연결을 끊는 장애 주입 테스트(3회 반복)에서 어르신 20명(보호자 각 2명)의 위급 알림 40건이 모두 발송됐고 미처리는 0건이었습니다. 복구 뒤 이력 40건이 남았고 보정을 다시 돌려도 늘지 않았으며, 같은 알림이 정상 경로에도 생기면 그 행은 발송 전에 취소됐습니다. 같은 어르신의 위급 5건은 보호자 수만큼인 2건만 발송됐습니다. FCM과 AI 판정은 mock입니다.
- 근거: [PR #774](https://github.com/GB-able/WIDYU-server/pull/774), [ADR-0040](docs/adr/ADR-0040-degraded-emergency-alert-without-database.md)

### 3. 결제 응답이 끊겨도 중복 승인 없이 결과를 대조할 수 있게 했습니다

- **문제**: PG 승인 중 응답이 끊기거나 DB가 롤백되면 결제 결과를 알 수 없고, 사용자가 다시 누르면 같은 주문이 두 번 승인될 수 있습니다. PG 호출 동안 DB 잠금을 쥐면 외부 지연이 DB까지 번집니다.
- **선택**: 주문 행 잠금으로 승인을 선점해 `APPROVING` 상태와 PG 멱등 키를 먼저 커밋하고, DB 트랜잭션 밖에서 PG를 호출합니다. 진행 중인 같은 요청은 같은 멱등 키를 다시 쓰고, 완료된 요청은 기존 결과를 돌려줍니다. PG와 DB가 다르면 저장한 상태와 멱등 키로 대조합니다. 부분 취소도 클라이언트 멱등 키와 요청 내용의 일치를 검사합니다.
- 근거: [결제 구조](docs/architecture/payment.md), [ADR-0016](docs/adr/ADR-0016-payment-pg-call-transaction-separation.md), [ADR-0012](docs/adr/ADR-0012-payment-cancel-idempotency.md)

## 설계 문서

| 문서 | 담는 내용 |
| --- | --- |
| [Architecture](docs/architecture/README.md) | 현재 흐름, 정합성 경계, 장애 대응과 한계 |
| [ADR](docs/adr/README.md) | 중요한 선택마다 문제, 실제 검토한 대안, 선택 이유 |
| [ERD](docs/erd/ERD-0001-initial-domain.md) | 실제 테이블, 컬럼, enum, 인덱스. 엔티티를 바꿀 때 함께 고칩니다 |
| [LLD](docs/lld/README.md) | API, 테이블, 상태 전이, 예외, 인수조건. PR 본문의 기준 |

## 개발 방식

- 이슈 → LLD → 테스트 시나리오 → 구현 → PR 순서로 작업합니다. PR 본문에는 바꾼 이유, 실제 실행한 검증과 미실행 항목, 리뷰어가 답할 질문 하나를 씁니다.
- CI는 변경된 줄의 코드 규칙(삼항 연산자 금지, 서비스의 DTO 직접 생성 금지 등), 백엔드 테스트, 관리자 화면 빌드를 검사합니다.
- Claude Code와 Codex로 구현합니다. push 전에 Codex가 base 대비 변경을 검수하고, 결함(BLOCKER)이 남아 있으면 push가 막힙니다. 지적이 틀렸다고 판단하면 코드로 확인한 근거를 남기고 수용하며, 그 사유는 감사 로그에 남습니다. 이 게이트를 한 번 걷어냈다가, 지적 99개 중 90%가 맞았다는 분석으로 되살렸습니다.
- 개발 규칙은 [AGENTS.md](AGENTS.md), Codex 설정과 검증 방법은 [하네스 운영 가이드](docs/harness/codex.md)에 있습니다.

## 실행

```bash
./gradlew compileJava                                          # 컴파일
./gradlew :backend:widyu-domain:test :backend:widyu-api:test   # 테스트(CI와 같은 명령, CI는 Redis를 함께 띄웁니다)
./gradlew :backend:widyu-api:bootRun --args='--spring.profiles.active=local'
cd admin && npm ci && npm run dev                              # 관리자 화면
```

로컬 실행에는 MySQL과 Redis 접속 정보가 환경변수로 필요합니다. Docker로 함께 띄우려면 `docker compose -f docker-compose.yml -f docker-compose.dev.yml up`을 씁니다.

## 디렉터리

| 경로 | 내용 |
| --- | --- |
| `backend/widyu-api` | API 서버(Controller, Service, Repository, 외부 연동) |
| `backend/widyu-domain` | JPA 엔티티, Redis 해시, 도메인 타입 |
| `admin` | 관리자 화면(React SPA) |
| `docs` | Architecture, ADR, LLD, 운영 문서 |
| `monitoring` | Prometheus, Grafana, Loki 설정과 알림 중계 |
| `k6` | 부하 테스트 스크립트 |
| `scripts` | CI, DB 이관, 하네스 검사 스크립트 |
