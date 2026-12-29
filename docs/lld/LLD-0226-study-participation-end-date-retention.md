# LLD-0226: 실증 참여 종료일에서 1년이 지나면 참가자 자료를 보관 정리 대상에 넣는다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.
> LLD 하나 = PR 하나가 원칙. "하나의 PR에 넣기엔 diff가 너무 많다(파일 15개 이상)"면 LLD를 분리한다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review (구현 #1276) |
| Issue | #1276 |
| 관련 ADR | [ADR-0043](../adr/ADR-0043-retention-purge-and-withdrawal-deletion.md) 결정 4의 참가자 기준을 바꾼다(2026-12-13 기획자 답변). [LLD-0052](LLD-0052-study-participation-record.md)(실증 참여 기록)에 종료 API를, [LLD-0136](LLD-0136-retention-purge-job.md)(보관 기간 정리)과 [LLD-0224](LLD-0224-retention-exempt-participant-push-records.md)(긴급 알림 발송 행)의 참가자 조건에 종료일 기준을 더한다. LLD-0224 9절 2번의 답이다 |
| 작성자 | Claude |
| 작성일 | 2026-12-13 (초안, 구현 반영) |

## 1. 목적 / 배경

보관 기간 정리(LLD-0136)는 실증 참가자의 연구 자료를 지우지 않고 남긴다. 참가자 기준은 「연구 자료 삭제 처리를 마치지 않은 참여 기록이 있는 회원」 하나다. 그런데 삭제 처리 시각(`deletion_processed_at`)은 철회한 참여에만 찍을 수 있고, 참여를 마친 날을 적는 칸도 없다. 그래서 실증을 정상적으로 마친 참가자의 심박, 센서, 위치, 판정, 사건, 긴급 알림 발송 기록은 끝없이 남는다.

기획자 답변:

- 2026-12-12: 「실증 참여자는 자동 삭제에서 빼서 보관하기로 했습니다(참여 종료일부터 1년).」
- 2026-12-13: 「서버에 참여 종료일 칸을 두고, 종료일에서 1년이 지나면 그 참여를 다시 보관 정리 대상에 넣어 주세요. 종료일은 실증이 끝날 때 저희가 관리자 API로 넣겠습니다. 그 전까지 자료가 남는 것은 괜찮습니다.」

이 LLD는 참여 기록에 종료일 칸을 두고, 관리자가 종료일을 넣는 API를 더하고, 보관 정리의 참가자 기준에 「종료일이 없거나 종료일에서 1년이 지나지 않음」을 더한다. 운영 서버는 아직 없고 개발 서버의 정리는 `dry-run`(기본 `true`)이라 지금은 건수만 바뀐다.

## 2. 범위

### In scope
- 변경 모듈: widyu-domain(`StudyParticipation`, `StudyParticipationHistory`, `StudyParticipationHistoryType`, `AdminAction`, `ErrorCode`), widyu-api(실증 참여 서비스, 컨트롤러, Swagger, DTO, `RetentionTarget`, `RetentionPurgeRepository`), Flyway `V22`, 테스트.
- `study_participation.ended_on`(참여 종료일, 한국 날짜)과 같은 칸의 이력 스냅숏.
- 관리자 API `PUT /api/v1/admin/studies/participations/{participationId}/end`: 종료일을 넣고 상태를 `ENDED`로 바꾼다. 다시 부르면 종료일만 고친다.
- 조회와 모든 실증 참여 응답에 `endedOn`을 싣는다.
- 보관 정리의 참가자 조건(`RetentionTarget`의 참가자 하위 질의) 한 곳을 바꿔 연구 자료 8개 표와 `fcm_outbox` 긴급 알림 조건에 함께 건다.
- 문서: 이 LLD, LLD-0052, LLD-0136, LLD-0224의 가리키는 문장, ADR-0043 결정 4의 개정 메모, ERD, `backend/CLAUDE.md`의 `study`, `retention` 절.

### Out of scope
- 종료일을 지우는 일(`ENDED`를 `ACTIVE`로 되돌리기). 9절 2번.
- 철회한 참여에 종료일 넣기. 종료일 없이 철회한 참여는 지금처럼 삭제 처리 기록으로 정리 대상에 돌아온다. 종료일을 넣은 뒤 철회한 참여는 종료일이 남아, 삭제 처리 전이라도 종료일에서 1년 뒤 대상이 된다(5.2 표). 9절 3번.
- 종료하면서 열린 연구 회차를 닫는 일. 회차는 지금처럼 운영자가 닫는다(5.4절).
- 탈퇴 30일 뒤 삭제(LLD-0187). 탈퇴하면 참가자도 지운다는 결정 그대로다.
- 관리자 웹(`admin/`) 화면. 이 저장소의 관리자 웹은 실증 참여 API를 부르지 않는다(8절). 기획자는 관리자 API로 넣는다고 했다.
- `research_until` 등 IRB 보관 계획 날짜에 따른 자동 삭제. 지금처럼 수동 절차다(LLD-0136 2절).

## 3. 확인한 사실 (코드 기준, `feature/1272` `71b8a968`)

### 3.1 참여 기록의 날짜와 상태 칸

| 칸 | 뜻 | 누가 채우나 |
| --- | --- | --- |
| `consented_at` (DATE, NOT NULL) | 서면 연구동의 서명일 | 등록 요청 |
| `data_policy`, `identified_until`, `pseudonymized_at`, `research_until` (NULL 허용) | IRB 보관 계획. 넷이 전부 있거나 전부 비어야 하고 `identified_until <= pseudonymized_at <= research_until`(`validateRetention`) | 등록, `PATCH .../retention` |
| `status` (VARCHAR 20) | `ACTIVE`, `ENDED`, `WITHDRAWN` | 등록(`ACTIVE`), 철회(`WITHDRAWN`). **`ENDED`로 바꾸는 코드가 없다** |
| `active_key` | `ACTIVE`일 때만 `'1'`. `(study_id, member_id, active_key)` UK | 상태와 함께 `changeStatus`가 채운다 |
| `withdrawn_at`, `withdrawal_scope` | 철회 시각, 범위 | 철회 |
| `deletion_processed_at` (DATETIME) | 철회 뒤 운영자가 연구 자료를 손으로 지운 시각 | `POST .../deletion-processed`. **`WITHDRAWN`에만 찍힌다**(`markDeletionProcessed`) |

### 3.2 참가자 기준을 쓰는 곳

- `RetentionTarget.Refs.PARTICIPANTS` = `(SELECT member_id FROM study_participation WHERE deletion_processed_at IS NULL)` 한 문자열이다. 연구 자료 8개 표(`heart_rate_event`, `sensor_batch`, `sensor_dropped_range`, `location_fix`, `device_heartbeat`, `heart_rate_emergency`, `decision_record`, `incident`)의 `member_id IN P`와 `fcm_outbox`의 긴급 알림 조건(받는 사람이나 관련 회원이 `P`, LLD-0224) 모두 이 문자열을 쓴다.
- 조건 파라미터는 `:bound`, `:cutoff`, `:now`다(`RetentionPurgeRepository.params`). `:now`는 스케줄러가 넘긴 `LocalDateTime.now()`(JVM 기본 시간대)다. 개발 서버 compose는 JVM 시간대를 정하지 않고, 운영 compose는 `-Duser.timezone=Asia/Seoul`이다.
- 그 밖에 `study_participation`을 읽는 곳: 탈퇴 30일 뒤 삭제(`WithdrawnMemberPurgeStep`, 회원의 참여 기록과 이력을 지운다), 회원 행 완전 삭제 가능 여부(`MemberRepository`의 `EXISTS`), 연구 회차 게이트(`requireActiveForRun`, `ACTIVE`만 통과), 회차의 연구 메타데이터 getter(`CollectionRun`, 보관 계획만 읽는다). 수집 모드(`GET /api/v1/sensor/config`)는 열린 회차로 정하고 참여 상태를 보지 않는다.
- 정리 묶음은 참여 기록 전체를 `FOR UPDATE`로 잠근다(`lockParticipants`, LLD-0136 5.3). 상태를 바꾸는 관리자 API는 참여 행을 `PESSIMISTIC_WRITE`로 잠근다(`findForUpdate`).

## 4. 설계

### 4.1 종료일 칸: 새 칸 `ended_on DATE`

있는 칸으로 「참여 종료일」을 나타낼 수 있는지 먼저 봤다.

| 후보 | 판단 |
| --- | --- |
| `research_until`에 종료일 + 1년을 적는다 | 기각. IRB 보관 계획(연구 자료를 언제까지 두는가)이고 정책, 다른 두 날짜와 전부이거나 전무여야 한다. 종료일만 알고 IRB 계획이 없는 참여를 적을 수 없고, IRB 계획을 바꾸면 정리 기준이 따라 바뀐다. 「참여를 마친 날」이라는 사실이 남지 않는다 |
| `identified_until`, `pseudonymized_at` | 기각. 식별 상태로 둘 기한과 가명처리 시점이다. 참여 사실이 아니다 |
| `withdrawn_at` | 기각. 철회 시각이다. 정상 종료와 철회를 섞으면 철회 절차(수동 삭제, 삭제 처리 기록)와 구분이 안 된다 |
| 상태 `ENDED`만 쓴다 | 기각. 날짜가 없어 1년을 셀 수 없다. 상태가 바뀐 시각(`updated_at`)은 다른 변경에도 바뀐다 |
| **새 칸 `ended_on`** | **채택.** 날짜만 둔다. 기획자가 「종료일」을 날짜로 말했고 서명일 `consented_at`도 날짜다 |

`ended_on`은 한국 날짜(KST)다. 시각과 시간대를 받지 않는다. 이력 표 `study_participation_history`에도 같은 칸을 두어, 날짜를 고쳐도 앞 날짜가 스냅숏에 남는다.

### 4.2 관리자 API: 종료하기와 종료일 고치기

`PUT /api/v1/admin/studies/participations/{participationId}/end`, 본문 `{"endedOn": "2027-03-31"}`.

- 같은 값을 다시 보내면 같은 상태가 되므로 `PUT`이다. 잘못 넣은 날짜는 같은 API로 다시 넣어 고친다.
- 상태별 동작:

| 지금 상태 | 결과 |
| --- | --- |
| `ACTIVE` | `ended_on`을 채우고 `ENDED`로 바꾼다. `active_key`가 NULL이 되어 같은 연구, 회원에 새 `ACTIVE` 참여를 등록할 수 있다(LLD-0052 4절의 「종료한 참여는 여러 건 쌓인다」) |
| `ENDED` | `ended_on`만 바꾼다(고치기). 상태는 그대로다 |
| `WITHDRAWN` | 400 `STUDY_4001`(`STUDY_PARTICIPATION_NOT_ACTIVE`). 철회한 참여는 삭제 처리 기록으로 정리 대상에 돌아온다(9절 3번) |

- 날짜 검사: `consented_at <= endedOn <= 오늘(KST)`. 어기면 400 `STUDY_4003`(`STUDY_END_DATE_INVALID`, 새 코드). 서명 전에 끝날 수 없고, 앞날을 넣으면 실제로 끝나기 전에 `ENDED`가 되어 연구 회차를 열 수 없게 된다(9절 4번).
- `endedOn`이 없으면 400 `REQ_4001`(요청 검증), 날짜 형식이 틀리면 400 `REQ_4002`. `yyyy-MM-dd` 문자열만 받는다. Jackson 기본 변환은 배열 `[2026, 12, 1]`과 정수(1970-01-01부터 센 날 수)도 날짜로 바꾸므로 이 요청 전용 변환기(`StudyParticipationEndRequest.IsoDateOnly`)로 막는다. `+02026-12-01`처럼 열 글자가 아닌 문자열도 거절한다.
- 처리마다 같은 트랜잭션에서 `ENDED` 이력 스냅숏(`ended_on` 포함)과 관리자 감사 로그 `STUDY_PARTICIPATION_END`(detail은 식별자만)를 남긴다. 등록, 철회와 같은 방식이다(LLD-0052 5절).
- 응답은 다른 실증 참여 API와 같은 `StudyParticipationResponse`이고 `endedOn`(날짜, 없으면 null)이 늘었다. 등록, 조회, 보관 계획 수정, 철회, 삭제 처리 기록 응답에도 실린다.

`ENDED`인 참여로는 연구 회차를 열 수 없다(`requireActiveForRun`이 `ACTIVE`만 통과, 바꾸지 않음). 철회는 `ENDED`에서도 지금처럼 된다(`withdraw`는 `WITHDRAWN`만 막는다). 철회해도 `ended_on`은 남는다.

### 4.3 보관 정리의 참가자 조건

참가자 집합 `P`를 이렇게 바꾼다. `RetentionTarget.Refs.PARTICIPANTS` 한 곳이다.

```sql
P = (SELECT member_id FROM study_participation
      WHERE deletion_processed_at IS NULL
        AND (ended_on IS NULL OR ended_on >= :keepEndedFrom))
```

- `:keepEndedFrom` = 「`:now`의 한국 날짜」 − 1년. `RetentionTarget.keepEndedFrom(now)`가 계산하고 `RetentionPurgeRepository.params`가 다른 파라미터와 함께 넘긴다. `:now`는 JVM 기본 시간대의 시각이라 JVM 시간대에서 KST로 바꾼 뒤 날짜를 뗀다. 개발 서버처럼 JVM이 UTC여도 03:30(KST) 실행이 전날 날짜로 계산되지 않는다.
- 연구 자료 8개 표의 `member_id IN P`, `fcm_outbox`의 `recipient_member_id IN P OR (related_member_id IS NOT NULL AND related_member_id IN P)`가 이 문자열을 그대로 쓰므로 모두 같은 기준이 된다. 세기(`countTargets`, `countExempt`), 고르기(`findTargetIds`, `findTargetObjects`), 지울 때 조건 다시 걸기(`deleteByIds`)가 같은 문장이다.
- NULL: `ended_on IS NULL OR ...`라 종료일이 빈 참여도 참이나 거짓을 낸다. `P`의 `member_id`는 NOT NULL이라 `IN P`, `NOT (... IN P)`가 NULL을 내지 않는다(LLD-0224 4.3의 조건 그대로).

#### 1년 경계 (답 전 동작, 9절 1번)

- 종료일 D는 **D + 1년이 되는 날(KST)까지 보관하고 그다음 날부터** 정리 대상이다. 종료일 당일을 1년에 넣지 않는다. 예: D = 2026-03-31이면 2027-03-31 실행까지 남고 2027-04-01 03:30 실행부터 대상이다.
- 비교는 날짜끼리다(`ended_on >= 오늘 − 1년`). 시각은 쓰지 않는다.
- 윤년: 2월 29일이 있는 해의 오늘에서 1년을 빼면 2월 28일이 된다(`LocalDate.minusYears`). 그래서 D가 윤년 앞해의 2월 28일이면 하루 더(2월 29일까지) 남는다. 더 오래 남기는 쪽으로만 어긋난다. D = 2월 29일이면 다음 해 2월 28일까지 남는다.
- 대상이 되어도 그날 지워지는 것은 각 표의 보관 기간(30일, 90일, 180일)이 지난 행뿐이다. 종료 뒤 1년 안에 들어온 행은 자기 기간이 지나야 지워진다.

#### 한 회원에게 참여 기록이 여럿일 때

`P`는 회원 단위다(ADR-0043 결정 4). 그 회원의 참여 기록 중 **하나라도** 「삭제 처리 전이고 종료일이 없거나 1년이 지나지 않음」이면 그 회원의 모든 연구 자료가 남는다.

| 그 회원의 참여 기록 | 결과 |
| --- | --- |
| 1년 지난 `ENDED` 하나 | 대상 |
| 1년 지난 `ENDED` + `ACTIVE`(다른 연구나 같은 연구의 새 참여) | 남는다(`ACTIVE`가 종료일이 없다) |
| 1년 지난 `ENDED` + 1년 안 지난 `ENDED` | 남는다 |
| 1년 지난 `ENDED` + 삭제 처리 전 `WITHDRAWN`(종료일 없음) | 남는다(지금처럼 종료일 없는 철회 참여는 삭제 처리 전까지 남는다) |
| 1년 지난 `ENDED` + 삭제 처리 전 `WITHDRAWN`(종료일이 있고 1년 지남) | 대상(참가자 조건은 상태가 아니라 종료일을 본다) |
| 1년 지난 `ENDED` + 삭제 처리 마친 `WITHDRAWN` | 대상 |
| 1년 지난 뒤 철회해 `WITHDRAWN`이 된 참여(종료일 남음) | 대상(종료일 기준이 먼저 풀린다) |
| 1년 안 지난 `ENDED`에 삭제 처리 시각이 찍힌 참여 | 대상. 다만 삭제 처리는 `WITHDRAWN`에만 찍히므로 철회 뒤에만 생긴다 |

어느 참여의 자료인지 가리지 않는다. 새 참여가 시작되면 앞 참여 때의 자료도 함께 남는다. 회차 단위로 가르지 않는 이유는 ADR-0043 결정 4, 대안 5 그대로다(회차 칸이 없는 표가 있다).

### 4.4 다른 곳에 미치는 영향

| 곳 | 영향 |
| --- | --- |
| 보관 정리 잠금(`lockParticipants`) | 그대로. 종료 API가 참여 행을 잠그므로 정리 묶음과 줄을 선다. 종료일을 과거로 고쳐 바로 대상이 되는 회원도 묶음 안에서는 잠금 뒤의 값으로 고른다 |
| 탈퇴 30일 뒤 삭제(LLD-0187) | 그대로. 회원의 참여 기록과 이력을 지운다. 칸이 늘어도 문장이 같다 |
| 회원 행 완전 삭제 여부(`MemberRepository`) | 그대로. 참여 기록이 있으면 회원 행을 남긴다 |
| 연구 회차 게이트 | 바꾸지 않음. `ENDED` 참여로는 새 연구 회차를 열 수 없다 |
| 열린 연구 회차 | 바꾸지 않음. 종료해도 회차는 열린 채이고 자료는 그 회차에 붙는다. 그 자료도 같은 회원 기준이라 종료일 + 1년 뒤 자기 보관 기간이 지나면 대상이다(5.4절, 9절 5번) |
| 회차 내보내기 | 바꾸지 않음. 내보내기는 참여 상태와 종료일을 싣지 않는다 |
| 수집 모드 | 이 설계에서는 바꾸지 않음. 2026-12-29(#1376)부터 열린 회차가 없으면 `ACTIVE` 참여가 `research`를 정하므로, 종료하면 기본 모드로 돌아간다(LLD-0046) |
| 관리자 웹 | 바꾸지 않음. 실증 참여 API를 부르지 않는다. 감사 로그 화면의 종류 목록에 실증 참여 값이 원래 없다 |

ADR-0043 결정 4는 참가자 기준을 `deletion_processed_at` 하나로 적고 「참여 종료일부터 1년」을 미결정으로 남겼다. 이 LLD가 기준을 바꾸므로 결정 4에 개정 메모를 붙인다.

### 4.5 인덱스와 질의 비용

- `study_participation`은 관리자가 등록하는 작은 표다. `ended_on`에 인덱스를 두지 않는다. LLD-0224 10.1의 MySQL 8 실행 계획에서 참가자 하위 질의는 문장마다 한 번 평가되는 `SUBQUERY`였고, 조건이 한 칸 늘어도 같은 모양이어야 한다. 대상 표는 그대로 PK 범위(`range`, `PRIMARY`)로 읽어야 한다. 실제 MySQL 8 `EXPLAIN`으로 확인한다(인수조건 12번, 10.1절).

## 5. 처리 흐름

### 5.1 종료 (`PUT .../end`)

1. 요청 검증: `endedOn` 필수(`@NotNull`).
2. `@Transactional`. 참여 기록을 `PESSIMISTIC_WRITE`로 잠그고 읽는다(`findForUpdate`). 없으면 404 `STUDY_4041`.
3. 엔티티 `end(endedOn, 오늘 KST)`: `WITHDRAWN`이면 400 `STUDY_4001`. 날짜가 서명일 앞이거나 오늘 뒤면 400 `STUDY_4003`. `ACTIVE`면 `changeStatus(ENDED)`(`active_key` NULL). `ended_on`을 바꾼다.
4. 같은 트랜잭션에서 `ENDED` 스냅숏과 감사 로그 `STUDY_PARTICIPATION_END`를 저장한다.
5. `StudyParticipationResponse`를 돌려준다.

### 5.2 보관 정리

LLD-0136 5.1~5.5절 그대로다. 바뀌는 것은 참가자 하위 질의 문자열과 파라미터 `:keepEndedFrom` 하나다.

### 5.3 오늘(KST)

- 종료 API의 「오늘」은 `LocalDate.now(Asia/Seoul)`이다.
- 정리의 「오늘」은 `:now`를 JVM 시간대에서 KST로 바꾼 날짜다(4.3절).

### 5.4 열린 연구 회차와의 관계

종료는 회차를 닫지 않는다. 회차 닫기는 끝 시각과 품질 메모를 받는 별도 운영 절차(`PATCH /api/v1/admin/collection-runs/{runId}/close`)라 종료 API가 대신하면 그 값이 빠진다. 실증이 끝나면 운영자가 회차를 닫고 종료일을 넣는 순서를 권한다. 종료 뒤에도 열린 회차로 들어온 자료는 같은 회원 기준으로 남고 지워진다.

## 6. 예외 / 에러 처리

| 코드 | HTTP | 조건 |
| --- | --- | --- |
| `STUDY_4041` (`STUDY_PARTICIPATION_NOT_FOUND`) | 404 | 없는 참여 식별자 |
| `STUDY_4001` (`STUDY_PARTICIPATION_NOT_ACTIVE`) | 400 | 철회한 참여에 종료일을 넣음 |
| `STUDY_4003` (`STUDY_END_DATE_INVALID`, 신규) | 400 | 종료일이 서명일보다 앞이거나 오늘(KST)보다 뒤 |
| `REQ_4001` (`INVALID_INPUT_VALUE`) | 400 | `endedOn` 없음 |
| `REQ_4002` (`INVALID_REQUEST_FORMAT`) | 400 | 날짜 형식이 `yyyy-MM-dd`가 아님 |

보관 정리의 DB 예외는 LLD-0136 6절대로 그 표만 멈추고 `error_type`을 남긴다.

## 7. 인수조건 (Acceptance Criteria)

종료 API는 서비스 단위 테스트(`StudyParticipationServiceTest`), 요청 검증은 컨트롤러 테스트(`AdminStudyParticipationControllerTest`, MockMvc 단독 구성), 조건은 `RetentionPurgeRepositoryTest`(`@DataJpaTest`, H2), 실제 MySQL은 `RETENTION_MYSQL_URL`이 있을 때만 도는 `*MySqlTest`로 확인한다.

- [x] 1. `ACTIVE` 참여에 종료일을 넣으면 상태가 `ENDED`, `endedOn`이 그 날짜, `active_key`가 null이 되고, `ENDED` 이력 스냅숏(같은 `ended_on`)과 감사 로그 `STUDY_PARTICIPATION_END`가 남는다.
- [x] 2. `ENDED` 참여에 다른 날짜를 넣으면 상태는 그대로이고 `endedOn`만 바뀌며 이력이 하나 더 남는다.
- [x] 3. `WITHDRAWN` 참여에 넣으면 `STUDY_4001`이고 이력과 감사 로그를 남기지 않는다.
- [x] 4. 서명일보다 앞이거나 오늘(KST)보다 뒤인 날짜는 `STUDY_4003`이고 상태와 날짜가 바뀌지 않는다. 서명일 당일과 오늘은 받는다.
- [x] 5. 요청에 `endedOn`이 없으면 400이고 서비스를 부르지 않는다. 있으면 `PUT .../end`가 200과 `endedOn`을 돌려준다.
- [x] 6. 종료한 참여로는 연구 회차를 열 수 없고(`STUDY_4001`), 같은 연구, 회원에 새 `ACTIVE` 참여를 저장할 수 있다.
- [x] 7. 종료일이 「오늘(KST) − 1년」인 참여의 회원 자료는 대상에서 빠지고 제외로 세며, 그보다 하루 앞인 참여의 회원 자료는 대상으로 센다(`heart_rate_event`).
- [x] 8. 1년 지난 `ENDED`와 `ACTIVE`(또는 1년 안 지난 `ENDED`)를 함께 가진 회원의 자료는 남고, 1년 지난 `ENDED`만 가진 회원의 자료는 대상이다. 대상과 제외의 합이 기간 지난 행 수와 같다.
- [x] 9. 같은 기준이 `fcm_outbox` 긴급 알림 조건에도 걸린다: 1년 지난 참가자 어르신의 위급 알림 발송 행은 대상, 1년 안 지난 참가자 것은 제외다.
- [x] 10. 고르기(`findTargetIds`)와 지우기(`deleteByIds`)가 같은 기준을 쓴다: 1년 지난 참가자 행만 지우고 1년 안 지난 참가자 행은 남는다.
- [x] 11. `keepEndedFrom`은 `:now`를 KST 날짜로 바꿔 1년을 뺀다. JVM이 UTC인 2027-03-30 18:30(KST 2027-03-31 03:30)이면 2026-03-31이다.
- [x] 12. 실제 MySQL 8에서 이 PR의 버전 파일을 포함한 버전 파일이 모두 적용되고 엔티티 검증을 통과한다(`FlywayMigrationMySqlTest`). 같은 MySQL에서 7, 8번 자료의 건수가 H2와 같고, `heart_rate_event` 대상 건수 조회의 `EXPLAIN`이 `PRIMARY` 범위 읽기다. 결과를 10.1절에 남긴다.
- [x] 13. 기존 보관 정리, 탈퇴 삭제, 실증 참여 테스트가 기대값을 고치지 않고 통과한다. Swagger에 종료 API와 400 예시가 있다.
- [x] 14. `./gradlew :backend:widyu-api:test :backend:widyu-domain:test`가 통과한다.

## 8. 영향 범위 / 마이그레이션

- **스키마**: `V22__study_participation_ended_on.sql`. `study_participation`, `study_participation_history`에 `ended_on date DEFAULT NULL`. 기존 행은 NULL(종료일 없음)이라 지금과 같은 기준이 된다. NULL 허용이라 이 칸을 모르는 이전 버전으로 되돌려도 INSERT, UPDATE가 된다. 인덱스를 더하지 않는다.
- **enum 값**: `StudyParticipationHistoryType.ENDED`, `AdminAction.STUDY_PARTICIPATION_END`. 두 칸 모두 V2 뒤 CHECK 없는 VARCHAR라 ALTER가 필요 없다(`history_type` VARCHAR(24), `admin_audit_log.action` VARCHAR(50)).
- **Flyway 번호**: 이 PR은 `V22`다. 병합 순서는 #1264(`V21`) → 이 PR → #1271(`V23`)이다. 설정이 `out-of-order: false`(기본)라 나중에 적용되는 쪽 번호가 더 커야 한다. 더 높은 번호가 먼저 적용된 DB에 낮은 번호가 나중에 오면 기동 검증이 실패한다(LLD-0154 「병렬 PR의 버전 번호」). 그래서 **V21(#1264)이 먼저 병합돼야 하고, #1271은 V23을 쓴다.** 번호가 비는 것 자체는 Flyway가 허용한다(지금도 V6, V7, V12~V14가 비어 있다).
- **개발 서버**: `dry-run`이 켜져 있어 지우는 것이 없다. 종료일을 넣은 참가자가 없으면 건수도 그대로다.
- **운영 서버**: 아직 없다.
- **관리자 웹**: 이 저장소의 `admin/`은 실증 참여 API를 부르지 않는다(`client.get/post/patch` 호출 목록에 `/admin/studies`가 없다). 위듀 센터(관리자 API를 부르는 쪽)가 이 저장소 밖에 있으면 그쪽 사용 여부는 확인하지 못했다.
- 고친 파일: 9절 아래 구현 메모와 PR diff.

## 9. 미결정 사항 (Open Questions)

구현은 모든 항목을 「답 전 동작」대로 했다. 답이 오면 해당 항목만 바꾼다.

- [ ] 1. **(기획)** 1년의 경계. 종료일 당일을 1년에 넣는가(D + 1년 당일까지 남기는가, 그 전날까지인가), 날짜만인가 시각까지인가. **답 전 동작: 날짜만 받고 D + 1년이 되는 날(KST)까지 남기며 그다음 날부터 대상(4.3절).** 하루 더 남기는 쪽이다.
- [ ] 2. **(기획)** 종료일을 지울 수 있어야 하나(잘못 종료한 참여를 다시 진행 중으로). **답 전 동작: 지우기는 없다. 날짜는 같은 API로 다시 넣어 고친다.** 되돌리려면 같은 연구, 회원에 새 `ACTIVE`가 이미 있을 수 있어(UK) 규칙을 따로 정해야 한다. 그때까지는 새 참여를 등록하면 그 회원의 자료가 다시 남는다.
- [ ] 3. **(기획)** 철회한 참여에도 종료일을 넣어 1년 뒤 정리 대상에 넣어야 하나. 지금 철회한 참여는 운영자가 수동 삭제를 마치고 삭제 처리를 기록할 때까지 남는다. **답 전 동작: 철회한 참여에는 넣을 수 없다(400 `STUDY_4001`).**
- [ ] 4. **(기획)** 앞날(실증이 끝날 예정일)을 미리 넣어야 하나. **답 전 동작: 오늘(KST)까지만 받는다.** 앞날을 받으면 실제로 끝나기 전에 `ENDED`가 되어 연구 회차를 열 수 없다.
- [ ] 5. **(기획, 운영)** 종료일을 넣을 때 그 참가자의 열린 연구 회차를 함께 닫아야 하나. **답 전 동작: 닫지 않는다. 운영자가 회차를 닫고 종료일을 넣는다(5.4절).**

## 10. 참고

- 참여 기록: LLD-0052 3~5절, `StudyParticipationService`
- 보관 정리 조건과 잠금: LLD-0136 4.1, 5.2, 5.3절, `RetentionTarget`, `RetentionPurgeRepository`
- 긴급 알림 발송 행 조건: LLD-0224 4.2, 4.3절
- Flyway 번호 규칙: LLD-0154

### 10.1 실제 MySQL 8 확인 (인수조건 12번)

- 일시와 환경: 2026-12-13, 로컬 Docker `mysql:8.0`(8.0.44, 기본 설정), `127.0.0.1:13376`에만 바인딩한 일회용 컨테이너 `widyu-mysql-1276`, 시험용으로 새로 정한 비밀번호와 DB `schema_check_1276`, `retention_1276`. 개발, 운영 DB에는 접속하지 않았다. 실행 뒤 컨테이너와 볼륨을 지웠다.
- 명령: `SCHEMA_MYSQL_URL=jdbc:mysql://127.0.0.1:13376/schema_check_1276 RETENTION_MYSQL_URL=jdbc:mysql://127.0.0.1:13376/retention_1276 DB_USERNAME=root DB_PASSWORD=<시험용> ./gradlew :backend:widyu-api:test --tests 'com.widyu.global.db.FlywayMigrationMySqlTest' --tests 'com.widyu.retention.repository.RetentionParticipantEndMySqlTest' --tests 'com.widyu.retention.repository.RetentionOutboxExemptMySqlTest' --rerun`. 8건 통과.

**버전 파일 적용**

이 확인은 파일 이름이 `V23__study_participation_ended_on.sql`일 때 했다. 뒤에 병합 순서에 맞춰 내용은 그대로 두고 `V22`로 이름만 바꿨다(8절). 실제 MySQL 재확인은 하지 않았다.

`FlywayMigrationMySqlTest` 4건 통과(빈 DB에 버전 파일을 모두 적용한 뒤 Hibernate `validate`). `flyway_schema_history`에 1, 2, 3, 4, 5, 8, 9, 10, 11, 15~20, 23이 모두 `success = 1`로 남았다. 그 아래 번호(21, 22)가 없어도 적용과 검증이 된다(8절의 순서 문제는 나중에 낮은 번호가 올 때만 생긴다). `study_participation.ended_on`, `study_participation_history.ended_on`이 `date`, NULL 허용으로 생겼다.

**건수 대조** (`RetentionParticipantEndMySqlTest`, 표 `heart_rate_event`, `:now` = 2026-11-12 03:30, `:keepEndedFrom` = 2025-11-12)

| 자료 | 대상 | 제외 | 기대 |
| --- | --- | --- | --- |
| 인수조건 7, 8번 자료(회원 5명, 행 5개) | 2 | 3 | H2와 같다 |
| 합성 6,000행(아래) | 3,960 | 1,320 | 넣으면서 직접 센 값과 같다 |

합성 자료: 어르신 20명, 심박 6,000행. `created_at`은 PK와 함께 1시간씩 늘려 250일에 걸쳤다(경계 PK 5,286, 기간 지난 행 5,280). 참여 기록: 진행 중, 1년 안 종료, 1년 지난 종료, 1년 지난 종료와 진행 중, 삭제 처리 마침, 1년 지난 종료와 1년 안 종료, 종료일이 기준일 당일, 그 하루 앞의 8명과 기록 없는 12명. 남는 회원은 5명(행의 1/4)이다. `ANALYZE TABLE` 뒤에 쟀다.

`RetentionOutboxExemptMySqlTest`(LLD-0224, 파라미터만 공유 메서드로 바꿈)도 같은 DB에서 다시 통과했다. 건수는 LLD-0224 10.1과 같은 대상 4,056, 제외 348이다. 여기 참여 기록에는 종료일이 없다.

**`EXPLAIN SELECT COUNT(*) FROM heart_rate_event WHERE <targetCondition()>`** (같은 파라미터, 관련 열만)

| id | select_type | table | type | key | rows | filtered | Extra |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | SIMPLE | heart_rate_event | range | PRIMARY | 3039 | 33.33 | Using where |
| 1 | SIMPLE | `<subquery2>` | eq_ref | `<auto_distinct_key>` | 1 | 100.0 | Using where; Not exists |
| 2 | MATERIALIZED | study_participation | ALL | NULL | 10 | 100.0 | Using where |

해석:

- 대상 표는 PK 범위 읽기(`range`, `PRIMARY`)다. `rows` 3039는 옵티마이저 추정치이고 실제 범위는 경계 앞 5,285행이다.
- 참가자 하위 질의는 종료일 조건이 붙어도 한 번 구체화되어(`MATERIALIZED`) 반조인(`Not exists`)으로 붙는다. LLD-0136 10.1의 모양과 같다. `study_participation`은 10행이라 `ALL`이다. 관리자가 등록하는 작은 표라 운영에서도 같을 것으로 본다(추정).
- 시간은 재지 않았다. 합성 자료와 기본 설정이라 절대 시간의 의미가 작다.
