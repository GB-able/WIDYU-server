# LLD-0240: 네이버 토큰이 위듀 앱에 발급된 것인지 확인

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1371 |
| 관련 ADR | ADR-0002 (JWT 인증/인가) |
| 작성자 | Claude |
| 작성일 | 2026-12-28 |

## 1. 목적 / 배경

네이버 로그인은 앱이 보낸 액세스 토큰으로 회원 정보만 조회한다. 그 토큰이 위듀 앱에 발급된 것인지 보지 않으므로, 다른 네이버 앱에 로그인한 사람의 토큰으로도 위듀에 로그인할 수 있다. 처음 보는 네이버 계정은 전화번호로 기존 회원을 찾으므로(LLD-0149), 번호가 같고 다른 로그인 수단이 없는 회원은 바로 토큰 쌍이 발급된다.

카카오는 토큰 정보 조회로 앱 ID를 대조한다(#1254). 네이버에는 토큰의 발급 앱을 알려 주는 API가 없다. `/v1/nid/verify` 응답에도 Client ID가 없다(#1254 조사).

## 2. 범위

### In scope
- 변경 모듈: widyu-api
- 네이버 로그인 때 리프레시 토큰을 위듀의 Client ID와 Secret으로 갱신하고, 새로 받은 액세스 토큰으로만 회원 정보를 조회한다.

### Out of scope
- 거절된 토큰을 401로 답하는 것. 카카오, Apple과 함께 #1334에서 한다. 지금은 카카오의 앱 불일치와 같은 502다.
- 소셜 계정 연동 때 기존 계정의 소유 확인(#1050).
- 네이버 OIDC(`id_token`) 전환. 앱 수정이 필요하다(9절).

## 3. 인터페이스 / API

경로와 응답은 그대로다. 네이버 요청의 `refreshToken`이 필수가 된다. 위듀케어 앱은 이미 보내고 있다(`3b6dff3`의 `onboarding_view_model.dart`, `auth_service.dart`).

```http
POST /api/v1/auth/guardians/sign-in/social?provider=naver
```

```json
{ "accessToken": "...", "refreshToken": "..." }
```

네이버로 보내는 갱신 요청. 앱이 쓰는 네이버 Android SDK 5.10.0의 갱신과 항목이 같다. 비밀값이 주소에 남지 않게 폼으로 보낸다.

```http
POST https://nid.naver.com/oauth2.0/token
Content-Type: application/x-www-form-urlencoded

grant_type=refresh_token&client_id=...&client_secret=...&refresh_token=...
```

네이버는 거절도 **HTTP 200**으로 답하고 본문에 `error`를 담는다. 2026-12-28에 가짜 값으로 보내 `{"error":"invalid_request","error_description":"invalid client_info"}`와 200을 확인했다. 그래서 상태 코드가 아니라 본문으로 판단한다.

## 4. 데이터 모델

변경 없음. 갱신해도 저장하는 리프레시 토큰은 앱이 보낸 값 그대로다. 네이버 SDK도 갱신 뒤 액세스 토큰만 바꾼다. DTO `NaverTokenResponse`를 더한다.

## 5. 처리 흐름

1. `accessToken`이나 `refreshToken`이 비었으면 거부한다.
2. 리프레시 토큰을 갱신한다. `error`가 있거나 `access_token`이 없으면 거부한다.
3. 2번에서 받은 액세스 토큰으로 회원 정보를 조회한다. 이후는 기존과 같다.

앱이 보낸 액세스 토큰은 조회에 쓰지 않는다. 두 토큰이 같은 사람 것이라는 보장이 없어, 자기 리프레시 토큰과 남의 액세스 토큰을 섞어 보내면 2번을 통과하기 때문이다.

| 대안 | 채택하지 않은 이유 |
| --- | --- |
| 액세스 토큰을 `/v1/nid/verify`로 확인 | 응답에 Client ID가 없어 발급 앱을 알 수 없다 |
| OIDC `id_token`의 `aud` 확인, 인가 코드 방식 | 앱 로그인 방식과 요청 본문이 바뀐다. 구버전 앱은 계속 뚫린 채로 남는다 |

근거: OAuth 2.0은 리프레시 토큰을 발급받은 client에 묶고, 갱신 때 서버가 이를 확인하도록 정한다([RFC 6749 6절](https://www.rfc-editor.org/rfc/rfc6749#section-6)).

## 6. 예외 / 에러 처리

| 경우 | 응답 | 로그 |
| --- | --- | --- |
| `refreshToken` 없음 | 400 `NAVER_4000` | WARN |
| 갱신 거절(다른 앱, 만료, 폐기된 토큰) | 502 `NAVER_5000` | WARN에 네이버의 `error`와 설명. 토큰은 남기지 않는다 |
| 네이버 장애, 시간 초과 | 502 `NAVER_5000` | ERROR |

## 7. 인수조건 (Acceptance Criteria)

- [x] AC1: 갱신 요청에 위듀의 Client ID, Secret, 앱이 보낸 리프레시 토큰을 폼으로 보낸다.
- [x] AC2: 회원 정보는 갱신으로 받은 액세스 토큰으로 조회하고, 앱이 보낸 액세스 토큰은 쓰지 않는다.
- [x] AC3: 네이버가 200에 `error`를 담거나 `access_token`을 주지 않으면 회원 정보를 조회하지 않고 거부한다.
- [x] AC4: 리프레시 토큰이 없으면 400으로 거부한다.
- [x] AC5: Swagger에 `refreshToken`이 필수라고 나온다.
- [ ] AC6: 개발 서버에서 실제 네이버 계정의 로그인이 된다. **미실행.**
- [ ] AC7: 다른 네이버 앱에서 발급된 실제 토큰이 거절된다. **미실행.** 시험용 네이버 앱이 하나 더 필요하다.

## 8. 영향 범위 / 마이그레이션

- 새 환경변수와 스키마 변경은 없다.
- **서버의 `OAUTH_NAVER_CLIENT_ID`가 앱 빌드에 든 Client ID와 다르면 네이버 로그인이 모두 실패한다.** 지금은 달라도 로그인된다. 서버 값이 개발자센터의 위듀 앱과 같은 것은 확인했지만, 앱 빌드에 든 값은 저장소에 없어 확인하지 못했다. 그래서 운영에 올리기 전에 AC6을 확인한다. 실패하면 로그의 `error`와 설명을 본다.
- 네이버 로그인마다 외부 호출이 한 번 는다.

## 9. 미결정 사항 (Open Questions)

- [ ] 앱이 네이버 Android SDK 6으로 올리면 이 방식을 다시 봐야 한다. 6.0.0은 Client Secret 없이 PKCE로 로그인하고 토큰 주소도 `/oauth2/`로 다르다. 그때는 `id_token`의 서명과 `aud`를 확인하는 방식으로 바꾼다.

## 10. 참고

- [네이버 Android SDK 5.10.0의 토큰 요청](https://github.com/naver/naveridlogin-sdk-android/blob/v5.10.0/Nid-OAuth/src/main/java/com/navercorp/nid/oauth/api/NidOAuthLoginService.kt)
- LLD-0095: 네이버 연동 해제 요청
- LLD-0149: 소셜 계정 연동 안내
