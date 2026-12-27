# LLD-0219: 보호자가 위치를 확인해도 어르신께 알리지 않는다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1249 |
| 관련 ADR | [ADR-0036](../adr/ADR-0036-privacy-records-consent-access-logs.md) 결정 4를 바꾼다. [LLD-0130](LLD-0130-location-access-notice-immediate.md) 「열람마다 즉시 통보」와 [LLD-0189](LLD-0189-home-outing-access-no-notice.md) 「홈 외출 여부만 제외」를 대체한다 |
| 작성자 | Claude |
| 작성일 | 2026-12-04 |

## 1. 목적 / 배경

보호자가 어르신 위치를 볼 때마다(최근 위치, 15분 이동 경로, 가족 목록, 실시간 구독) 어르신에게 「○○ 님이 내 위치를 확인했어요.」(L01)가 간다. 홈 외출 여부는 LLD-0189에서 이미 뺐다. 2026-12-04 사용자(제품 담당) 결정으로 나머지 경로도 알리지 않는다.

## 2. 범위

### In scope
- 다섯 경로 모두 `location_access_log`에 기록만 하고 FCM을 접수하지 않는다. `notified_at`은 비어 있다
- 미통보 기록을 묶어 보내던 요약(L02)을 지운다. `LocationAccessDigestScheduler`, `LocationAccessDigestSender`, 저장소의 선점과 대상 조회 쿼리, `location-access.digest-cron` 설정
- 요약을 남겨 두면 서버를 시작할 때마다 그동안 쌓인 열람이 L02로 한꺼번에 나가므로 함께 지운다

### Out of scope
- 열람 기록 조회 API(`GET /api/v1/location/access-logs/mine`)와 관리자 CSV 내보내기는 그대로다. 새 행은 `notifiedAt`이 null이다
- 알림 종류 `LOCATION_ACCESS_NOTICE`, `LOCATION_ACCESS_DIGEST`와 문구 L01, L02는 남긴다. 이미 쌓인 알림센터 행이 이 값을 읽는다
- `location_access_log.notified_at` 컬럼과 `LocationAccessLog.markNotified`는 남긴다. 스키마를 바꾸지 않는다

## 3. 처리 흐름

- `LocationAccessLogService.record`: 본인 조회, 탈퇴 어르신 확인 뒤 저장하고 끝낸다. `FcmService` 의존을 뺐다
- 이 변경 전에 쌓인 미통보 행(홈 외출 여부, LLD-0130 이전 옛 행)도 더는 요약으로 나가지 않는다

## 4. 인수조건 (Acceptance Criteria)

- [ ] 보호자가 다섯 경로 중 어느 것으로 위치를 봐도 열람 기록 한 줄이 남고 `notified_at`이 null이다
- [ ] 위치 열람으로 FCM이 접수되지 않는다(`LocationAccessLogService`에 FCM 의존이 없다)
- [ ] 서버 시작 뒤 위치 열람 요약 알림이 나가지 않는다(요약 스케줄러가 없다)
- [ ] 본인 조회, 탈퇴 어르신 조회는 이전처럼 기록하지 않는다
- [ ] `LocationAccessLogServiceTest`가 통과한다

## 5. 법적 확인과 되돌리기

- LLD-0130은 위치정보법 제19조③(제3자 제공 시 매회 즉시 통보)을 근거로 열람마다 알렸다. 이번 결정의 법적 근거(회신 문서, 회신 기관)는 저장소에 없다. **확인 필요**
- 되돌릴 때는 이 PR을 되돌린다. 요약까지 되살리면 그동안 쌓인 미통보 행이 서버 시작 때 한꺼번에 나가므로, 되살리기 전에 이 기간 행의 `notified_at`을 채울지 먼저 정한다
