# LLD-0225: 탈퇴 30일 삭제 때 판정 서버(ver3, ver2)의 회원 자료를 먼저 지운다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1275 |
| 관련 ADR | ADR-0043 결정 7(탈퇴 30일 뒤 삭제) |
| 선행 LLD | [LLD-0187](LLD-0187-withdrawn-member-purge.md)(탈퇴 30일 삭제), [LLD-0220](LLD-0220-heart-stage0-raw-forwarding.md)(ver3 원값 전송, `stage0RestTemplate`), [LLD-0052](LLD-0052-study-participation-record.md)(실증 참여 기록과 선택 동의) |
| 작성자 | Claude |
| 작성일 | 2026-12-13 |

## 1. 목적 / 배경

서버의 탈퇴 30일 삭제(LLD-0187)는 서버 DB와 S3만 지운다. 판정 서버에도 회원 번호가 붙은 자료가 남는다. ver3는 회원별 판정 상태(평소 심박 기준 7일 치)를 메모리와 상태 파일에, 판정 기록 줄을 CSV에 둔다. ver2는 메모리의 사용자 모델과 넘어짐 판정 기록(`fall_decisions*.csv`)을 둔다.

AI 쪽이 회원 삭제 입구를 만들었다(GB-able/WIDYU-ai PR #11, main `6ba1abc`). 서버는 탈퇴 30일 삭제 때 이 입구를 회원마다 부른다. AI 쪽에 약속한 동작은 「판정 서버를 먼저 부르고, 200을 받은 회원만 서버 DB를 지운다. 실패하면 그 회원은 다음 날 다시 부른다」이다. 순서를 거꾸로 하면 DB를 지운 뒤 호출이 실패했을 때 다시 부를 근거(탈퇴 시각이 있고 삭제 시각이 빈 회원 행)가 사라진다.

LLD-0187을 고치지 않고 새 문서로 둔다. LLD-0187은 DB 안의 삭제 순서와 남기는 기록을 다루고, 이 문서는 외부 호출, 실패 처리, 선택 동의 판정을 다룬다.

## 2. 범위

### In scope
- 변경 모듈: widyu-api(`AiMemberForgetClient` 신규, `Stage0Sender.whileSendingPaused`, `Stage0SampleBuffer.remove`, `WithdrawnMemberPurgeService`, `WithdrawnMemberPurgeRepository.keepsPseudonymized`, `isDue`)
- 탈퇴 30일 삭제가 회원마다 ver3(주소가 있을 때), ver2 삭제 입구를 차례로 부른다.
- `keep_pseudonymized`를 그 회원의 실증 참여 기록으로 정한다(4.1).
- 판정 서버가 지웠다고 확인되지 않은 회원은 DB를 지우지 않고 다음 날로 미룬다. 미룬 회원 수를 `data_purge_log`와 로그에 남긴다.

### Out of scope
- 새 켜고 끄는 스위치. 8.2절에서 이유를 적는다.
- 가명 사본(`pseudonymized/`)의 보관 기간과 파기. 판정 서버 쪽 일이다(AI README: 동의서 10년, 변호사 확인 전).
- ver2, ver3 새 이미지 배포(ver3 컨테이너는 #1265).
- 운영 서버에서 ver3 전송 대상을 실증 참가자로 한정하는 일(LLD-0220 9절 4번, 별도 후속).
- 지표(Micrometer) 추가. 하루 한 번 도는 작업이라 `data_purge_log`와 WARN으로 본다.

## 3. 인터페이스 / API

서버 API는 바뀌지 않는다. 서버가 부르는 판정 서버 입구는 아래 둘이다(AI 저장소 main `6ba1abc`의 `HearRate_ver3/app.py`, `HearRate_ver2/app.py`에서 확인).

| 서버 | 요청 | 주소 설정 |
| --- | --- | --- |
| ver3 | `POST {ai.stage0.url}/api/stage0/forget` `{"member_id": "<회원 ID 문자열>", "keep_pseudonymized": <불리언>}` | `ai.stage0.url`(`AI_STAGE0_URL`). 비어 있으면 부르지 않는다 |
| ver2 | `POST {ai.server.url}/api/forget` `{"user_id": "<회원 ID 문자열>", "keep_pseudonymized": <불리언>}` | `ai.server.url`(`AI_SERVER_URL`). 늘 있다 |

회원 ID는 문자열로 보낸다. ver3 수집(`/api/stage0/ingest`)의 `member_id`, ver2 `/api/hr`과 `/api/fall`의 `user_id`가 모두 `memberId.toString()`이라 같은 열쇠다.

판정 서버의 응답(코드로 확인한 사실):

- 성공: 200, `{"ok": true, ...}`. ver3는 `state_in_memory`, `state_files`, `deleted_rows`(파일 이름별 줄 수), `pseudonymized_rows`, ver2는 `model_in_memory`, `deleted_rows`, `pseudonymized_rows`를 함께 준다. 모르는 회원이어도 200이다.
- `keep_pseudonymized`가 불리언이 아니거나 회원 번호가 없으면 400.
- 안쪽 오류는 500이고 본문에는 예외 종류 이름만 있다(`internal error: <예외 이름>`, 12-13 서버 요청으로 고침).
- 입구가 없는 옛 이미지(개발 서버의 지금 ver2 이미지, 07-25 빌드)는 404다.

**서버가 「지웠다」로 보는 조건**: HTTP 200이고 본문이 `ok` 값이 JSON `true`인 JSON 객체일 때만이다. 그 밖(404, 400, 5xx, 3xx, 연결 실패, 시간 초과, 본문 없음, JSON 아님, `ok`가 문자열 `"true"`, JSON 뒤에 내용이 더 붙은 본문)은 모두 지우지 못한 것으로 본다.

두 호출 모두 `stage0RestTemplate`(LLD-0220 5.4)을 쓴다. 기본 AI 클라이언트(`aiRestTemplate`, OkHttp)는 리다이렉트를 따라가서, 주소를 잘못 주었을 때 옮겨 간 곳의 200을 삭제로 읽고 판정 서버에 자료가 남은 채 DB만 지울 수 있다. `stage0RestTemplate`은 리다이렉트를 따라가지 않고(3xx가 상태 코드로 온다) 읽기 시간 제한이 본문을 읽는 동안에도 걸린다. 시간 제한은 ver2와 같은 `ai.server.connect-timeout`(5초), `ai.server.read-timeout`(10초)이다.

## 4. 데이터 모델

스키마 변경은 없다(Flyway 버전 파일 없음). 읽는 표는 이미 있는 `study_participation`, `study_participation_consent`, `study_participation_withdrawal_item`이다.

### 4.1 `keep_pseudonymized` 정하기 (`WithdrawnMemberPurgeRepository.keepsPseudonymized`)

가명 사본을 남기는 근거는 12주 실증 서면 동의서(붙임1)의 선택 동의 5번 「성함을 뗀 심박, 움직임 기록을 다른 연구기관에 드리는 데 동의」다. 앱에서 받는 동의는 없다. 관리자가 참여 등록 때 선택 동의 키 `pseudonymized_research_use`로 넣는다(2026-12-13 PM 답).

서버의 실제 상태 모델(코드로 확인):

- 한 회원에게 참여 기록이 여럿일 수 있다. 같은 연구의 `ACTIVE`는 하나뿐이고 철회한 기록은 쌓인다(`active_key` UK).
- 선택 동의(`consents`)는 등록 때만 정해지고 바꾸는 API가 없다.
- 철회는 `ACTIVE` → `WITHDRAWN`으로 바꾸고 범위(`ALL` 또는 `SELECTED_CONSENTS`)와 일부 철회 항목을 남긴다. 일부 철회여도 상태는 `WITHDRAWN`이다.
- `ENDED`는 enum과 CHECK에만 있고 이 상태로 바꾸는 코드가 없다.
- 선택 동의 키는 자유 문자열이다. 철자가 다르면 다른 키라 동의하지 않은 것으로 본다(false). 동의 쪽은 키를 SQL이 아니라 자바에서 글자 그대로 견준다. MySQL 정렬 규칙(`utf8mb4_unicode_ci`)은 대소문자와 악센트를 구분하지 않아 `PSEUDONYMIZED_RESEARCH_USE`나 `pseudonymizéd_research_use`를 같은 키로 읽기 때문이다. 철회 쪽은 SQL 비교를 그대로 둔다. 비슷한 키의 철회를 5번 철회로 읽으면 「남기지 않음」이 되어 안전한 쪽이다.

규칙: **선택 동의 `pseudonymized_research_use`의 값이 `true`인 참여 기록이 하나라도 있고, 그 회원의 어떤 참여 기록도 이 항목을 철회하지 않았을 때만 `true`다.** 철회로 보는 것은 `status = WITHDRAWN`이면서 범위가 `ALL`이거나, `SELECTED_CONSENTS`의 항목에 이 키가 있거나, 범위가 비어 있는 경우다.

| 회원 상태 | 값 | 근거 |
| --- | --- | --- |
| 실증 참여 기록 없음(일반 회원) | false | PM 답 |
| 5번 동의 `true`, 철회 없음 | true | |
| 5번 동의 `true`, 다른 항목만 일부 철회 | true | 5번은 철회하지 않았다 |
| 5번 동의 `true`, 전체 철회 | false | PM 답 |
| 5번 동의 `true`, 5번을 담은 일부 철회 | false | PM 답 |
| 5번 동의 `false` 또는 키 없음 | false | 동의하지 않았다 |
| 전체 철회한 옛 참여 + 5번에 동의한 새 참여 | false | 9절 2번. 한 번이라도 철회했으면 남기지 않는다 |
| `ENDED`(지금 만들어지지 않음)에 5번 `true` | true | 철회가 아니다 |

참여 기록은 이 작업이 같은 회원 처리에서 지우므로 판정 서버를 부르기 전에 읽는다.

### 4.2 `data_purge_log`

미룬 회원이 있으면 실행마다 한 행을 남긴다: `target = withdrawn.ai_forget`, `error_type = DEFERRED_MEMBERS=<수>`, `dry_run = false`. 실패 회원 행(`withdrawn.member`, `FAILED_MEMBERS=<수>`, LLD-0187 4.4)과 같은 꼴이다. 회원 ID는 남기지 않는다.

## 5. 처리 흐름

### 5.1 회원 한 명 (`WithdrawnMemberPurgeService.purge`의 반복)

LLD-0187 5.1의 회원 고르기는 그대로다. 고른 회원마다:

1. `AiMemberForgetClient.forget(memberId, keepIfDue)`를 부른다. 트랜잭션 밖이다. `keepIfDue`는 「아직 정리 대상이면 4.1 값, 대상이 아니면 빈 값」을 돌려주는 읽기이고(서비스의 `keepIfDue`, 저장소의 `isDue`와 `keepsPseudonymized`), 클라이언트가 정한 시점에 한 번만 읽는다(5.2). 대상 조건은 회원 고르기(`findDueMemberIds`)와 같은 문장(`DUE_MEMBER`)이다: 탈퇴 30일 지남, 정리 전, 회차 내보내기 대기나 만드는 중이 아님, 소셜 연동 해제 대기가 아님. 잠그지 않는다.
2. 결과가 `SKIPPED`(읽어 보니 대상이 아님)면 다음 회원으로 간다. 미룬 수로도 실패 수로도 세지 않는다(LLD-0187 5.2 0번이 false를 돌려주는 경우와 같은 취급). 한 묶음 100명을 고른 뒤 회원마다 판정 서버 호출이 걸려 뒤 순번 회원은 고른 지 몇 분 뒤에 차례가 온다. 그 사이 되살아났거나 내보내기가 시작된 회원의 판정 서버 자료를 지우지 않기 위해서다(2026-12-13 Codex 사전 점검, 2026-12-14 Codex 검수).
3. `DEFERRED`면 그 회원은 DB를 지우지 않는다. 미룬 수를 하나 늘리고 다음 회원으로 간다. 삭제 시각(`personal_data_purged_at`)이 비어 있어 다음 날 다시 고른다.
4. `DELETED`면 LLD-0187 5.2(회원 트랜잭션 하나로 잠금, 재확인, 삭제)를 그대로 한다.
5. `keepIfDue`에서 예외가 나면(DB 조회 실패 등) 클라이언트가 삼키지 않고 올려 기존 실패 처리와 같게 실패 수로 센다. 판정 서버 호출 오류는 예외가 아니라 `DEFERRED`로 온다.
6. 끝나면 미룬 수가 있을 때 4.2 행을 남기고, INFO 요약에 `aiForgetDeferred=<수>`를 더한다.

### 5.2 판정 서버 호출 (`AiMemberForgetClient.forget`)

1. ver3 주소가 있으면 송신 잠금(`Stage0Sender.whileSendingPaused`, 5.4)을 얻은 뒤 그 안에서 `keepIfDue`를 읽는다. 비어 있으면 버퍼를 건드리지 않고 아무 서버도 부르지 않고 `SKIPPED`다. 값이 있으면 그 회원의 버퍼 항목을 지우고 ver3를 부른다. 지웠다고 확인되지 않으면 ver2를 부르지 않고 `DEFERRED`다. 잠금은 여기서 놓는다.
2. ver3 주소가 없으면 ver2를 부르기 직전에 `keepIfDue`를 읽는다. 비어 있으면 `SKIPPED`다.
3. ver2를 부른다. 1번에서 읽은 값을 그대로 쓰고 다시 읽지 않는다. 지웠다고 확인되면 `DELETED`, 아니면 `DEFERRED`다.

한 서버만 지워진 채 `DEFERRED`가 되면 다음 날 두 서버를 다시 부른다. 두 입구 모두 같은 회원을 다시 불러도 200이고 지울 것이 없으면 0건이라 다시 불러도 해가 없다. `keep_pseudonymized = true`로 두 번 불러도 두 번째는 옮길 줄이 없다.

### 5.3 왜 트랜잭션 밖인가

회원 트랜잭션은 회원 행과 회차 행을 쓰기 잠금한다(LLD-0187 5.2 0번). 그 안에서 HTTP를 부르면 판정 서버 응답 시간(최대 15초)만큼 관리자 상태 변경과 내보내기 요청이 기다린다. LLD-0187 5.5절이 S3 목록 조회를 트랜잭션 밖에 둔 것과 같은 이유다.

4.1 조회는 `NamedParameterJdbcTemplate`이 트랜잭션 없이 커넥션을 받아 쓰고 바로 돌려준다. 이 작업은 스케줄러 스레드라 스레드에 묶인 `EntityManager`가 없다. `backend/CLAUDE.md`의 「위치 처리 메서드 안에서 트랜잭션 없는 조회를 하지 않는다」(LLD-0139, LLD-0140)는 요청 스레드에 묶인 `EntityManager`가 커넥션을 쥐는 문제라 여기에 해당하지 않는다.

트랜잭션 밖이라 생기는 경우와 처리:

- **고른 뒤 호출 전에 관리자가 회원을 되살렸거나 내보내기, 연동 해제가 대기에 들어간 경우.** 대상 여부를 송신 잠금을 얻은 뒤(ver3 주소가 없으면 ver2 직전에) 읽으므로 건너뛴다. 판정 서버 자료와 ver3 버퍼는 그대로다. 송신 잠금을 기다리는 시간(아래 5.4, ver3가 느리면 몇 분)은 이 틈에 들어가지 않는다.
- **고른 뒤 호출 전에 관리자가 5번을 철회한 경우.** 같은 시점에 동의를 읽으므로 바뀐 값으로 부른다.

### 5.3.1 알고 받아들인 한계

대상 여부와 동의는 잠그지 않고 읽으므로 읽은 시점과 삭제 트랜잭션 사이의 틈은 남는다. 틈은 ver3 호출 시간과 ver2 호출 시간의 합이다(각각 연결 5초와 읽기 10초, 최대 30초). 송신 잠금을 기다리는 시간은 읽기 전이라 들어가지 않는다. 회원 행 잠금을 쥔 채 HTTP를 부르지 않는 설계(위)는 유지한다.

- **읽은 뒤 트랜잭션 전에 관리자가 회원을 되살린 경우.** LLD-0187 5.2 0번의 재확인(`lockIfDue`)이 false라 DB는 그대로다. 판정 서버의 그 회원 상태와 ver3 버퍼는 이미 지워져 ver3는 평소 심박 기준을 처음부터 다시 쌓는다. `keep = true`였다면 되살린 회원의 판정 기록이 가명 사본으로 남는다. 30일 지난 탈퇴 회원을 되살리는 일이 드물고, 남는 틈이 호출 시간뿐이며, 자료가 늘어나지 않는 방향이라 감수한다.
- **읽은 뒤 트랜잭션 전에 회차 내보내기가 시작된 경우.** LLD-0187 5.2 0번이 미룬다. 판정 서버 자료는 이미 지워졌고 서버 DB는 다음 날까지 남는다. 다음 날 다시 불러도 200이고, `keep = true`면 둘째 호출에는 옮길 줄이 없어 결과가 같다.
- **읽은 뒤 ver2 호출 전에 관리자가 5번을 철회한 경우.** ver2는 ver3 때 읽은 값을 그대로 쓴다(ver3 호출 시간만큼의 틈). 철회 뒤 가명 사본을 지우는 일은 판정 서버 쪽 절차다.

### 5.4 ver3 버퍼와 송신 스레드 (`Stage0Sender.whileSendingPaused`)

ver3 README는 「부르기 전에 그 회원의 ingest를 멈춘다(뒤에 오면 새로 시작한다)」고 한다. 삭제 뒤 ver3에 그 회원 자료가 다시 생길 길을 코드로 확인했다.

- **새 묶음.** 탈퇴 회원은 REST가 `JwtAuthenticationFilter`의 활성 회원 확인(`ActiveMemberValidator`)에서, WebSocket 연결은 핸드셰이크(`JwtHandshakeInterceptor`)에서 막힌다. 탈퇴 때 열려 있던 연결은 `MemberWebSocketSessions`가 탈퇴 커밋 직후 닫는다(LLD-0186). 30일 뒤에는 새 묶음이 버퍼에 들어오지 않는다.
- **버퍼에 남은 표본.** `Stage0SampleBuffer`는 표본이 남아 있는 회원 항목을 지우지 않는다(`evictIfIdle`은 빈 항목만 지운다). ver3가 그 회원의 수집 요청에 400이 아닌 실패(5xx, 시간 초과)를 계속 주면 표본이 상한(스트림당 9,000)까지 남아 주기마다 다시 간다. 삭제 뒤 이 요청이 200이 되면 ver3가 그 회원 상태를 새로 만든다. 재시작하면 버퍼는 비어 이 길도 없어진다.
- **보내는 중인 요청.** 송신 스레드가 그 회원 요청을 보내는 중에 삭제를 부르면 수집 요청이 삭제 뒤에 처리될 수 있다.

그래서 ver3 삭제는 송신 주기(`sendCycle`)와 같은 객체 잠금(`synchronized`) 안에서 한다(`Stage0Sender.whileSendingPaused`). 잠금 안에서 대상 여부와 동의를 읽고(5.2 1번), 대상이면 그 회원의 버퍼 항목을 표본째 지우고(`Stage0SampleBuffer.remove`) ver3 삭제를 부른다. 대상이 아니면 버퍼를 건드리지 않는다. 잠금을 잡는 동안 다른 회원의 수집 요청도 나가지 않는다. 최대 시간은 대상 읽기와 ver3 삭제 요청의 시간 제한(15초)이다. ver2 호출은 잠금을 놓은 뒤에 한다. ver2가 응답하지 않을 때 ver3 송신까지 멈추지 않게 하기 위해서다. 반대로 탈퇴 삭제는 진행 중인 송신 주기가 끝날 때까지 기다린다. ver3가 응답하지 않으면 한 주기가 회원 수 × 10초까지 걸리고(LLD-0220 8.5), 그때는 삭제 호출도 실패해 미룬다. 기다리는 동안 대상 여부와 동의가 바뀌어도 잠금을 얻은 뒤 읽으므로 바뀐 값을 쓴다.

삭제 호출이 실패해도 지운 버퍼 표본은 되살리지 않는다. 지울 회원의 표본이다.

### 5.5 시간 초과

ver3 삭제는 전역 잠금을 잡고 판정 기록 CSV를 통째로 다시 쓴다. 기록이 크면 10초를 넘길 수 있다. 서버가 시간 초과로 끊어도 판정 서버(Flask)는 처리를 끝까지 한다. 서버는 그 회원을 미루고, 다음 날 다시 부르면 지울 줄이 없어 바로 200이 와서 DB를 지운다. `keep = true`면 첫 호출에서 이미 가명 사본으로 옮겼고 두 번째 호출은 옮길 줄이 없다. 두 번째 호출은 지울 줄이 없어 파일을 읽기만 하고 다시 쓰지 않으므로 첫 호출보다 빠르다(`_drop_member_rows`). 읽기만으로도 10초를 넘을 만큼 기록이 커지면 그 회원은 매일 미뤄지고 WARN에 `exception=ResourceAccessException`이 남는다. 그때 삭제 호출의 읽기 시간 제한을 따로 늘린다.

## 6. 예외 / 에러 처리

- 판정 서버 호출의 모든 실패는 `AiMemberForgetClient`가 잡아 `DEFERRED`로 바꾼다. 예외를 서비스로 내지 않는다. HTTP 오류와 연결 실패(`RestClientException`) 말고, 요청을 만들지 못하는 두 경우도 잡는다: 주소가 상대 경로처럼 잘못된 꼴이면 `IllegalArgumentException`, `file:`처럼 HTTP가 아니면 `IllegalStateException`(`SimpleClientHttpRequestFactory`의 `HttpURLConnection required`)이다. 올라가면 그 회원이 미룸(`withdrawn.ai_forget`)이 아니라 실패(`withdrawn.member`)로 세어진다(2026-12-13 Codex 사전 점검, 2026-12-14 Codex 검수). 예외 메시지에 주소가 들어 있어 클래스 이름만 남긴다. 잡는 범위는 HTTP 요청을 만들고 보내는 부분뿐이다. `keepIfDue` 읽기는 그 밖에서 해 DB 예외를 삼키지 않는다(5.1 5번).
- WARN 로그는 서버 이름(`ver3`, `ver2`), 회원 ID, 상태 코드 또는 예외 클래스 이름만 남긴다. 응답 본문(지운 파일 이름과 줄 수)과 요청 본문은 남기지 않는다(#639). 요청 본문은 두 서버가 같이 쓰는 `ForgetRequest` 객체다(ver3는 `member_id`, ver2는 `user_id`, 쓰지 않는 칸은 싣지 않는다). RestTemplate이 DEBUG에서 요청 본문을 `toString()`으로 남기므로 `toString()`은 회원 번호와 `keep_pseudonymized`(회원별 연구 동의 여부)를 빼고 「값 생략」만 돌려준다. ver3 수집 요청(LLD-0220 5.5)과 `HeartRateAnomalyDetector` 요청이 같은 방식이다. 404면 `status=404`로 남아 삭제 입구가 없는 이미지임을 알 수 있다.
- 새 에러 코드는 없다.

## 7. 인수조건 (Acceptance Criteria)

- [x] 판정 서버 삭제를 DB 삭제보다 먼저 부르고, 지웠다고 확인된 회원만 DB를 지운다. 호출 시점에 그 회원의 앨범이 아직 있다(`WithdrawnMemberPurgeServiceTest.판정_서버_삭제를_DB_삭제_전에_부른다`).
- [x] 판정 서버가 지웠다고 답하지 않은 회원은 앨범, 심박 기준이 남고 삭제 시각이 비어 다음 실행에서 다시 고른다. 뒤 회원은 지워지고 `withdrawn.ai_forget`에 `DEFERRED_MEMBERS=1`이 남는다(`판정_서버가_지우지_못한_회원은_미룬다`).
- [x] 고른 뒤 관리자가 되살린 회원과 고른 뒤 회차 내보내기가 시작된 회원은 「대상이면 동의 값」이 빈 값으로 읽혀 건너뛰고 미룬 수로 세지 않는다. 읽은 뒤 트랜잭션 전에 내보내기가 시작되면 기존 회차 잠금 재확인이 미룬다(`WithdrawnMemberPurgeServiceTest.고른_뒤_되살린_회원은_지우지_않는다`, `고른_뒤_내보내기가_시작된_회원은_미룬다`, `대상_재확인_뒤_내보내기가_시작된_회원은_회차_잠금_뒤_미룬다`).
- [x] 송신 잠금을 기다리는 동안 대상에서 빠진 회원은 두 서버를 부르지 않고 버퍼가 그대로이며 `SKIPPED`다. 기다리는 동안 동의가 철회되면 두 서버 모두 바뀐 값(`false`)으로 부른다(`AiMemberForgetClientHttpTest.송신_잠금을_기다리는_동안_대상에서_빠지면_부르지_않고_버퍼를_남긴다`, `송신_잠금을_기다리는_동안_동의가_바뀌면_바뀐_값으로_부른다`).
- [x] 4.1 표의 일곱 경우(동의 유지, 다른 항목만 철회, 전체 철회, 5번 철회, 동의 거절, 일반 회원, 전체 철회 뒤 재등록)가 표대로 나온다. 5번에 동의한 참가자는 `keep_pseudonymized = true`로 불린다(`선택_동의_5번을_유지한_참가자만_가명_사본을_남긴다`, `판정_서버_삭제를_DB_삭제_전에_부른다`).
- [x] ver3, ver2 순서로 부르고 본문은 `{"member_id": "7", "keep_pseudonymized": true}`, `{"user_id": "7", "keep_pseudonymized": true}`다. ver3 삭제 뒤 그 회원의 버퍼 항목이 없다(`AiMemberForgetClientHttpTest.두_판정_서버가_지우면_지웠다고_답하고_ver3_버퍼를_지운다`).
- [x] ver2 삭제 입구가 없어 404면 미룬다(`ver2가_404면_미룬다`).
- [x] ver3 삭제 경로가 302면 옮겨 간 곳을 부르지 않고 미루며 ver2를 부르지 않는다(`ver3가_리다이렉트면_따라가지_않고_ver2를_부르지_않는다`).
- [x] 200이어도 본문이 삭제 응답이 아니면(`ok` false, 문자열 `"true"`, `ok` 없음, 배열, 뒤에 내용이 붙은 JSON, HTML, 빈 본문) 미룬다(`본문이_삭제_응답이_아니면_미룬다`).
- [x] ver3 주소가 비어 있으면 ver3를 부르지 않고 ver2 결과만 본다(`ver3_주소가_없으면_ver2만_부른다`).
- [x] ver3가 오류(500)면 미루고 ver2를 부르지 않는다. 연결할 수 없으면 미룬다(`ver3가_오류면_ver2를_부르지_않는다`, `연결할_수_없으면_미룬다`).
- [x] 주소가 상대 경로처럼 잘못된 꼴이거나 `file:`처럼 HTTP가 아니면 예외를 내지 않고 미룬다(`주소가_잘못된_꼴이면_미룬다`, `HTTP가_아닌_주소면_미룬다`).
- [x] 요청 객체의 `toString()`에 회원 번호와 동의 값이 없고, JSON 칸은 ver3 `member_id`, ver2 `user_id`, `keep_pseudonymized` 그대로다(`삭제_요청_객체의_문자열에는_회원_번호와_동의_값이_없다`).
- [x] 실제 판정 서버(AI 저장소 main `6ba1abc`로 만든 로컬 이미지 `widyu-ai-forget-local`, `widyu-stage0-forget-local`)에서 확인했다(2026-12-13). 없는 회원은 두 서버 모두 200 `ok: true`, `keep_pseudonymized`가 문자열이면 400, ver2 `/api/hr`로 모델을 만든 회원은 `model_in_memory: true`, ver3 수집으로 상태를 만든 회원은 `keep_pseudonymized: true`로 `state_in_memory: true`, `pseudonymized_rows: 2`였고 삭제 뒤 `/health`에서 그 회원이 사라졌다. `AiMemberForgetClientContainerTest`(환경변수가 있을 때만 돈다)가 같은 서버에 통과했다.
- [x] `./gradlew :backend:widyu-api:test`가 통과한다.

로그에 응답 본문을 남기지 않는 것은 테스트가 아니라 코드 검수로 확인한다(6절). 요청 본문은 위 `toString()` 테스트로 확인한다.

## 8. 영향 범위 / 마이그레이션

### 8.1 배포 선행 조건

**판정 서버 삭제 입구가 배포된 뒤에 이 변경을 배포한다.** 개발 서버의 지금 ver2 이미지(07-25 빌드)에는 `/api/forget`이 없어 404다. 이 변경이 먼저 나가면 모든 탈퇴 회원의 삭제가 매일 밤 미뤄진다. 개발 서버의 탈퇴 30일 삭제는 지금 실제로 지우고 있으므로, 미뤄지는 동안 「탈퇴 30일 뒤 삭제」 약속을 지키지 못한다. 자료가 지워지지 않는 쪽의 실패라 잃는 자료는 없다.

배포 전 확인:

1. 개발 서버 ver2 컨테이너에 `curl -X POST <ver2>/api/forget -H 'Content-Type: application/json' -d '{"user_id":"0","keep_pseudonymized":false}'`가 200 `ok: true`인지 본다.
2. `AI_STAGE0_URL`을 준 서버면 ver3 `/api/stage0/forget`도 같게 본다. ver3 컨테이너가 AI 저장소 main(`6ba1abc` 이후)으로 만든 이미지여야 한다. 옛 커밋 이미지(`widyu-stage0-local` 등)에는 입구가 없다.

배포 뒤 확인: 다음 날 03:50 뒤 `data_purge_log`에 `withdrawn.ai_forget` 행이 생겼는지 본다. 생겼으면 미룬 회원이 있다. 이유는 WARN `판정 서버 회원 삭제`의 `status`나 `exception`으로 본다. `status=404`면 입구 없는 이미지다.

### 8.2 스위치를 만들지 않는 이유

- ver3는 주소(`AI_STAGE0_URL`)가 비면 부르지 않으므로 주소가 이미 스위치다.
- ver2는 주소가 늘 있다. 그래도 「ver2 삭제를 건너뛰는」 스위치는 만들지 않는다. 그 스위치를 켜면 판정 서버 자료를 남긴 채 DB만 지워 이 작업의 약속(5절)을 깬다. 다시 부를 근거도 사라진다.
- 실패하면 미루는 쪽이라 배포 순서를 어겨도 자료를 잃지 않는다. 미룬 수가 `data_purge_log`와 WARN에 보인다.
- 탈퇴 삭제 전체를 멈추는 기존 스위치 `RETENTION_WITHDRAWAL_PURGE_ENABLED=false`(LLD-0187)는 그대로 쓸 수 있다.

### 8.3 코드

- 신규 `AiMemberForgetClient`(heart, 결과 `Result`, 요청 `ForgetRequest`). `Stage0Sender`에 송신 잠금 안에서 실행하는 `whileSendingPaused`와 주소 조립 `urlOf`(수집 주소도 같이 쓴다). `Stage0SampleBuffer`에 `remove`.
- `WithdrawnMemberPurgeService`가 `AiMemberForgetClient`에 의존한다. 서비스의 `keepIfDue`가 `WithdrawnMemberPurgeRepository`의 대상 재확인 `isDue`(고르기와 같은 조건 `DUE_MEMBER`를 함께 쓴다)와 `keepsPseudonymized`를 묶는다. 키 상수 `PSEUDONYMIZED_RESEARCH_USE`.
- LLD-0220 8.4절 5번 (2), 8.5절 마지막 항목, 9절 5번을 이 문서로 가리키게 고쳤다.

## 9. 미결정 사항 (Open Questions)

1. **판정 서버 새 이미지의 개발 서버 배포 시점 (AI 담당, 미정).** ver2는 AI 저장소 main 재빌드, ver3는 이미지 이름이 정해지지 않았다. 답 전 동작(제안): 이 변경을 개발 서버에 배포하지 않는다(8.1).
2. **전체 철회한 뒤 새로 등록하며 5번에 다시 동의한 참가자 (PM 확인).** 지금 규칙은 한 번이라도 5번을 철회했으면(전체 철회 포함) 남기지 않는다. 새 서면 동의가 앞선 철회를 대신하는지는 PM 답이 없다. 답 전 동작(제안): `false`(남기지 않음). 지금 개발 서버에서 이런 회원이 생기는 경로는 관리자 재등록뿐이다.

## 10. 참고

- WIDYU-ai main `6ba1abc`: `HearRate_ver3/app.py`(`forget`, 맨 위 설명), `HearRate_ver3/README.md`(「회원 탈퇴 삭제」), `HearRate_ver2/app.py`(`forget_member`), `HearRate_ver2/forget.py`
- `WithdrawnMemberPurgeService`, `WithdrawnMemberPurgeRepository`, `AiMemberForgetClient`, `Stage0Sender`, `Stage0SampleBuffer`, `RestClientConfig.stage0RestTemplate`
- 테스트: `WithdrawnMemberPurgeServiceTest`(H2), `AiMemberForgetClientHttpTest`(JDK 내장 HTTP 서버), `AiMemberForgetClientContainerTest`(실제 컨테이너, 환경변수 필요)
