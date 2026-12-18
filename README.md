# WIDYU-server

[![CI](https://github.com/GB-able/WIDYU-server/actions/workflows/ci.yml/badge.svg?branch=develop)](https://github.com/GB-able/WIDYU-server/actions/workflows/ci.yml)

시니어(부모)와 보호자(자녀, 가족)가 사진과 영상을 공유하고, 보호자가 어르신의 실시간 위치와 심박 이상을 알림으로 받는 서비스의 백엔드입니다. 시니어 앱(위듀), 보호자 앱(위듀케어), 관리자 화면이 이 서버를 씁니다.

## 개발

| 역할 | 이름 |
| --- | --- |
| 백엔드(1인) | [김동균](https://github.com/dongkyun0713) |

## 아키텍처

<p align="center"><img src="docs/images/architecture.svg" alt="WIDYU 인프라 아키텍처" width="900"></p>

EC2 한 대에서 Docker Compose로 Nginx, Spring Boot, Redis, AI 심박 서버, 모니터링을 띄우고, MySQL은 RDS, 미디어는 S3, 푸시는 FCM을 씁니다. GitHub Actions가 이미지를 만들어 배포하고, Grafana가 에러 로그를 Discord로 알립니다. 흐름별 상세는 [Architecture](docs/architecture/README.md)에 있습니다.

## 기술 스택

| 영역 | 사용 기술 |
| --- | --- |
| 서버 | Java 21, Spring Boot 3.3.5, Spring Data JPA, Spring Security(OAuth2 Client), WebSocket(STOMP) |
| 저장소 | MySQL 8(Flyway 이관), Redis 7, AWS S3 |
| 외부 연동 | Firebase Cloud Messaging, Toss Payments, 심박 판정 AI 서버 |
| 배포, 관측 | Docker Compose, Nginx, GitHub Actions, Prometheus, Grafana, Loki |
| 관리자 화면 | React 19, TypeScript, Vite |

## 주요 기술 결정

- 밀린 위치가 몰릴 때 위치 한 건이 DB 커넥션 두 개를 쥐어 풀이 교착되던 문제를 한 개만 쓰게 바꿔, 800건 동시 처리의 실패를 296건에서 0건으로 줄였습니다. [PR #927](https://github.com/GB-able/WIDYU-server/pull/927)
- DB가 응답하지 않아도 심박 위급 알림이 가도록 Redis Stream 저하 경로를 두었습니다. 장애 주입 테스트에서 40건 모두 발송, 중복 0건이었습니다. Kafka는 단일 서버에서 장애 지점만 늘어 택하지 않았습니다. [PR #774](https://github.com/GB-able/WIDYU-server/pull/774), [ADR-0040](docs/adr/ADR-0040-degraded-emergency-alert-without-database.md)
- 결제는 PG 호출을 DB 트랜잭션 밖으로 빼고 멱등 키로 중복 승인을 막았습니다. [ADR-0016](docs/adr/ADR-0016-payment-pg-call-transaction-separation.md), [ADR-0012](docs/adr/ADR-0012-payment-cancel-idempotency.md)

그 밖의 결정과 대안 비교는 [ADR 목록](docs/adr/README.md)에 있습니다.

## 설계 문서

| 문서 | 담는 내용 |
| --- | --- |
| [Architecture](docs/architecture/README.md) | 현재 흐름, 정합성 경계, 장애 대응과 한계 |
| [ADR](docs/adr/README.md) | 중요한 선택마다 문제, 실제 검토한 대안, 선택 이유 |
| [ERD](docs/erd/ERD-0001-initial-domain.md) | 실제 테이블, 컬럼, enum, 인덱스. 엔티티를 바꿀 때 함께 고칩니다 |
| [LLD](docs/lld/README.md) | API, 테이블, 상태 전이, 예외, 인수조건. PR 본문의 기준 |

## 개발 방식

- 이슈 → LLD → 테스트 시나리오 → 구현 → PR 순서로 작업합니다.
- CI는 변경된 줄의 코드 규칙(삼항 연산자 금지, 서비스의 DTO 직접 생성 금지 등), 백엔드 테스트, 관리자 화면 빌드를 검사합니다.
- Claude Code와 Codex로 구현하고, push 전에 Codex가 변경을 검수해 결함이 남으면 push를 막습니다. 이 게이트는 한 번 걷어냈다가 지적 99개 중 90%가 맞았다는 분석으로 되살렸습니다. ([하네스 운영 가이드](docs/harness/codex.md))
- 개발 규칙은 [AGENTS.md](AGENTS.md)에 있습니다.

## 실행

```bash
./gradlew :backend:widyu-domain:test :backend:widyu-api:test   # 테스트(CI와 같은 명령, Redis만 필요)
./gradlew :backend:widyu-api:bootRun --args='--spring.profiles.active=local'
cd admin && npm ci && npm run dev                              # 관리자 화면
```

서버를 띄우려면 MySQL, Redis 접속 정보와 JWT 비밀값 세 개(`JWT_ACCESS_TOKEN_SECRET`, `JWT_REFRESH_TOKEN_SECRET`, `JWT_TEMPORARY_TOKEN_SECRET`)가 환경변수로 필요합니다. JWT 비밀값은 각각 32바이트 이상이고 서로 달라야 하며, 그렇지 않으면 기동하지 않습니다. 나머지 변수 이름은 `backend/widyu-api/src/main/resources/application-*.yml`의 `${...}`를 따릅니다.

## 디렉터리

| 경로 | 내용 |
| --- | --- |
| `backend/widyu-api` | API 서버(Controller, Service, Repository, 외부 연동) |
| `backend/widyu-domain` | JPA 엔티티, Redis 해시, 도메인 타입 |
| `admin` | 관리자 화면(React SPA) |
| `docs` | Architecture, ADR, ERD, LLD, 운영 문서 |
| `monitoring` | Prometheus, Grafana, Loki 설정과 알림 중계 |
| `k6` | 부하 테스트 스크립트 |
| `scripts` | CI, DB 이관, 하네스 검사 스크립트 |
