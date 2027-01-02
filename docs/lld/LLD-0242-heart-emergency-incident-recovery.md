# LLD-0242: 심박 위급 저장 뒤 사건 열기 실패 복구

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1382 |
| 관련 ADR | - (선행 설계 [LLD-0160](LLD-0160-heart-emergency-open-after-connection-release.md), [LLD-0103](LLD-0103-incident-lock-before-snapshot.md), [LLD-0053](LLD-0053-heart-decision-record.md)) |
| 작성자 | Claude |
| 작성일 | 2026-12-29 |

## 1. 목적 / 배경

심박 위급은 두 트랜잭션으로 나뉜다. 저장 트랜잭션이 심박 이벤트와 위급 기록(`heart_rate_emergency`)을 커밋한 뒤, 호출자가 `HeartRatePersistenceService.notifyEmergency`로 새 트랜잭션(`HeartRateEmergencyNotificationService.handleHeartRateEmergency`)을 열어 사건을 연다(LLD-0160). 두 번째 트랜잭션이 예외로 실패하면 ERROR 로그만 남고, 두 트랜잭션 사이에 서버가 멈추면 아무것도 남지 않는다. 앱은 저장 성공 응답을 받아 다시 보내지 않고, 다시 보내도 UK 충돌로 「이미 저장됨」 처리되어 사건 열기를 건너뛴다. 결과적으로 위급 기록만 남고 사건과 보호자 알림이 생기지 않으며, 되살리는 경로가 없다.

이 틈은 09557fe6(#706, 2026-10-02)에서 사건이 커밋 후 리스너로 열리면서 생겼다. 그 전에는 위급 기록과 발송 요청을 한 트랜잭션에 저장했다. 심박 저장과 사건 열기를 원자적으로 묶지 못한 이중 쓰기 문제다.

## 2. 범위

### In scope
- 변경 모듈: widyu-domain, widyu-api
- 위급 기록에 사건 처리 시각 열(`incident_processed_at`)을 둔다. 위급 기록은 이미 심박 저장과 같은 트랜잭션에 쓰이므로, 이 열이 비어 있는 행이 「사건 열기 대기」 표식(Outbox)이 된다. 새 테이블을 만들지 않는다.
- 사건 열기 트랜잭션 안에서 해당 위급 기록에 처리 시각을 조건부로 채운다. 이미 채워져 있으면 사건을 열지 않는다(멱등).
- 처리 시각이 빈 위급 기록을 주기적으로 찾아 사건을 다시 여는 스케줄러를 둔다.
- 사건 열기 실패, 복구 실패, 복구 건수와 처리 대기 지연을 지표로 낸다.
- 운영 경보 규칙(`monitoring/grafana/alerting-prod/rules.yml`)에 복구 실패, 만료, 처리 대기 지연을 더한다.

### Out of scope
- 저장 트랜잭션 자체가 실패한 경우(DB 장애): 기존 저하 경로(`DegradedEmergencyAlertService`, LLD-0087)가 맡는다.
- 사건 열기 실패 즉시 저하 경로로 알리는 것(LLD-0160 9절 Open Question). 이번 복구 스케줄러가 DB 회복 뒤 사건을 연다.
- 낙상 사건: 심박 위급 경로만 다룬다.

## 3. 인터페이스 / API

HTTP, WebSocket 요청과 응답은 바뀌지 않는다.

설정(`application-sensor.yml`, `sensor.incident` 아래):

| 키 | 기본값 | 의미 |
| --- | --- | --- |
| `heart-recovery-poll-ms` | 30000 | 복구 스케줄러 주기 |
| `heart-recovery-grace-sec` | 30 | 저장 뒤 이 시간이 지나도 처리되지 않은 위급만 복구 대상으로 본다. 정상 경로와 겹치지 않게 하는 여유 |
| `heart-recovery-max-age-min` | 30 | 이보다 오래된 미처리 위급은 사건을 열지 않고 만료로 표시한다 |

## 4. 데이터 모델

`heart_rate_emergency`(엔티티 `com.widyu.heart.HeartRateEmergency`, widyu-domain):

| 열 | 타입 | 의미 |
| --- | --- | --- |
| `incident_processed_at` | `DATETIME(6) NULL` | 사건을 열었거나 기존 사건에 붙였거나 만료로 처리한 시각. NULL이면 사건 열기 대기 |

- 인덱스 `idx_heart_emergency_pending (incident_processed_at, created_at)`: 복구 조회용.
- 버전 파일 `V27__heart_emergency_incident_processed_at.sql`. 열 추가, 기존 행은 `incident_processed_at = created_at`으로 채운다(과거 위급을 다시 처리하지 않기 위해). V26은 다른 브랜치(feature/1303)가 쓰고 있어 건너뛴다.
- `HeartRateEmergencyEvent`에 `measuredAt`을 더한다. 위급 기록은 `(member_id, measured_at)` UK로 찾는다.

## 5. 처리 흐름

### 5.1 정상 경로 (바뀌는 부분만)
1. 저장 트랜잭션(단건 `saveMeasurement`, 배치 `saveBatchSample`)은 지금과 같다. 새 위급 기록의 `incident_processed_at`은 NULL이다.
2. 호출자가 `notifyEmergency(memberId, decision, measuredAt)`을 부른다.
3. `handleHeartRateEmergency`(REQUIRES_NEW):
   1. 회원 행 잠금(LLD-0103, 첫 쿼리 유지).
   2. `UPDATE heart_rate_emergency SET incident_processed_at = :now WHERE member_id = :memberId AND measured_at = :measuredAt AND incident_processed_at IS NULL`.
   3. 갱신 행이 0이면 이미 처리된 위급이므로 사건을 열지 않고 끝낸다.
   4. 1이면 지금과 같이 사건을 열거나 붙이고 최초 알림을 낸다. 처리 시각과 사건은 같은 트랜잭션으로 커밋되거나 함께 롤백된다.
4. 예외는 지금처럼 `notifyEmergency`가 잡는다. ERROR 로그에 더해 실패 카운터를 올린다. 처리 시각이 롤백되어 NULL로 남으므로 복구 대상이 된다.

### 5.1.1 위급 기록을 쓰는 다른 경로
- 개발용 위급 발생(`DevIncidentService`)은 위급 기록을 저장하고 같은 트랜잭션에서 사건을 직접 연다. 저장할 때 처리 시각을 함께 채워 복구 대상에서 뺀다. 비워 두면 테스터가 30초 안에 사건을 끝냈을 때 복구가 같은 위급으로 사건을 다시 열고 알림을 또 보낸다.
- 위급 주소 채우기(`fillEmergencyAddress`, #1287)는 트랜잭션 없이 위급 기록을 읽고 카카오를 기다린 뒤 저장했다. 그 사이 복구가 처리 시각을 채우면 엔티티 병합이 읽어 둔 NULL로 덮는다. 주소 칸만 바꾸는 조건부 UPDATE(`assignLocationIfEmpty`)로 바꾼다.

### 5.2 복구 스케줄러 `HeartEmergencyRecoveryScheduler`
1. `@Scheduled(fixedDelay = heart-recovery-poll-ms)`. 트랜잭션 없음. 기존 `IncidentTimeoutScheduler`처럼 대상 조회와 건별 트랜잭션을 나눈다.
2. `incident_processed_at IS NULL AND created_at < now - grace` 인 행을 id 키셋으로 최대 100건씩, 한 번에 최대 10쪽 조회한다. 10쪽을 다 채워 끊기면 다음 주기는 마지막 id부터 이어 읽고, 끝까지 읽으면 다시 처음부터 읽는다. 늘 처음부터 읽으면 계속 실패하는 앞쪽 1,000건이 만료(30분)될 때까지 뒤쪽 위급을 한 번도 시도하지 못한다.
3. 건마다:
   - 건마다 처리 직전 시각으로 `measured_at`이 `now - max-age`보다 오래됐는지 본다. 오래됐으면 처리 시각만 채우고(만료) WARN 로그와 만료 카운터를 남긴다. 사건은 열지 않는다(9절).
   - 아니면 `handleHeartRateEmergency(new HeartRateEmergencyEvent(memberId, null, measuredAt))`. 5.1의 조건부 UPDATE가 정상 경로와의 경합을 막는다.
   - 예외는 만료 처리를 포함해 건별로 잡아 WARN 로그와 복구 실패 카운터를 남기고 다음 건으로 간다. 한 건의 DB 오류가 같은 주기의 다른 위급 복구를 막지 않는다. 다음 주기에 다시 시도한다.
4. `handleHeartRateEmergency`가 실제로 사건을 열거나 붙였을 때(true)만 복구 성공 카운터를 올린다. 조회와 처리 사이에 정상 경로가 먼저 처리했으면 false라 세지 않는다.
5. 주기 끝에 처리 시각이 빈 위급 중 가장 오래된 저장 시각을 읽어 대기 시간 게이지를 갱신한다. 없으면 0이다. 성공한 건의 처리 시간만 재면 계속 실패하는 위급이 빠지므로 남은 대기로 잰다. 인덱스 `(incident_processed_at, created_at)`의 첫 항목이라 조회 한 번이다.

배치 위급을 복구할 때는 판정 식별자를 넘기지 않는다. 사건은 단건 위급처럼 회원과 종류로 붙거나 열리고, 사건의 `decision_id`, `level`, `run_id`와 판정 기록의 알림 도달 기록(LLD-0053 5.2)은 비게 된다. 복구는 드문 경로라 이 손실을 받아들인다.

## 6. 예외 / 에러 처리

새 에러 코드 없음.

- 사건 열기 예외: 정상 경로는 ERROR 로그와 `heart.emergency.incident.open.failed` 카운터, 복구 경로는 WARN 로그와 `heart.emergency.incident.recovery.failed` 카운터. 둘 다 처리 시각이 롤백되어 다음 복구 주기에 다시 시도한다.
- 회원이 없는 등 다시 해도 사건을 열 수 없는 경우(`BusinessException`, 예: 회원 행 잠금의 `MEMBER_NOT_FOUND`): 복구가 매 주기 같은 실패를 반복하지 않도록 만료로 표시한다. 그 밖의 `RuntimeException`은 일시 오류로 보고 처리 시각을 비운 채 다음 주기에 다시 시도한다.
- 지표: `heart.emergency.incident.open.failed`(정상 경로 실패), `heart.emergency.incident.recovery.failed`(복구 실패), `heart.emergency.incident.recovered`(복구 성공), `heart.emergency.incident.expired`(만료 처리), `heart.emergency.incident.pending.age.seconds`(가장 오래된 대기 위급의 대기 초, 게이지).
- 운영 경보(긴급):
  - 「위급 사건 열기 실패」: 기존 로그 규칙에 복구 실패(`심박 위급 사건 복구 실패`)와 만료(`심박 위급 사건 열기 만료`) 로그를 더한다. 저장 직후 서버가 멈추면 정상 경로 실패 로그가 없어 복구 로그가 첫 신호다. 만료는 보호자에게 알리지 않았다는 뜻이다.
  - 「심박 위급 사건 열기 지연」: 대기 게이지가 120초를 넘으면 울린다. 정상이면 grace 30초와 주기 30초 안에 복구되므로 2분은 복구가 두 번 넘게 실패했다는 뜻이다.
  - 한계: 게이지는 스케줄러가 갱신하므로 스케줄러 자체가 멈추면 값이 갱신되지 않는다. DB 장애로 멈추는 경우는 「DB 커넥션 부족」 경보가 맡는다.

## 7. 인수조건 (Acceptance Criteria)

- [x] 정상 경로에서 위급 한 건을 저장하고 사건을 열면 위급 기록의 처리 시각이 채워지고 사건 1건이 열린다(`HeartEmergencyIncidentRecoveryTest`).
- [x] 사건 열기가 예외로 실패하면 처리 시각은 사건과 함께 롤백되어 NULL로 남고, 정상 경로는 실패 카운터를 1 올린다(`HeartEmergencyIncidentRecoveryTest`, `HeartRatePersistenceServiceTest`).
- [x] 처리 시각이 NULL이고 grace가 지난 위급을 복구 스케줄러가 처리하면 사건 1건이 열리고 처리 시각이 채워진다(`HeartEmergencyIncidentRecoveryTest`).
- [x] 이미 처리된 위급을 정상 경로나 복구 스케줄러가 다시 처리해도 사건을 새로 열지 않고 본인 확인 푸시도 다시 보내지 않는다. 상황 창을 0분으로 둬 처리 표시가 없으면 새 사건이 열리는 조건에서 확인했다. 처리 표시 검사를 뺀 변이에서는 사건이 3건 열려 테스트가 실패했다(`HeartEmergencyIncidentRecoveryTest`).
- [ ] 정상 경로와 복구 스케줄러가 같은 위급을 동시에 처리하는 경우는 재현 테스트를 두지 않았다. 회원 행 잠금(LLD-0103) 뒤 조건부 UPDATE가 InnoDB 행 잠금으로 처리권을 한쪽에만 주는 것에 기댄다. 복구는 저장 뒤 grace(30초)가 지난 위급만 보므로 정상 경로와 겹치려면 정상 경로가 30초 넘게 걸려야 한다.
- [x] grace 안의 위급은 복구 스케줄러가 건드리지 않고, 측정 뒤 30분이 지난 위급은 사건 없이 만료로 처리 시각이 채워진다(`HeartEmergencyIncidentRecoveryTest`). 다시 해도 열 수 없는 위급은 만료, 일시 오류는 다음 주기로 넘긴다(`HeartEmergencyRecoverySchedulerTest`).
- [x] 버전 파일을 모두 적용한 MySQL에서 엔티티 검증이 통과한다(`FlywayMigrationMySqlTest` 4건, 로컬 Docker MySQL 8.0). 같은 DB에 처리 시각이 빈 행 2건을 넣고 V27의 UPDATE를 실행하면 두 행 모두 `created_at`으로 채워진다(수동 확인).
- [x] 위급 한 건 처리 중 사용 커넥션이 1개를 넘지 않는다(`ReadThenRecordConnectionPoolMySqlTest` 6건 통과).
- [x] 복구 중 일시 오류가 나면 복구 실패 카운터가 1 오른다. 대기 위급이 있으면 게이지가 가장 오래된 것의 대기 초를, 없으면 0을 낸다(`HeartEmergencyRecoverySchedulerTest`).
- [x] 한 주기가 10쪽에서 끊기면 다음 주기는 끊긴 id부터 읽는다. 이어 읽기를 뺀 변이에서 테스트가 실패했다(`HeartEmergencyRecoverySchedulerTest`).
- [x] 운영 경보 규칙의 로그 문구와 지표 이름이 Java와 맞는다(`scripts/docker/test_prod_monitoring.py`의 `test_log_alerts_match_messages_in_java`). 실제 Grafana에서 경보가 울리는지는 운영 배포 뒤 확인한다.
- [x] `bash scripts/harness/verify.sh`가 통과한다(규칙 검사 통과, API 테스트 2,834건 실패 0, 제외 79).

참고: `IncidentConcurrentOpenMySqlTest`는 이 브랜치와 develop(c807b3a6) 모두에서 「둘째 트랜잭션이 회원 행 잠금을 기다리지 않았습니다」로 실패한다. 이 테스트의 이벤트에는 측정 시각이 없어 이번 변경 경로를 타지 않으며, 원인은 따로 확인해야 한다.

## 8. 영향 범위 / 마이그레이션

- DDL: `V27__heart_emergency_incident_processed_at.sql`(열, 인덱스, 기존 행 채우기). dev, prod는 `ddl-auto: validate`라 엔티티와 함께 배포해야 한다.
- 정상 경로에 조건부 UPDATE 한 번이 늘어난다. 회원 행 잠금 뒤라 같은 시니어의 위급끼리만 직렬화되고, 이는 지금도 같다.
- 복구 스케줄러가 30초마다 인덱스 조회 한 번을 한다. 대상이 없으면 빈 결과다.
- 클라이언트 영향 없음.

## 9. 미결정 사항 (Open Questions)

없음. 아래 두 항목은 2026-12-29 사용자가 정했다.

- [x] 늦게 연 사건의 순서: 복구로 연 사건도 정상 경로와 같이 `self-check-first` 설정을 따른다(시니어 본인 확인 먼저). 동작 규칙을 하나로 유지한다.
- [x] 복구 시간 한도(`heart-recovery-max-age-min`): 30분. 측정 뒤 30분이 지난 미처리 위급은 사건을 열지 않고 만료로 표시하며 WARN 로그와 지표만 남긴다.
