# LLD-0195: 알림 목록 항목의 category를 탭 값으로 바꾸고 아이콘 종류를 싣기

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1185 |
| 관련 ADR | [ADR-0037](../adr/ADR-0037-notification-center-model.md) |
| 작성자 | Claude |
| 작성일 | 2026-11-29 |

## 1. 목적 / 배경

보호자 앱 알림 목록이 두 가지로 어긋난다(2026-11-28 프론트 제보).

1. **칩**: 앱은 항목의 `category`와 `label`이 같은 탭(`/api/v1/fcm/categories`)의 이름을 칩으로 띄우고, 읽음 처리 때도 그 탭의 안 읽은 수를 줄인다. 그런데 v1 목록(`GET /api/v1/fcm`)의 `category`는 저장 카테고리(`FcmCategory`)다. [LLD-0117](LLD-0117-notification-list-tabs.md) 2절이 「앱 아이콘용」으로 남겨 둔 값이다. 그래서 목표 알림(`MEDICINE_SCHEDULE`, `WALK`, `HEALTH_SCHEDULE`, `TARGET`)은 칩이 없고, 심박 위급, 도움 요청, 괜찮다는 응답 안내(`HEART_MESSAGE`, 탭은 위치)에는 「메시지」가 붙고, 위치 조회 통보(`LOCATION_NOTICE`, 탭은 기타)는 칩이 없다. 앨범만 두 값이 같아 맞다.
2. **아이콘**: 앱은 `image`(어르신이나 작성자 프로필 사진)를 아이콘 자리에 띄운다. 사진이 없으면 회색 자리표시가 뜬다. 디자인(피그마 「알림 아이콘」)은 종류별 아이콘 8종(앨범, 위치, 약, 걷기, 건강일정, 심박수 위험, 사용자 사진, 사용자 사진 기본)을 쓴다.

**LLD-0117 2절 Out of scope의 「목록 항목의 `category` 필드는 저장 카테고리 값(앱 아이콘용)을 그대로 내려준다」 결정을 이 문서가 바꾼다.** `category`는 탭 값으로 바꾸고, 아이콘은 새 필드 `icon`이 맡는다.

## 2. 범위

### In scope
- 변경 모듈: widyu-domain(`NotificationType`에 아이콘 속성, `NotificationIcon`), widyu-api(v1, v2 목록 응답, Swagger 예시)
- v1 목록 항목 `category`를 탭 값(`MESSAGE`, `GOAL`, `ALBUM`, `LOCATION`, `ETC`)으로 바꾼다. v2(`NotificationEnvelope.category`)와 같은 계산(`NotificationCenterFilter.categoryOf`)을 쓴다.
- v1, v2 목록 항목에 `icon`을 새로 싣는다.

### Out of scope
- `image` 값, FCM 푸시 데이터와 푸시 이미지. 사람 사진 아이콘과 안드로이드 큰 사진은 계속 `image`를 쓴다.
- 스키마. 목표 달성의 아이콘은 저장된 `event_id`로 판정한다(4절).
- `/api/v1/fcm?category=` 필터와 `/api/v1/fcm/categories` 수 계산. LLD-0117로 이미 탭 기준이다.
- 앱 화면, 아이콘 이미지.

## 3. 인터페이스 / API

### `GET /api/v1/fcm` 항목 (v1)

```json
{
  "notificationId": 1,
  "image": "https://cdn.widyu.store/profile/123.png",
  "category": "GOAL",
  "icon": "WALK",
  "title": "...", "content": "...", "createdAt": "2026-11-29T09:00:00",
  "isRead": false, "path": "/goal/walk?seniorId=12"
}
```

### `GET /api/v1/notifications` 항목 (v2)

`category` 다음에 `icon`(String, null 아님)이 붙는다. 나머지 필드는 그대로다.

### 앱 계약

| 필드 | 변경 | 앱 동작 |
| --- | --- | --- |
| `category` (v1) | 저장 카테고리 → 탭 `label` | 지금 코드(`label == category`) 그대로 칩과 탭 수가 맞는다 |
| `icon` (v1, v2) | 새 필드, 항상 값이 있다 | 값별 내장 아이콘을 띄운다 |
| `icon == PROFILE` | - | `image`(v2 `imageUrl`)가 있으면 사람 사진, 없으면 사용자 사진 기본 아이콘 |
| 모르는 `icon` 값 | - | 기본 아이콘(사용자 사진 기본). 서버가 값을 더해도 앱이 깨지지 않게 한다 |
| `image` | 바꾸지 않음 | `PROFILE`일 때만 쓴다 |

`icon` 값: `ALBUM`(앨범), `LOCATION`(위치), `MEDICINE`(약알림), `WALK`(걷기알림), `HEALTH_SCHEDULE`(건강일정 알림), `HEART_DANGER`(심박수 위험), `PROFILE`(사용자 사진 등록/기본).

## 4. 데이터 모델

테이블 변경 없음.

### 탭 값 (`NotificationCenterFilter.categoryOf`)

행에 종류(`type`)가 있으면 `type.centerFilter()`, 없으면(옛 행) 저장 카테고리로 정한다(LLD-0117 4절 표). 둘 다 없으면 `ETC`다. 종류 없는 옛 행에서 저장 카테고리가 없던 경우 v2 `category`는 지금까지 null이었고 이제 `ETC`다.

### 아이콘 (`NotificationType.icon`, `NotificationIcon.of`)

종류마다 `NotificationType` 생성자 인자로 아이콘을 둔다. 푸시 전용, 데이터 전용 종류도 값을 가진다.

| 아이콘 | 종류 |
| --- | --- |
| `MEDICINE` | MEDICATION_REMINDER_10/20, MEDICATION_PROOF_MISSING, MEDICATION_SCHEDULE_CHANGED/CREATED/DELETED, MEDICATION_SCHEDULE_SYNC |
| `WALK` | WALK_GOAL_UNMET, WALK_GOAL_CHANGED, WALK_DATA_SYNC |
| `HEALTH_SCHEDULE` | HEALTH_SCHEDULE_UPCOMING/CREATED/UPDATED/DELETED |
| `LOCATION` | SAFE_ZONE_EXITED/ENTERED, LOCATION_ACCESS_NOTICE/DIGEST |
| `HEART_DANGER` | HEART_RATE_EMERGENCY, SELF_HELP_REQUESTED, SELF_HELP_REQUEST_CANCELLED, SAFETY_SENIOR_OK_NOTICE_HEART, SAFETY_SELF_CHECK, FOLLOWUP_SURVEY_REQUESTED(잠정) |
| `ALBUM` | ALBUM_UPLOAD_COMPLETE, ALBUM_UNLOCKED, ALBUM_ALL_VIEWED |
| `PROFILE` | ALBUM_CREATED, ALBUM_COMMENTED, ALBUM_REPLIED, ALBUM_LIKED, ALBUM_OPENED_BY_SENIOR, HEART_MESSAGE_RECEIVED, CHEER_MESSAGE_RECEIVED, FAMILY_LEADER_CHANGED, GOALS_ACHIEVED_GROUPED(잠정), POINT_EARNED/POINT_USED(잠정), GOAL_ACHIEVED(판정 실패 시), SENIOR_WITHDRAWN(어르신 탈퇴 안내, LLD-0186) |

**목표 달성(`GOAL_ACHIEVED`)** 은 달성한 목표로 정한다. `GoalAchievedEvent`가 처음 도입(903c4cd7)부터 `event_id`를 `G01:W:<걷기 id>`, `G01:H:<건강 일정 id>`, `G01:M:<복약 인증 id>`로 만들고, 센터 행은 이 값을 그대로 저장한다. 그래서 접두어로 `WALK`, `HEALTH_SCHEDULE`, `MEDICINE`을 고른다. 접두어가 다르면 `PROFILE`이다. 스키마는 바꾸지 않는다.

**종류 없는 옛 행**은 저장 카테고리로 정한다: `MEDICINE_SCHEDULE`→`MEDICINE`, `WALK`→`WALK`, `HEALTH_SCHEDULE`→`HEALTH_SCHEDULE`, `SAFE_ZONE`, `LOCATION_NOTICE`→`LOCATION`, `INCIDENT_SELF_CHECK`→`HEART_DANGER`, 그 밖(`ALBUM`, `HEART_MESSAGE`, `TARGET`, `ETC`, 없음)→`PROFILE`.

## 5. 처리 흐름

1. v1 `FcmNotificationResponse.from`, v2 `NotificationEnvelope.from`이 행마다 `NotificationCenterFilter.categoryOf(row)`, `NotificationIcon.of(row).name()`을 부른다.
2. `NotificationIcon.of`: `GOAL_ACHIEVED`면 `event_id` 접두어, 종류가 있으면 `type.icon()`, 없으면 저장 카테고리.

조회 쿼리와 트랜잭션은 바뀌지 않는다.

## 6. 예외 / 에러 처리

새 에러 코드 없음. 판정할 수 없는 값은 예외 대신 `ETC`(탭), `PROFILE`(아이콘)로 내려준다.

## 7. 인수조건 (Acceptance Criteria)

- [x] v1 항목 `category`: 목표 알림(복약, 걷기, 목표 달성)은 `GOAL`, 심박 위급은 `LOCATION`, 위치 조회 통보는 `ETC`, 하트 메시지는 `MESSAGE`다.
- [x] 종류 없는 옛 행의 `category`는 저장 카테고리의 탭이고(`HEALTH_SCHEDULE`→`GOAL`, `LOCATION_NOTICE`→`ETC`), 저장 카테고리도 없으면 `ETC`다.
- [x] v1 탭별 목록의 모든 항목 `category`가 조회한 탭 `label`과 같다.
- [x] 모든 `NotificationType`이 3절 배정표의 아이콘을 가진다. 새 종류를 더하면 배정표 테스트가 실패한다.
- [x] 목표 달성 `icon`은 걷기 `WALK`, 건강 일정 `HEALTH_SCHEDULE`, 복약 `MEDICINE`이고 `event_id`로 판정할 수 없으면 `PROFILE`이다.
- [x] 종류 없는 옛 행도 저장 카테고리로 `icon`을 받는다.
- [x] v2 항목의 `category`, `icon`이 같은 행의 v1 값과 같다.
- [x] `image`, FCM 푸시 데이터는 바뀌지 않는다.
- [x] Swagger 목록 예시에 `icon`이 있다.
- [x] `./gradlew :backend:widyu-api:test`, `:backend:widyu-domain:test`가 통과한다.

## 8. 영향 범위 / 마이그레이션

- DB 변경 없음.
- 앱: v1 `category` 값이 바뀐다. 위듀케어(`categoryName`)와 위듀(`nameOf`) 앱 모두 이미 탭 `label`과 비교하므로 고칠 것이 없다. 저장 카테고리 값으로 분기하는 앱 코드가 있다면 `icon`으로 옮겨야 한다. `icon`을 쓰려면 앱이 아이콘 7종과 모르는 값의 기본 아이콘을 넣어야 한다.
- v2: `icon`이 추가되고, 저장 카테고리 없는 옛 행의 `category`가 null에서 `ETC`로 바뀐다.

## 9. 미결정 사항 (Open Questions)

- [ ] 잠정 배정 4개의 디자인 확인: `GOALS_ACHIEVED_GROUPED`(목표 여러 개 달성)→`PROFILE`, `FOLLOWUP_SURVEY_REQUESTED`(후속 설문)→`HEART_DANGER`, `POINT_EARNED`/`POINT_USED`→`PROFILE`. 바꾸려면 `NotificationType`의 아이콘 인자만 고친다.
- [ ] 종류도 저장 카테고리도 없는(또는 `ALL`로 저장된) 옛 행은 항목 `category`가 `ETC`지만 기타 탭 목록과 안 읽은 수(`legacyCategories`)에는 들어가지 않고 전체, 안 읽음에서만 보인다. 이런 행이 실제로 있는지 개발 DB에서 세어 보고, 있으면 기타 탭 조회에 포함할지 정한다(Codex 검수 제안, 2026-11-29).

## 10. 참고
- [LLD-0117](LLD-0117-notification-list-tabs.md) 탭 분류, [LLD-0069](LLD-0069-goal-achieved-and-point-center.md) 목표 달성 eventId
- 보호자 앱 `lib/views/notification/notification_view_model.dart`(`categoryName`, 읽음 시 탭 수 감소), `notification_tile.dart`(칩, `image`)
