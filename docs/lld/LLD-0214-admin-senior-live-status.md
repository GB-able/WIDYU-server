# LLD-0214: 관리자가 어르신 목록과 지금 상태(위치, 심박, 착용)를 읽는다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1245 |
| 관련 ADR | [ADR-0036](../adr/ADR-0036-privacy-records-consent-access-logs.md)(동의, 열람 기록) |
| 관련 LLD | [LLD-0056](LLD-0056-location-access-log.md)(위치 열람 기록), [LLD-0130](LLD-0130-location-access-notice-immediate.md)(열람마다 즉시 통보), [LLD-0141](LLD-0141-location-freshness-and-stay-state-db.md)(위치 신선도), [LLD-0198](LLD-0198-heart-status-live-playback.md)(보호자 심박 지연 재생) |
| 작성자 | Claude / feature-1245 |
| 작성일 | 2026-12-02 |

## 1. 목적 / 배경

위듀 센터 웹 목업이 어르신 목록, 현재 위치, 심박, 워치 착용 여부를 지도에 보여 준다. 센터 웹은 서버를 직접 부르지 않고 중계 서버 하나가 관리자 계정으로 조회만 한다. 관리자 계정 정보는 중계 서버에만 둔다.

지금 관리자가 어르신 데이터를 읽을 길이 없다. 위치 조회(`GET /api/v1/location/realtime/senior/{memberId}`)와 심박 상태(`GET /api/v1/heart-rate/status`)는 가족 보호자만 통과한다.

센터 쪽은 이 두 API에 관리자 예외를 넣어 달라고 요청했다. 그렇게 하지 않고 관리자 전용 API를 따로 둔다.

| 보호자 API에 관리자 예외 | 결과 |
| --- | --- |
| 위치 조회 | 조회마다 어르신에게 위치 열람 통보 푸시(L01)가 즉시 나간다(LLD-0130). 중계 서버가 몇 초마다 부르면 푸시가 쏟아진다. 열람 기록에는 관리자가 「보호자」로 남는다 |
| 심박 상태 | 조회자가 보호자가 아니면 지연 없이 최신값을 준다. 동작은 맞지만 `@ValidateFamilyAccess`(가족 접근 AOP)에 역할 예외를 넣으면 이 AOP를 쓰는 모든 API(앨범, 목표, 사건 등)가 관리자에게 열린다 |

관리자 전용 경로는 기존 `/api/v1/admin/**` 인가(ROLE_ADMIN)와 접속기록(`admin_access_log`, LLD-0057)을 그대로 받는다. 보호자 API와 가족 접근 규칙은 바꾸지 않는다.

## 2. 범위

### In scope
- `GET /api/v1/admin/seniors`: 어르신 목록
- `GET /api/v1/admin/seniors/{memberId}/live-status`: 한 어르신의 마지막 위치, 심박 판정과 BPM, 착용 여부
- `LocationQueryService`에 가족 확인 없는 관리자용 조회(`findLastLocationForAdmin`)를 더한다. 보호자 조회와 응답 조립을 공유한다

### Out of scope
- 보호자 API, `@ValidateFamilyAccess`, 위치 열람 기록 규칙
- 실시간 구독(STOMP). 중계 서버는 REST로 주기 조회한다
- 여러 어르신 상태를 한 번에 주는 묶음 조회. 시연 어르신이 몇 명이라 어르신마다 부른다
- 관리자 토큰 수명, 중계 서버 IP 제한(9절)

## 3. 인터페이스 / API

### 3.1 어르신 목록

`GET /api/v1/admin/seniors?page=0&size=20` (`size` 1~100, `page` 0~10000). `page` 상한은 오프셋(page × size)이 int를 넘어 JPA가 500을 내지 않게 400으로 막기 위한 것이다

- 회원 유형 `SENIOR`, 상태 `ACTIVE`, 탈퇴 시각이 빈 회원만, 회원 ID 내림차순
- 항목: `memberId`, `name`, `profileImage`. **전화번호를 싣지 않는다**(센터로 나가는 자료)
- 페이지 형식은 기존 관리자 목록과 같은 `AdminPageResponse`(`content`, `page`, `size`, `totalElements`, `totalPages`, `hasNext`)

### 3.2 어르신 지금 상태

`GET /api/v1/admin/seniors/{memberId}/live-status`

| 필드 | 내용 |
| --- | --- |
| `memberId` | 어르신 회원 ID |
| `location` | 보호자 마지막 위치 조회와 같은 `LocationUpdateResponse`(좌표, `measuredAtMs`, `receivedAtMs`, `locationSource`, `ageSeconds`, 안심구역 상태). Redis 최신 위치가 없으면 체류 좌표(`STAY`), 그것도 없으면 **null**(보호자 조회는 404) |
| `heartRate` | `HeartRateStatusResponse`(`heartRateStatus`, `heartRate`, `measuredAt`). 최근 30초 안에 잰 값이 없으면 `UNKNOWN`과 `heartRate: null`(#1023). `measuredAt`은 마지막 측정 시각이고 기록이 없으면 null(#1285). 보호자 화면의 10초 지연 재생은 적용하지 않는다 |
| `isWearing` | `heartRate.heartRate`가 있으면 true(#1285 전에는 `measuredAt` 기준). 홈 카드의 「최근 30초 안 심박 수신」과 같은 기준 |

오류: 목록 조건(어르신, `ACTIVE`, 탈퇴 시각 없음)이 아닌 회원은 404 `NOT_FOUND`다. 탈퇴해도 어르신 프로필이 남으므로 중계 서버가 받아 둔 ID로 탈퇴 직전 심박을 읽지 않게 회원 상태를 먼저 본다. 반대로 방장이 가족에서 뺀 어르신은 프로필만 지워지고 회원은 활성으로 남아 목록에 나오므로, 상태 조회는 프로필을 요구하지 않고 회원으로 위치를 읽는다. 관리자 토큰이 아니면 403.

## 4. 처리 흐름

`AdminSeniorController` → `AdminSeniorFacade`

- 목록: `MemberRepository.findByTypeAndStatusAndWithdrawnAtIsNullOrderByIdDesc`
- 상태: 회원 상태 확인(어르신, 활성, 미탈퇴) → `LocationQueryService.findLastLocationForAdmin`(읽기 트랜잭션) → `HeartRateService.getHeartRateStatus`. 퍼사드는 트랜잭션을 두지 않는다

## 5. 불변식

- 관리자 조회는 `location_access_log`를 만들지 않고 어르신에게 통보하지 않는다. `LocationAccessLogService`를 부르지 않는다
- 관리자 요청은 `AdminAccessLogInterceptor`가 `admin_access_log`에 남긴다(누가, 언제, 어느 경로)
- 보호자 `getLastLocation`은 그대로 가족 확인 뒤 위치가 없으면 404다
- 두 경로는 `local`, `dev` 프로필에서만 등록한다(`@Profile`). 운영에서는 경로가 없다. 운영 사용은 9절 고지를 정한 뒤 연다
- 응답, 로그에 전화번호를 넣지 않는다. 좌표를 로그에 남기지 않는다(LLD-0029)

## 6. 테스트

| 시나리오 | 테스트 |
| --- | --- |
| 위치, 체류 정보가 없는 어르신을 관리자가 조회하면 빈 값, 가족 저장소를 보지 않는다 | `RealtimeLocationServiceTest` |
| 가족에서 빠져 프로필이 없는 어르신도 관리자 위치 조회는 최신 위치를 준다 | `RealtimeLocationServiceTest` |
| page 상한을 넘으면 조회하지 않고 400 | `AdminSeniorControllerTest` |
| 최근 심박이 있으면 착용 중, BPM과 위치를 싣는다 | `AdminSeniorFacadeTest` |
| 위치, 최근 심박이 없으면 위치 null, 미착용 | `AdminSeniorFacadeTest` |
| 탈퇴한 어르신은 위치, 심박을 읽지 않고 NOT_FOUND | `AdminSeniorFacadeTest` |
| 보호자 마지막 위치 조회 회귀(권한 없음 403, 위치 없음 404, 체류 좌표) | 기존 `RealtimeLocationServiceTest` |
| 관리자가 아닌 토큰의 `/api/v1/admin/**` 거절 | 기존 `AdminCurrentAuthoritySecurityTest`(경로 규칙 공유) |

## 7. 대안

- **보호자 API에 관리자 예외**: 1절. 통보 푸시 폭주와 AOP 전역 개방 때문에 쓰지 않는다
- **관리자 조회도 열람 기록, 통보**: 시연 중 어르신 폰에 푸시가 계속 온다. 운영에서 센터가 실제 어르신 위치를 본다면 제3자 제공 고지가 필요하고 그때 다시 정한다(9절)

## 8. 한계

- 중계 서버가 어르신마다 1초 간격으로 부르면 어르신 수만큼 요청이 늘어난다. 시연 규모(몇 명)를 전제로 한다
- 관리자 계정 하나를 관리자 웹과 중계 서버가 함께 쓰면 리프레시 토큰이 회원당 하나라 한쪽 로그인이 다른 쪽 재발급을 끊는다(9절)

## 9. 미결정 사항(Open Questions)

- 운영 서버에서 센터가 실제 어르신 위치를 보는 경우 위치정보 제3자 제공 동의와 통보를 어떻게 할지. 이번 범위는 개발 서버 시연 계정이다
- 중계 서버 전용 관리자 계정을 따로 둘지(8절). 현재 권장은 전용 계정
- 중계 서버 IP 허용 목록. 지금 서버에는 관리자 API의 IP 제한이 없다
