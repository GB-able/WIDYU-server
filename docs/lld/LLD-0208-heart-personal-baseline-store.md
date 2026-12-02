# LLD-0208: 회원별 평소 심박 기준을 서버 DB에 남겨 AI 재시작 뒤에도 같은 기준을 쓴다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1204 |
| 관련 ADR | [ADR-0042](../adr/ADR-0042-heart-activity-state-and-personal-baseline.md)(결정 1, 후속 분할 8-A), ADR-0013 |
| 선행 LLD | [LLD-0019](LLD-0019-heart-rate-personalized-ai-integration.md)(AI 요청·응답 계약), [LLD-0138](LLD-0138-heart-activity-state.md)(활동 상태) |
| 작성자 | Claude |
| 작성일 | 2026-11-30 |

## 1. 목적 / 배경

심박 AI(Python, 이 저장소 밖, 이미지 `ryuchanghoon/widyu-ai-ver7`)는 회원별 평소 심박 기준을 메모리에만 둔다. AI를 재시작하거나 이미지를 바꾸면 기준이 사라지고 처음부터 다시 쌓는다(노션 「심박 판단에 활동 상태와 본인 기준 넣기」 2-1). 지금은 서버가 활동 상태를 늘 `UNKNOWN`으로 보내 AI가 본인 기준 계층을 쓰지 않으므로 판정은 바뀌지 않는다. 활동 상태 전송(LLD-0138 스위치)을 켜는 순간부터 문제가 된다.

이 LLD는 기준을 서버 DB에 두고, 서버가 AI를 부를 때마다 그 회원의 기준을 싣고, AI가 응답으로 돌려준 기준을 저장하는 경로를 만든다. AI는 메모리가 비어 있으면(재시작 직후) 요청에 온 기준으로 복원한다.

같은 노션 과업의 다른 항목은 다음 상태다.

- **1-1 활동 상태 전송**: LLD-0138(#1016)에서 이미 구현했다. 샘플 측정 시각이 속한 5초 구간의 상태를 붙이고, 구간이 없으면 `UNKNOWN`이다. IMU 묶음이 같은 시각 심박 묶음보다 늦게 오면 그 심박에는 `UNKNOWN`이 붙고 나중에 온 IMU로 다시 판정하지 않는다(LLD-0138 5.2절 마지막 문단). AI가 고정 기준을 모든 상태에서 유지하면(3-1) `UNKNOWN`도 고정 기준으로 판정되므로 안전한 쪽으로 빠진다. 전송은 `sensor.heart-ai.activity-context-enabled`(기본 꺼짐)로 막혀 있고 켜는 조건은 ADR-0042 결정 4다. 이 LLD는 이 부분을 바꾸지 않는다.
- **3-1 고정 기준 유지**: AI `update()`의 수정이라 Python 저장소 작업이다. 서버에는 고정 기준(40 이하, 150 이상) 판정 코드가 없다(`heart`, `sensor` 패키지 확인). AI 쪽 요청은 계약 초안과 함께 따로 전달한다.

### ADR-0042 결정 1과 다른 점

ADR-0042 결정 1은 서버가 매일 04:00에 지난 7일 쉬는 중 기록으로 기준을 다시 계산하기로 했다. 그 계산에는 연구팀이 정할 값(평소 값과 변동 폭의 계산식, 낮과 밤 경계, 준비 조건 「3일, 12시간」의 해석, 정확도 `UNKNOWN` 포함 여부)이 필요한데 아직 오지 않았다. 이 LLD는 **저장과 전달**만 서버가 맡고 **계산**은 지금처럼 AI에 둔다. 기준 테이블과 요청에 싣는 방식은 서버 재계산안과 같으므로, 나중에 서버 재계산을 택하면 쓰는 쪽만 바꾼다(9절).

## 2. 범위

### In scope
- 변경 모듈: widyu-domain(엔티티 `HeartBaseline`), widyu-api
- 새 테이블 `heart_baseline`(회원 × 낮·밤 한 행), Flyway `V17__heart_baseline.sql`
- AI `POST /api/hr` 요청에 `baselines`를 싣고 응답의 `baselines`를 저장(`HeartRateAnomalyDetector`, `HeartBaselineService`)
- 스위치 `ai.baseline-sync-enabled`(기본 false)

### Out of scope
- 기준 계산(평소 값, 변동 폭, 준비 조건, 낮·밤 경계). AI가 한다. 서버 재계산은 9절 결정 뒤
- AI 쪽 변경(새 필드 수용, 복원, 3-1, 4-1~4-3). Python 저장소 작업이며 계약 초안은 저장소 밖(`apiDocs/`)으로 전달한다
- 판정 시간 이력(30초 지속, 최근 4분)의 영속화. ADR-0042 결정 2대로 AI 메모리에 둔다
- 기준 이력 테이블. 새 값이 오면 덮어쓴다
- 탈퇴, 보관 기간 정리 대상 편입. 탈퇴 30일 뒤 삭제는 #1232에서 넣었다(LLD-0187 4.1). 보관 기간 정리는 9절
- 활동 상태 전송 스위치 켜기(LLD-0138)

## 3. 인터페이스 / API

외부 API 변경 없음. 바뀌는 것은 서버 → AI 내부 호출 `POST {AI_SERVER_URL}/api/hr`의 본문이다. **스위치가 꺼져 있으면 요청 본문은 LLD-0019 그대로이고 응답의 `baselines`는 저장하지 않는다**(응답 객체를 만들 때 트리로 읽혀도 쓰지 않고 버린다).

요청(스위치 켜짐, 저장된 기준이 있을 때만 `baselines` 키가 있다):

```json
{
  "user_id": "1023",
  "bpm": 70,
  "context": "UNKNOWN",
  "timestamp": 1785034800.0,
  "baselines": {
    "DAY":   { "usual_bpm": 68.5, "spread_bpm": 4.0, "established_on": "2026-11-20" },
    "NIGHT": { "usual_bpm": 58.0, "spread_bpm": 3.5, "established_on": null }
  }
}
```

응답(기존 필드에 더해 AI가 가진 그 회원의 현재 기준. 없으면 키를 빼거나 null):

```json
{
  "alert": false,
  "level": "NORMAL",
  "reason": "normal",
  "sample_count": 30,
  "baselines": {
    "DAY": { "usual_bpm": 69.0, "spread_bpm": 4.2, "established_on": "2026-11-20" }
  }
}
```

| 필드 | 타입 | 뜻 |
| --- | --- | --- |
| `baselines` | 객체, 키 `DAY`/`NIGHT` | 구간별 기준. 일부 구간만 있어도 된다. 낮과 밤의 경계는 AI가 정한다 |
| `usual_bpm` | number | 평소 값(bpm) |
| `spread_bpm` | number | 변동 폭(bpm) |
| `established_on` | `YYYY-MM-DD` 또는 null | 기준이 선 날짜. 서기 전이면 null이고 AI는 고정 기준만 쓴다(노션 4-3) |

응답의 구간 값은 `usual_bpm`, `spread_bpm`이 JSON 숫자이고 `established_on` 키가 있어야(값은 날짜 문자열 또는 null) 받는다. 날짜는 `YYYY-MM-DD` 모양이어야 하고(`+02026-11-20` 같은 확장 연도는 버린다) 실제 날짜여야 한다. 따옴표로 감싼 숫자나 날짜 키가 빠진 구간은 버린다. 키가 빠진 응답이 저장된 날짜를 지우지 않게 하려는 것이다.

**필드 이름과 형식은 서버 제안이며 AI 담당과 합의 전이다(9절).** 바뀌면 `AiHeartBaseline`과 이 절만 고친다.

설정(`application-ai.yml`):

| 키 | 환경변수 | 기본 | 뜻 |
| --- | --- | --- | --- |
| `ai.baseline-sync-enabled` | `AI_BASELINE_SYNC_ENABLED` | false | 기준을 요청에 싣고 응답 기준을 저장할지 |

## 4. 데이터 모델

`heart_baseline`(신규, 엔티티 `com.widyu.heart.HeartBaseline`):

| 컬럼 | 타입 | 설명 |
| --- | --- | --- |
| `heart_baseline_id` | BIGINT PK | |
| `member_id` | BIGINT NOT NULL | 회원 |
| `period` | VARCHAR(8) NOT NULL | `DAY` / `NIGHT` |
| `usual_bpm` | DOUBLE NOT NULL | 평소 값 |
| `spread_bpm` | DOUBLE NOT NULL | 변동 폭 |
| `established_on` | DATE NULL | 기준이 선 날짜. 서기 전 null |
| `created_at`, `updated_at` | DATETIME(6) | `updated_at`이 마지막으로 AI 값을 받은 시각이다 |

- UK `uk_heart_baseline_member_period (member_id, period)`. 회원당 최대 2행이고 요청마다 이 UK로 읽는다.
- `period`는 `@JdbcTypeCode(VARCHAR)`, CHECK 제약 없음(LLD-0155).
- 계산식 버전, 계산에 쓴 기록 일수 같은 열은 두지 않는다. AI가 계산하는 동안 서버가 채울 값이 없다. 서버 재계산을 택하면 그때 더한다.

전송 형식 `com.widyu.heart.dto.request.AiHeartBaseline`(record): `usual_bpm`, `spread_bpm`, `established_on`(문자열). 요청과 응답이 같은 형식을 쓴다.

## 5. 처리 흐름

AI 호출은 배치 경로(`HeartRateBatchService`)와 단건 경로(`HeartRateService`)가 모두 `HeartRateAnomalyDetector.detect`를 거치므로 그 안에서 처리한다. 배치 서비스는 바뀌지 않고, 단건 서비스는 아래 1번의 저하 경로 호출만 바뀐다.

1. 스위치가 꺼져 있으면 지금과 같다. 기준을 읽지 않고, 요청에 `baselines`가 없고, 응답의 `baselines`를 저장하지 않는다.
   단건 경로가 DB 장애로 저하 경로(ADR-0040)에 들어선 뒤 부르는 판정도 스위치와 관계없이 기준을 읽거나 쓰지 않는다(`detect(..., false)`). 이미 실패한 DB를 다시 기다려 Redis 위급 알림이 늦지 않게 한다.
2. 켜져 있으면 `HeartBaselineService.find(memberId)`로 그 회원의 행(최대 2개)을 읽어 `{구간: 값}`으로 만든다. 읽기 실패면 빈 맵(WARN).
3. 맵이 비어 있지 않으면 요청에 `baselines`로 싣는다. 비어 있으면 키를 뺀다.
4. AI 응답을 지금처럼 파싱해 판정한다. `baselines`는 판정 필드와 따로 트리로 받고 구간마다 따로 변환하므로, 형식이 틀려도 판정은 그대로이고 틀린 구간만 버린다.
5. 응답에 `baselines`가 있으면 `HeartBaselineService.save(memberId, 보낸 값, 받은 값)`가 구간마다:
   - 보낸 값과 같으면 쓰지 않는다(평소 요청은 DB 쓰기가 없다).
   - 구간 이름이 `DAY`/`NIGHT`가 아니거나, `usual_bpm`·`spread_bpm`이 없거나, 날짜 형식이 틀리면 그 항목만 버린다(WARN).
   - 요청 때 행이 없었으면(보낸 값 없음) 넣는다.
   - 요청 때 행이 있었으면 **그 행이 지금도 보낸 값 그대로일 때만** 바꾼다(조건부 UPDATE 한 문장, `updateIfUnchanged`). 같은 회원의 두 요청이 겹쳐 먼저 계산된 응답이 늦게 도착해도 이미 저장된 새 기준을 덮지 않는다. 건너뛴 값은 AI 메모리에 남아 있어 다음 응답이 보낸 값과 달라 다시 쓴다.

트랜잭션: 서비스에 `@Transactional`이 없다. 읽기와 쓰기는 리포지토리 호출마다 자기 트랜잭션이고, AI HTTP 호출 동안 트랜잭션이나 커넥션을 쥐지 않는다. 배치 경로의 `storeAndAssess`도 트랜잭션 밖에서 `detect`를 부른다.

비용: 스위치를 켜면 AI 호출마다 UK 조회 1번이 는다(배치 경로는 이미 샘플마다 중복 확인 조회와 저장을 한다). 쓰기는 AI가 값을 바꿀 때만이다. 부담이 되면 배치에서 한 번 읽어 넘긴다(코드의 `ponytail:` 주석).

AI 재시작 시나리오: 재시작 전 응답으로 받은 기준이 DB에 있다 → 재시작 뒤 첫 요청에 그 기준이 실린다 → AI가 메모리에 없는 회원·구간을 요청 값으로 복원한다(AI 쪽 변경) → 그 뒤 응답 값이 같으면 서버는 쓰지 않는다.

## 6. 예외 / 에러 처리

새 ErrorCode 없음. 기준은 판정의 부수 입력이라 실패가 심박 저장과 판정을 막지 않는다.

| 상황 | 결과 |
| --- | --- |
| 기준 읽기 실패(DB 오류) | WARN(`memberId`, 예외 클래스명), 기준 없이 AI 호출 |
| 응답 `baselines` 형식 오류(객체가 아님 등) | WARN, 저장 건너뜀, 판정 결과는 그대로 |
| 항목 하나가 형식 오류 | 그 항목만 버림(WARN), 나머지 저장 |
| 같은 회원·구간 첫 행 동시 저장(WS와 REST 배치 겹침) | 뒤 요청이 UK `uk_heart_baseline_member_period` 충돌, INFO 후 건너뜀. 다음 응답이 값을 맞춘다. 다른 무결성 오류는 WARN |
| 그 사이 다른 요청이 행을 바꿈 | 조건부 UPDATE 0건, INFO 후 건너뜀 |
| 그 밖의 쓰기 실패 | WARN, 다음 응답에서 다시 쓴다 |
| AI 호출 실패 | 지금과 같다(기준 저장 없음) |

로그에는 기준 값(평소 값, 변동 폭, 날짜)을 남기지 않는다. 식별자와 예외 클래스명만 남긴다(#639, 정책 1.6.7). RestTemplate은 DEBUG에서 요청 본문을 `toString()`으로 남기므로 AI 요청 객체의 `toString()`은 회원 ID와 `context`만 담는다(심박 값과 기준 제외).

## 7. 인수조건 (Acceptance Criteria)

- [x] 스위치가 꺼져 있으면 기준을 읽거나 쓰지 않고 AI 요청 본문에 `baselines` 키가 없다.
- [x] 스위치를 켜면 저장된 낮·밤 기준이 `usual_bpm`, `spread_bpm`, `established_on`(서기 전 null)으로 요청에 실리고, 응답의 `baselines`가 저장에 넘어간다.
- [x] 저장된 기준이 없으면 요청에 `baselines` 키가 없다.
- [x] 응답의 `baselines` 형식이 틀려도 판정 결과는 그대로이고 저장하지 않는다. 한 구간만 틀리면 그 구간만 버리고 나머지는 저장한다.
- [x] 따옴표로 감싼 숫자, `established_on` 키가 빠진 구간, 확장 연도 날짜 구간은 버린다.
- [x] DB 장애로 저하 경로에 들어선 단건 판정은 스위치가 켜져 있어도 기준을 읽거나 쓰지 않는다.
- [x] 늦게 도착한 옛 응답은 그 사이 저장된 새 기준을 덮지 않는다. 다만 그 사이 다른 요청들이 같은 행을 A→B→A로 되돌린 경우는 막지 않는다(9절).
- [x] AI 요청의 문자열 표현(RestTemplate DEBUG 로그)에 심박 값과 기준 값이 없다.
- [x] AI가 처음 준 기준을 저장하면 다음 조회가 같은 값을 돌려준다(재시작한 AI가 받을 값).
- [x] 바뀐 기준은 구간마다 한 행을 덮어쓴다.
- [x] 모르는 구간, 값 누락, 날짜 형식 오류 항목은 버리고 나머지는 저장한다.
- [x] 보낸 값과 같은 값이 돌아오면 쓰지 않는다.
- [x] 읽기, 쓰기 중 DB가 실패해도 예외를 던지지 않는다.
- [x] 빈 MySQL에 develop의 버전 파일과 V17을 모두 적용하면 Hibernate validate를 통과한다(`FlywayMigrationMySqlTest`).
- [ ] AI가 `baselines`를 받고 돌려주도록 배포한 뒤 스위치를 켜고, AI 재시작 전후 같은 입력에 같은 판정이 나오는지 확인한다(AI 배포 뒤, 서버 단독 검증 불가).

## 8. 영향 범위 / 마이그레이션

- 새 테이블 `heart_baseline`: `V17__heart_baseline.sql`. dev·prod는 `ddl-auto: validate`라 Flyway가 먼저 만든다.
- `AiProperties`에 `baselineSyncEnabled`가 는다. 생성자를 쓰는 곳은 `HeartRateAnomalyDetectorTest` 하나다.
- `HeartRateAnomalyDetector` 생성자에 `HeartBaselineService`가 는다. `HeartRateBatchService`는 바뀌지 않는다. `HeartRateService`는 DB 장애 저하 경로의 판정 호출 한 곳만 기준을 건너뛰는 호출로 바꾼다.
- 스위치를 켜는 순서: (1) AI가 `baselines` 수용과 응답, 메모리 비었을 때 복원을 배포 (2) `AI_BASELINE_SYNC_ENABLED=true` (3) AI 재시작 전후 판정 비교 기록. 활동 상태 스위치(LLD-0138)보다 먼저 켜도 된다. 지금 AI는 `context=REST`일 때만 본인 기준을 쓰므로 그 전까지는 기준이 쌓이기만 한다.
- 이 기능 전 AI 이미지는 모르는 요청 키를 무시하고 응답에 `baselines`가 없으므로, 스위치를 먼저 켜도 판정은 바뀌지 않는다(확인 필요: AI가 모르는 키를 400으로 거부하지 않는지).

## 9. 미결정 사항 (Open Questions)

- **기준 계산 주체.** 이 LLD는 AI가 계산하고 서버가 저장한다. ADR-0042 결정 1 원안은 서버가 매일 04:00 재계산하는 것이다. 서버 재계산을 택하면 착용 불확실, 정확도 낮은 기록을 서버가 확실히 뺄 수 있지만 연구팀 계산식이 먼저 와야 한다. 택하면 응답 저장을 끄고 서버가 같은 테이블에 쓴다. 사용자 결정 필요.
- **AI 계약.** 필드 이름(`baselines`, `usual_bpm`, `spread_bpm`, `established_on`), 구간 이름(`DAY`/`NIGHT`), 요청 기준을 「메모리가 빌 때만 복원」에 쓸지 「항상 정본」으로 쓸지. AI 담당과 합의 필요.
- **학습 중 상태.** 기준이 서기 전(3일, 12시간 미만) AI가 쌓던 진행 상태도 재시작 때 사라진다. 이 LLD는 서버가 받은 평소 값, 변동 폭만 남긴다. 진행 상태(쌓인 일수, 시간 등)까지 보존해야 하는지는 AI 계산 방식에 달려 AI 담당 확인 필요.
- **AI가 받는 기록의 범위.** AI는 서버가 보내는 심박으로 기준을 학습한다. 착용 게이트(LLD-0126)를 켜면 착용 불확실 배치는 AI에 가지 않지만, 정확도 `LOW` 샘플은 간다. 이를 기준 학습에서 빼야 하는지(ADR-0042 결정 1의 제외 조건)는 연구팀 결정이다.
- **값 비교 갱신의 한계.** 조건부 UPDATE는 요청 때 읽은 값과 지금 값이 같은지로 판단한다. 한 응답이 오가는 사이 다른 요청들이 같은 행을 B로 바꿨다가 정확히 같은 실수 A로 되돌리면 늦게 온 옛 응답도 쓴다. AI 기준이 그 짧은 사이에 정확히 이전 값으로 돌아갈 일은 드물고, 써도 다음 응답이 AI 메모리 값으로 다시 맞춘다(그 사이 AI 재시작이 겹칠 때만 옛 값이 남는다). 실제로 문제가 되면 행에 갱신 버전을 두고 버전으로 비교한다.
- **탈퇴, 보관 기간.** `heart_baseline`은 건강정보다. 탈퇴 30일 뒤 삭제에는 넣었다(#1232, LLD-0187 4.1). 보관 기간 정리(LLD-0136)는 이 표를 다루지 않고, 원본보다 오래 남는 기준의 보관 기간은 LLD-0187 9절 4번에서 사용자가 정한다.

## 10. 참고

- 노션 「심박 판단에 활동 상태와 본인 기준 넣기」 이슈 1, 2, 3
- ADR-0042 결정 1, 2, 4, 후속 분할 8-A
