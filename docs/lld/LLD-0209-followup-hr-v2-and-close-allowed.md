# LLD-0209: 심박 후속 설문 새 판본(HR_V2)과 설문 닫기 허용 설정

> Low-Level Design. 이 문서는 #1206 구현과 PR 본문의 오라클이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1206 |
| 관련 LLD | [LLD-0073](LLD-0073-followup-card-and-answers.md)(카드·원답 계약, 3절 Q3을 심박에서 바꾼다), [LLD-0180](LLD-0180-followup-card-push-and-3h-window.md)(발급 알림·3시간) |
| 관련 ADR | - |
| 작성자 | Claude / feature-1206 |
| 작성일 | 2026-11-30 |

## 1. 목적 / 배경

위급 후속 설문의 심박 문항이 바뀌었다. 3번은 「그때 무엇을 하고 계셨나요?」(하나 고르기)가 되었고, 4번 「기억나는 일이 있나요?」(2개까지)가 새로 생겼다. 서버는 옛 3번(7개 중 최대 2개)만 받고 4번 칸이 없다.

또 실증 기간에는 어르신이 설문을 닫을 수 없어야 하고 정식 배포 때는 닫을 수 있어야 한다. 이 전환은 앱을 다시 배포하지 않고 서버 설정으로 바꿔야 한다.

## 2. 범위

### In scope
- widyu-domain: `FollowupQ3Activity`, `FollowupQ4` enum, `FollowupAnswer`의 `q3_activity`, `q4` 칸
- widyu-api: 심박 카드 발급 판본을 `HR_V2`로 바꾸고 판본별 답 검증, 카드 응답의 새 문구, 선택지, `closeAllowed`, `sensor.followup.close-allowed` 설정, Flyway `V16__followup_answer_hr_v2.sql`, Swagger

### Out of scope
- 낙상 카드(`FALL_V1`). 이번 문항 변경은 심박 설문만이다.
- 이미 발급된 `HR_V1` 카드의 판본 변경. 옛 카드는 옛 문항으로 끝까지 답을 받는다.
- 「기타」 자유 입력. 옛 3번 `OTHER`처럼 값만 받는다(9절).
- 알림 기록 CSV(LLD-0131)와 회차 내보내기에 후속 답 싣기. 지금 두 내보내기 모두 후속 답을 싣지 않는다(9절).
- 닫기를 서버가 막는 일. 닫기는 앱 화면 동작이고 서버에 요청이 오지 않는다. 서버는 값만 내려준다. 「건너뛰기」(decline API)는 그대로 둔다.

## 3. 인터페이스 / API

경로와 응답 코드는 LLD-0073 그대로다.

### GET `/api/v1/followups/current` 카드 필드 변경

| 필드 | 타입 | HR_V2 | HR_V1, FALL_V1 |
| --- | --- | --- | --- |
| `q3Question` | string | 「그때 무엇을 하고 계셨나요?」 | 「기억나는 상황이 있나요?」 |
| `q3Options` | string[] | `RESTING, SLEEPING, WALKING, EXERCISE_OR_HOUSEWORK, IN_VEHICLE, DONT_KNOW` | 옛 Q3 7개 |
| `q4Question` (신규) | string, nullable | 「기억나는 일이 있나요?」 | `null` |
| `q4Options` (신규) | string[] | `DIZZINESS, FELL_AND_ROSE_ALONE, LOOSE_WATCH, POSTURE_CHANGE, NOTHING_SPECIAL, DONT_KNOW, OTHER` | `[]` |
| `closeAllowed` (신규) | boolean | 서버 설정값 | 서버 설정값 |

`q3Options`의 JSON 모양(문자열 배열)은 그대로이고 Java 타입만 `List<String>`으로 바꿨다.

| 값 | 3번 문구 | 값 | 4번 문구 |
| --- | --- | --- | --- |
| `RESTING` | 가만히 쉬고 있었어요 | `DIZZINESS` | 어지러웠어요 |
| `SLEEPING` | 자고 있었어요 | `FELL_AND_ROSE_ALONE` | 넘어졌지만 혼자 일어났어요 |
| `WALKING` | 걷고 있었어요 | `LOOSE_WATCH` | 시계가 헐거웠어요 |
| `EXERCISE_OR_HOUSEWORK` | 운동이나 집안일을 하고 있었어요 | `POSTURE_CHANGE` | 앉거나 일어났어요 |
| `IN_VEHICLE` | 차나 버스를 타고 있었어요 | `NOTHING_SPECIAL` | 특별한 일은 없었어요 |
| `DONT_KNOW` | 기억나지 않아요 | `DONT_KNOW` | 기억나지 않아요 |
| | | `OTHER` | 기타 |

### POST `/api/v1/followups/{id}/answers` 요청 변경

```json
{"questionSetVersion":"HR_V2","q1":"NO","q2":"NOT_NEEDED","q3Activity":"WALKING","q4":["DIZZINESS","OTHER"],"deviceSubmittedAtMs":1790900000000}
```

| 필드 | HR_V2 | HR_V1, FALL_V1 |
| --- | --- | --- |
| `q3` | 비움(`null` 또는 `[]`) | 옛 Q3, 2개까지(변경 없음) |
| `q3Activity` (신규) | 하나, 선택 | 비움 |
| `q4` (신규) | 2개까지, 선택. `NOTHING_SPECIAL`, `DONT_KNOW`는 혼자만 | 비움 |

성공 응답(`FollowupSubmissionResponse`)에 `q3Activity`(enum 또는 null), `q4`(쉼표로 이은 문자열 또는 null)가 더해진다.

### 설정

| 키 | 환경변수 | 기본값 | 뜻 |
| --- | --- | --- | --- |
| `sensor.followup.close-allowed` | `SENSOR_FOLLOWUP_CLOSE_ALLOWED` | `false` | 어르신이 설문을 닫을 수 있는지. 실증 false, 정식 배포 true |

`docker-compose.yml`이 API 컨테이너에 이 값을 넘긴다(#1176과 같은 이유).

## 4. 데이터 모델

`followup_answer`에 칸 두 개를 더한다(`V16__followup_answer_hr_v2.sql`). 기존 행은 NULL이다.

| 칸 | 타입 | 뜻 |
| --- | --- | --- |
| `q3_activity` | `VARCHAR(32) NULL` | HR_V2 3번. `@Enumerated(STRING)` + `@JdbcTypeCode(VARCHAR)`, CHECK 없음(LLD-0155) |
| `q4` | `VARCHAR(128) NULL` | HR_V2 4번. 고른 순서대로 쉼표로 잇는다(옛 `q3`와 같은 표현) |

옛 답은 `q3`에만, 새 답은 `q3_activity`, `q4`에만 둔다. 같은 칸에 판본마다 다른 값 집합이 섞이지 않는다. 판본은 지금처럼 행의 `question_set_version`에 남는다.

## 5. 처리 흐름

1. `FollowupCardService.issueIfEnabled`는 심박 사건에 `HR_V2`, 낙상 사건에 `FALL_V1` 카드를 만든다.
2. GET은 카드 판본에 맞는 문구와 선택지를 싣고, `closeAllowed`에 `sensor.followup.close-allowed`를 싣는다.
3. 답 제출은 카드 판본을 기준으로 검증한다. `HR_V2`이면 `q3`가 비어야 하고 `q4`를 2개 규칙으로 검사한다. 옛 판본이면 `q3Activity`, `q4`가 비어야 하고 `q3`를 지금처럼 검사한다. 검증은 상태 전이 전에 끝나므로 실패하면 저장도 보상도 없다.
4. 2개까지 고르는 검사는 한 함수(`choices`)가 맡는다. 3개 이상, 같은 값 반복, null, 「혼자만」 값을 다른 값과 함께 고른 경우를 거절한다. 옛 Q3의 혼자만 값은 `DONT_KNOW`, 새 Q4는 `NOTHING_SPECIAL`, `DONT_KNOW`다.

## 6. 예외 / 에러 처리

| 조건 | HTTP·코드 |
| --- | --- |
| HR_V2 카드에 `q3`를 보냄, 옛 카드에 `q3Activity`나 `q4`를 보냄 | 400 `FOLLOWUP_4000` |
| `q4` 3개 이상, 같은 값 반복, null 포함, `NOTHING_SPECIAL`이나 `DONT_KNOW`를 다른 값과 함께 | 400 `FOLLOWUP_4000` |
| `q3Activity`, `q4`에 없는 이름, 숫자, `"0"` 같은 순서 번호 문자열 | 역직렬화 오류 400 `REQ_4002`. 두 enum은 `@JsonCreator from(String)`으로 이름만 받는다. Jackson 기본 동작은 순서 번호를 받아 다른 답으로 저장한다(Codex 검수 지적) |

## 7. 인수조건 (Acceptance Criteria)

- [x] AC1. 심박 사건 카드는 `HR_V2`, 낙상 사건 카드는 `FALL_V1`로 발급된다.
- [x] AC2. HR_V2 카드에 3번 하나와 4번 2개를 답하면 `q3_activity`, `q4`에 저장되고 `q3`는 비어 있다.
- [x] AC3. 옛 판본 카드에 옛 3번을 답하면 `q3`에 저장되고 `q3_activity`, `q4`는 비어 있다.
- [x] AC4. 새 3번, 4번에 숫자나 순서 번호를 보내면 읽기 오류다. 4번에서 「특별한 일은 없었어요」를 다른 답과 고르거나 3개를 고르면 400이고 답, 보상이 없다. 판본에 없는 문항을 보내도 같다.
- [x] AC5. HR_V2 카드 응답은 새 3번, 4번 문구와 선택지를, 옛 카드는 옛 3번과 `q4Question=null`, `q4Options=[]`를 싣는다.
- [x] AC6. `closeAllowed`는 설정이 없으면 false이고 `SENSOR_FOLLOWUP_CLOSE_ALLOWED=true`면 true다.
- [x] AC7. 빈 MySQL에 버전 파일을 모두 적용하면 엔티티 스키마 검증을 통과한다(`FlywayMigrationMySqlTest`).
- [x] AC8. Swagger에 판본별 요청, 응답 필드를 반영하고 `bash scripts/harness/verify.sh`가 통과한다.

## 8. 영향 범위 / 마이그레이션

- 스키마: `V16__followup_answer_hr_v2.sql`이 nullable 칸 두 개를 더한다. 기존 행과 옛 버전 서버의 INSERT에 영향이 없다.
- 배포 순서: 앱이 HR_V2를 그리기 전에 서버를 먼저 배포해도 된다. 기능이 꺼져 있으면(`SENSOR_FOLLOWUP_ENABLED=false`) 카드가 생기지 않는다. 켜진 환경에서는 배포 뒤 새 심박 카드가 HR_V2이므로 앱이 HR_V2를 그릴 수 있을 때 함께 켠다.
- 앱 계약: 요청 `q3Activity`, `q4`와 응답 `q4Question`, `q4Options`, `closeAllowed`가 새로 생긴다. 옛 필드 뜻은 그대로다.
- Flyway 버전: 처음에는 V13이었으나, V15(#1209)가 먼저 머지되어 V16으로 올렸다(`out-of-order`를 켜지 않았으므로 적용된 번호보다 낮은 파일은 기동 때 거부된다). 머지 순서에 따라 번호를 다시 확인한다.

## 9. 미결정 사항 (Open Questions)

1. 「기타」에 자유 입력이 있는지. 노션 「위급 후속 설문 디스크립션 완성하기」를 확인하지 못해 옛 3번 `OTHER`처럼 값만 받는다. 자유 입력이 있으면 글 칸과 길이 제한을 더한다.
2. 새 3번, 4번이 필수인지. 옛 3번이 선택이었으므로 둘 다 선택(비워도 됨)으로 두었다.
3. 판정 기록 내보내기(알림 기록 CSV, 회차 `diagnostics/alert_records.csv`)에 후속 답을 실을지. 지금은 옛 답도 싣지 않는다. LLD-0073, LLD-0074가 연구 내보내기를 범위 밖으로 둔 결정이라 이 LLD에서 정하지 않는다.
4. `closeAllowed=false`일 때 「건너뛰기」도 숨길지. 이 LLD는 닫기만 다룬다.
