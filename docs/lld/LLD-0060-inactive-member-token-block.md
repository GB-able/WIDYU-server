# LLD-0060: 비활성 회원의 기존 토큰 차단

| 항목 | 값 |
| --- | --- |
| 상태 | Approved |
| Issue | #603 (일부), #1298 (서버 오류 응답) |
| 관련 ADR | ADR-0002 |
| 작성자 | 김동균 (Claude Code) |
| 작성일 | 2026-09-28 |

## 1. 목적 / 배경

JWT 인증 필터는 토큰 서명과 만료만 확인하고 회원 상태는 보지 않는다. 그래서 탈퇴하거나 관리자가 정지한(`Status.INACTIVE`) 회원도, 이미 받은 access token이 만료될 때까지 모든 API를 쓸 수 있다. 관리자 토큰만 요청마다 DB에서 상태를 확인한다(`AdminAccessValidator`). WebSocket 핸드셰이크도 상태를 확인하지 않는다.

## 2. 범위

### In scope

- 변경 모듈: widyu-domain(`ErrorCode`), widyu-api
- REST: `USER` 역할 토큰이면 요청마다 회원이 `ACTIVE`인지 확인하고, 아니면 401 `AUTH_4020`을 반환한다. `ADMIN`은 기존 `AdminAccessValidator`가 이미 같은 확인을 한다.
- WebSocket: 핸드셰이크(JWT 헤더·일회용 WS 토큰 두 경로)에서 회원이 `ACTIVE`가 아니면 연결을 거부한다.

### Out of scope (#603에 남김)

- 이미 열려 있는 WebSocket 세션의 즉시 종료
- 로그인·토큰 재발급 시점의 상태 확인. 발급돼도 위 필터에서 막힌다.
- 로그아웃·비밀번호 변경 시 다른 기기 토큰 폐기(토큰 버전 등)
- 정지와 탈퇴 상태 구분

## 3. 인터페이스 / API

모든 인증 API 공통으로, 비활성 회원 토큰이면 다음을 반환한다.

```json
{ "code": "AUTH_4020", "message": "탈퇴했거나 이용이 정지된 계정입니다." }
```

HTTP 401. 필터가 직접 쓰는 응답 형식은 기존 `writeErrorResponse`와 같다.

## 4. 데이터 모델

변경 없음. `MemberRepository.existsByIdAndStatus(id, status)` 조회를 추가한다(PK 조건).

## 5. 처리 흐름

1. `JwtAuthenticationFilter`가 access token을 검증한다(기존).
2. 역할이 `ADMIN`이면 `AdminAccessValidator.validateMemberId`(기존), `USER`면 `ActiveMemberValidator.validate(memberId)`를 호출한다. 활성이 아니면 `BusinessException(INACTIVE_MEMBER)` → 401 응답.
3. `JwtHandshakeInterceptor`는 memberId를 얻은 뒤 `ActiveMemberValidator.isActive`가 false면 `false`를 반환해 핸드셰이크를 거부한다.

## 6. 예외 / 에러 처리

- 새 에러 코드: `INACTIVE_MEMBER(401, "AUTH_4020", "탈퇴했거나 이용이 정지된 계정입니다.")`
- 회원 행이 없으면 활성이 아닌 것으로 본다.

### 확인 자체가 실패할 때 (#1298)

DB 커넥션을 얻지 못하면 토큰이 맞는지 알 수 없다. 이때 401을 주면 앱이 토큰을 재발급하고 같은 요청을 다시 보내, 바쁜 서버에 요청이 더 몰린다. 위듀와 위듀케어 앱이 모두 그렇게 동작한다(2026-12-28 앱 코드 확인). 5xx 지표에도 잡히지 않는다.

| 경우 | 이전 | 이후 |
| --- | --- | --- |
| 필터의 회원, 관리자 확인이 DB 연결 실패 | 본문 없는 401 | 503 `SRV_5032` |
| 필터의 그 밖의 서버 오류 | 본문 없는 401 | 500 `SRV_5000` |
| WebSocket 핸드셰이크의 회원 확인이 DB 연결 실패 | 401 | 500 |
| 보안 필터가 거절한 잘못된 주소(`//` 등) | 401 | 400 |

- **필터**: `BusinessException`이 아닌 예외를 `HandlerExceptionResolver`에 넘겨 컨트롤러 예외와 같은 `GlobalExceptionHandler`가 응답하고 로그를 남긴다. 처리기가 응답을 만들지 못하면 예외를 그대로 던진다.
- **그 밖의 경로**: 컨트롤러 밖에서 난 오류는 서블릿 컨테이너가 `/error`로 다시 보낸다(오류 디스패치). 이때는 인증 필터가 돌지 않아 401이 됐다. `SecurityConfig`가 오류 디스패치를 허용한다. 이용자가 `/error`를 직접 부르는 요청은 그대로 401이다.
- 확인에 실패한 요청은 어느 경우에도 컨트롤러까지 가지 않는다.

## 7. 인수조건 (Acceptance Criteria)

- [x] `USER` 토큰의 회원이 `ACTIVE`가 아니면 REST 요청이 401 `AUTH_4020`으로 거부되고 컨트롤러까지 가지 않는다.
- [x] `USER` 토큰의 회원이 `ACTIVE`면 기존처럼 인증된다.
- [x] `ADMIN` 토큰은 기존 관리자 확인만 거치고 추가 조회를 하지 않는다.
- [x] WebSocket 핸드셰이크는 비활성 회원이면 JWT·WS 토큰 경로 모두 거부한다.
- [x] `./gradlew :backend:widyu-api:test`가 통과한다.
- [x] DB 커넥션이 모두 쓰이는 중에 유효한 USER, ADMIN 토큰으로 요청하면 503 `SRV_5032`를 받고 401을 받지 않는다. (`AuthenticationServerErrorIntegrationTest`)
- [x] 같은 상황의 WebSocket 연결은 500으로 거부된다.
- [x] 토큰이 없거나 회원이 활성이 아니면 이전과 같이 401이고, `/error`를 직접 불러도 401이다.

## 8. 영향 범위 / 마이그레이션

- `USER` 토큰 요청마다 `SELECT ... WHERE id = ? AND status = ?`가 한 번 늘어난다(PK). 관리자 토큰은 이미 요청마다 조회하고 있다.
- DDL 변경 없음.
- 앱은 `AUTH_4020`을 로그아웃 처리해야 한다. 기존에도 401이면 재로그인으로 보내므로 추가 작업은 없을 것으로 보지만 앱 확인이 필요하다.

## 9. 미결정 사항 (Open Questions)

- 없음. 범위 밖 항목은 #603에서 이어서 정한다.

## 10. 참고

- LLD-0031(관리자 현재 권한 확인)
