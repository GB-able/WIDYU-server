# backend/AGENTS.md

백엔드 도메인 지도·불변식·주의사항입니다. 공통 규칙·아키텍처 패턴은 루트 [AGENTS.md](../AGENTS.md)를 참조하세요.
상세 설계·의사결정은 [docs/lld](../docs/lld)·[docs/adr](../docs/adr)에 있으니 해당 도메인 작업 전 먼저 읽으세요.

## 아키텍처 패턴

- 여러 서비스 조합은 Facade, OAuth 제공자별 처리는 Strategy + Factory를 사용한다.
- 가족 접근은 @ValidateFamilyAccess AOP 또는 명시적 권한 검사 경로를 해당 ADR/LLD에 맞춰 적용한다(ADR-0002·0020).
- 도메인 간 알림은 이벤트, 조회는 Spring Data JPA(메서드 이름 쿼리, `@Query` JPQL)로 작성한다. QueryDSL은 쓰지 않는다(ADR-0044).
- WebSocket STOMP 인증·구독 인가를 확인하고 SimpMessagingTemplate으로 전송한다. 위치 데이터는 Redis에 저장한다.

## Core Domain Modules

`com.widyu.global`은 공통 인프라 (`config`, `security`, `websocket`, `aspect`, `error`, `filter`, `util`, `properties`, `infrastructure`). 도메인 패키지는 아래:

### `auth` — 인증
- Multi-provider OAuth (Apple/Naver/Kakao) + 로컬 SMS 인증
- 토큰 3종: Access(단기, `Bearer`) / Refresh(Redis TTL) / Temporary(회원가입 1회용, 30분)
- SMS 플로우: 발송 → 코드 검증 → Temporary Token → 회원가입 → JWT. Apple은 전화번호 별도 수집. → ADR-0002, LLD-0004

### `member` — 회원 (가족 도메인)
- `Member` + `MemberType`(SENIOR/GUARDIAN), `MemberRole`(ADMIN/USER/TEMPORARY)
- **가족 모델 (다중 시니어)**:
  - `Family`: 가족 그룹, `familyCode`(6자). 시니어 등록 시 자동 생성
  - `FamilyMembership`: 보호자-가족 연결. `isLeader`(방장)·`isRepresentative`(대표 비상연락처)·`nickname`
  - `SeniorProfile`: 시니어 프로필, `Family` FK, `inviteCode`(7자)
  - **핵심 불변식**: 회원 1명 = 가족 1개 (시니어 `SeniorProfile.family` FK / 보호자 `FamilyMembership` unique). 가족 1개에 시니어·보호자 다수 가능
- `PointHistory`: 적립(EARN)/사용(USE) 내역. → ADR-0003

### `album` — 앨범
- 사진/영상 CRUD + S3. `AlbumLike`·`AlbumComment`(댓글+답글 2단계)·`AlbumView`·`AlbumUnlock`
- **불변식**: Feed 쿼리는 `status=ACTIVE`만 (PROCESSING 자동 제외). Status enum: ACTIVE/INACTIVE/DELETED/PROCESSING
- 비동기 업로드: 사진 즉시(sync) → 영상 `@Async`(FFmpeg 썸네일→S3→ACTIVE, 실패 시 DELETED). → LLD-0006·0012·0013, ADR-0004·0010·0011
- 잠금해제: 50포인트, `AlbumUnlock`, 이후 영구 접근. 잠금 판정은 `AlbumPermissionService.isUnlockedFor` 하나다(보호자가 조회하는 경우와 시니어가 작성한 앨범은 잠기지 않음. 잠기는 것은 시니어가 보호자 작성 앨범을 볼 때). 잠금 전에는 좋아요·댓글 작성이 403 `ALBUM_UNLOCK_4031`이고 상세 `comments`가 빈 배열이다 → LLD-0021
- **카운터(좋아요·댓글·조회 수)는 `AlbumRepository`의 원자 UPDATE로만 바꾼다**. 엔티티 필드를 고쳐 저장하지 않는다. 좋아요·댓글은 카운터 UPDATE(앨범 행 배타 잠금)를 자식 INSERT보다 먼저 해 외래키 공유 잠금 교착을 피한다. `Album`은 `@DynamicUpdate`라 삭제·캡션 수정이 카운터를 덮지 않는다 → LLD-0099·0151

### `fcm` — 푸시 알림
- `@EventListener` 이벤트 아키텍처. `MemberNotificationSetting`(회원×카테고리 unique)
- `FcmCategory`: ALL, ALBUM, TARGET, HEALTH_SCHEDULE, WALK, MEDICINE_SCHEDULE, HEART_MESSAGE, SAFE_ZONE

### `pay` — 결제·포인트
- **불변식**: 결제는 포인트를 충전·환수하지 않는다(ADR-0029). 시니어 가입 시 100포인트 지급, 앨범 잠금해제 50포인트 차감. TossPayments 연동
- 결제 트랜잭션 경계·멱등성은 → LLD-0003·0015·0016·0017, ADR-0012
- 앨범 해제는 `READ_COMMITTED`에서 시니어 포인트 행을 먼저 잠그고(`refresh(..., PESSIMISTIC_WRITE)`) 중복을 확인한다. 같은 시니어의 동시 해제가 교착(503) 대신 `ALBUM_UNLOCK_4001`로 끝난다 → LLD-0069 (#1025)

### `goal` — 건강 목표
- `medicine`(복약 스케줄·알람 인증), `walk`(`SeniorProfile.defaultWalkGoal`: 500~10,000보, 정한 적 없으면 null #1003), `healthschedule`, `addressbookmark`, `home`(가족 멤버 조회)
- **목표 캘린더 월 범위**: 약 복용·걷기 월간과 건강 일정 캘린더는 이번 달(KST) 기준 앞뒤 12개월만 조회한다(400 `GOAL_4000`). 보호자의 약 복용 월간은 미래 달도 400(`GOAL_4001`). 검사는 `GoalMonthValidator` 한 곳이다(#1005)
- **복약 불변식**: 알람 ±30분 이내에만 인증 제출, 같은 날 동일 스케줄 중복 불가, 월별 준수율 통계. → LLD-0007·0008·0009
- **오늘 복약 현황은 `TodayMedicationQuery` 한 곳에서 만든다**: 목표 홈(시니어, 보호자)과 홈 카드(시니어, 보호자)가 같이 쓴다. 오늘 유효한 일정의 인증만 남기고, 같은 일정에 인증이 여럿이면 가장 먼저 한 인증을 대표로 고른다. 다음 일정 고르기는 `TodayMedication.nextSchedule`이다. 화면마다 따로 집계하지 않는다(#1059)

### `heart` — 심박수 (독립 도메인)
- 심박 측정값 1건을 1초마다 수신 → AI(`POST /api/hr`) 1회 호출 → 즉시 판정·저장
- `alert=true`인 EMERGENCY 시 `HeartRateEmergency` 기록 + 보호자 FCM
- **AI 응답 중 `alert`·`level`만 사용**. `reason`(서맥·빈맥 등 사유)·`layer`(L0 고정임계값/L1 개인기준선)·`baseline_source`는 폐기 — 개인화는 `context=REST`에서만 동작
- REST(`HeartRateController`) + WebSocket(`HeartRateWebSocketController`) 이중 지원
  - 시니어 전송: `/app/heart-rate/send-single`(1건)
  - 보호자 구독 `/topic/heart-rate/{memberId}` / ACK `/user/queue/heart-rate/result`
  - 단건 경로만 지원하며 결과 ACK는 발신 세션에만 전달한다 → ADR-0017, LLD-0023
- **위급 사이클**: 위험 감지 후 5분 유지, 그 안에 재감지되면 마지막 감지 기준 연장. "마지막 감지 + 5분" == "최근 5분 내 감지 존재"이므로 상태를 저장하지 않고 조회 윈도우로만 판정. **그래프 조회 범위 산정에만 사용**하며, `/emergency/recent`는 사이클과 무관하게 최근 15분 내 기록 유무만 반환
- **조회 범위 규칙**: 그래프는 응급 화면이므로 events·max·min·firstEmergency가 **진행 중인 사이클 시작 5분 전 ~ 현재**. 사이클 없으면 빈 배열. `emergencyHistory`의 count·events는 전체 기간이지만 `totalDuration`은 현재 사이클 지속 시간(첫 감지~마지막 감지, 분). 갱신(`/graph/refresh`)은 `since` 지정 시 그 이후 신규 이벤트만, 미지정 시 최근 5개
- 수신한 단건 심박은 AI 판정 후 즉시 최신값에 반영한다.
- **「지금」의 심박은 최근 30초 안에 잰 값뿐이다**(`HeartRateFreshness`). 홈 카드 착용 여부, `/heart-rate/status`, 그래프 `current`가 같은 기준을 쓰고 그보다 오래되면 `UNKNOWN`·값 null이다. 위급 이력·그래프 이벤트·단건 전송 응답은 이 기준을 적용하지 않는다(#1023)
- AI: Docker `ryuchanghoon/widyu-ai-ver7:latest` port 5000, multi-arch. → LLD-0010·0019·0020, ADR-0008·0013·0014
- **본인 기준(낮, 밤 평소 값, 변동 폭, 기준이 선 날짜)은 `heart_baseline`에 둔다**. `ai.baseline-sync-enabled`(기본 false)를 켜면 `HeartRateAnomalyDetector`가 AI 요청마다 그 회원의 기준을 `baselines`로 싣고 응답의 `baselines` 중 바뀐 구간만 저장한다. 계산은 AI가 하고 서버는 저장만 한다(계산 주체는 미결정). 형식 오류, DB 실패가 판정을 막지 않고 기준 값은 로그에 남기지 않는다 → LLD-0208
- **ver3(0단계) 원값 전송(기록만)**: `ai.stage0.url`이 있을 때만 워치 가속, 심박, 착용, 시니어로 확인된 위치의 시각과 속도(좌표 없음)를 저장, 처리 직후 회원별 메모리 버퍼에 넣고 전용 단일 스레드가 `지금 − wait` 앞 표본만 `/api/stage0/ingest`로 보낸다. 넣기는 예외를 던지지 않고 응답 판정은 쓰지 않는다 → LLD-0220

### `location` — 실시간 위치
- `realtime`(WebSocket), `parentlocation`(REST). 시니어 발신 → family 검증 → 보호자 `/topic/location/{seniorId}` 구독
- **SUBSCRIBE 거부는 버리되 알린다**: 위치, 심박 토픽의 가족 인가가 실패하거나 허용 목록 밖이거나 목적지가 없으면 구독을 버리고, 인증된 세션이면 그 세션 `/user/queue/errors`에 `{error: "FORBIDDEN", message, destination}`을 보낸다. 대상이 없는 회원인지 가족이 아닌지는 가리지 않는다. STOMP ERROR 프레임은 연결을 닫으므로 쓰지 않는다 → LLD-0032 6절(#1027)
- 위치 이력 Redis 저장. → LLD-0001, ADR-0007

### `mypage`
- 시니어/보호자 분리(`SeniorMyPageService`·`GuardianMyPageService`·`MyPageProfileService`). Query/Command 분리 → LLD-0018

## Redis 임시 데이터

쿼리 캐시가 아닌 **TTL 기반 임시 저장**. `@RedisHash` + `@TimeToLive`로 자동 만료.

| 키 | 용도 |
|----|------|
| `RefreshToken` | JWT 리프레시 토큰 |
| `VerificationCode` | SMS 인증코드 (단기 TTL) |
| `TemporaryMember` | 회원가입 임시 상태 (30분) |
| `OAuthState` | OAuth CSRF 방지 |
| `SeniorLocation` | 실시간 위치 + 이력 |

## 설정 · 외부 연동

- **Profile**: `application.yml`에 그룹(local/dev/test) 정의, 관심사별 `application-*.yml` 분리(datasource·security·oauth·fcm·pay·redis·s3·coolsms·video·medicine·actuator).
- **외부 연동**: Firebase FCM, AWS S3(버킷 정책 접근제어, `PUBLIC_READ` ACL 미사용), Apple/Naver/Kakao OAuth, TossPayments, Coolsms(SMS), FFmpeg, 공공 약품 API, AI Heart Rate(Flask).
- **엔티티/영속성**: `@Entity`는 `widyu-domain`, `BaseTimeEntity`로 `createdAt`/`updatedAt` 자동. 테스트는 H2 in-memory(`application-test.yml`).
- **스키마 변경**: 테이블, 컬럼, 인덱스 변경은 `widyu-api`의 `src/main/resources/db/migration`에 Flyway 버전 파일(`V<다음 번호>__<설명>.sql`)로만 한다. 이미 머지된 버전 파일은 고치지 않고 새 버전을 더한다. dev와 prod는 `ddl-auto: validate`라 엔티티만 바꾸고 버전 파일을 빠뜨리면 기동이 멈춘다. 새 파일 확인은 `FlywayMigrationMySqlTest`(일회용 MySQL)로 한다. `scripts/mysql/*.sql`은 도입 전 이력이라 지우지 않지만 스키마 변경 스크립트를 새로 더하지 않는다(LLD-0154).

## 백엔드 코딩 주의사항

- **Swagger**: `controller/docs/`에 별도 `Docs` 인터페이스로 문서화 — 컨트롤러 본문은 깔끔하게 유지.
- **요청 검증 위치**: `Docs` 인터페이스를 구현하는 컨트롤러는 `@RequestParam`·`@PathVariable`의 제약(`@Min`·`@Max` 등)과 `@Valid`를 **Docs 인터페이스 메서드에** 선언하고, 구현과 맞춘다. 구현 쪽에만 붙이면 Hibernate Validator가 `HV000151`(오버라이드 메서드의 파라미터 제약 변경)을 던져 정상 요청까지 500이 된다. 저장 필드에는 엔티티 컬럼 길이에 맞춘 `@Size`를 붙인다(LLD-0085).
- **`@Async` 비동기**:
  - `@Async` 메서드는 **별도 빈**에 배치 (self-invocation 프록시 우회 방지)
  - `MultipartFile`은 요청 종료 후 삭제되므로 `File`로 변환해 async 스레드에 전달
  - 새 스레드는 호출자 트랜잭션을 전파받지 못하므로, DB 작업이 있는 `@Async` 메서드에는 `@Transactional`을 직접 선언한다 (정적 검사에서 누락 시 실패)
  - 임시 파일은 `finally`에서 삭제
- **enum 컬럼**: `@Enumerated(EnumType.STRING)`에는 `@JdbcTypeCode(SqlTypes.VARCHAR)`와 `@Column(length = n)`을 함께 단다. 빠뜨리면 Hibernate 6이 MySQL native `ENUM(...)`으로 매핑해, 값을 더할 때마다 ALTER가 필요하고 dev, prod validate가 VARCHAR 컬럼과 어긋난다고 기동을 멈춘다. 버전 파일에서도 VARCHAR로 만들고 enum 값 CHECK 제약을 걸지 않는다. 그러면 enum 값 추가에 스키마 변경이 필요 없다(LLD-0155).

## 테스트 작성 규칙

**프레임워크**: JUnit 5 + Mockito (`@ExtendWith(MockitoExtension.class)`), H2 in-memory (`application-test.yml`).

1. **DAMP > DRY** — `@BeforeEach`로 상태 공유 금지. 반복 객체 생성은 Fixture 클래스로 분리해 각 테스트를 독립적으로 유지한다.
2. **결과를 검증한다** — 상태 변화를 우선 검증한다. 외부 호출, 이벤트 발행, 삭제 같은 부수효과는 `verify(...)`로 검증할 수 있다.
3. **AAA 패턴** — `// given / when / then` 주석으로 구분한다.
4. **명세에 비즈니스 행위를 담는다** — 메서드명은 한글 언더스코어(`관리자_정보로_가입한다`), `@DisplayName`은 `<행위>하면 <결과>한다/반환한다/예외가 발생한다` 형식. "성공·실패·테스트" 접미사 금지.
5. **BDDMockito** — `given(...).willReturn(...)` 사용 (`when/thenReturn` 금지).
6. **예외 테스트** — `assertThatThrownBy(() -> ...).isInstanceOf(BusinessException.class)`.

**테스트 구분**: Unit(도메인 모델·비즈니스 로직) / Integration(주요 흐름·DB 등 외부 의존성) / E2E(사용자 흐름 전체).

## 검증 환경

Java 21이 필요하다. H2 테스트 외에 실제 Redis를 사용하는 통합 테스트도 있으므로 로컬 Redis가 필요할 수 있다(CI는 Redis 서비스를 제공한다). Domain 변경은 API 소비자 테스트도 수행한다. 엔티티 변경 시 ERD 갱신, 스키마 변경 시 LLD에 버전 파일 이름을 기록한다.
