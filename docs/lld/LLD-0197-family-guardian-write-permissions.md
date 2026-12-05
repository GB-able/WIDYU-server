# LLD-0197: 부모님 추가와 안심구역은 방장만, 약 복용 일정은 가족 보호자 모두 바꾼다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1192 |
| 관련 ADR | [ADR-0002](../adr/ADR-0002-auth-jwt-family-access.md)(가족 접근 검증) |
| 관련 LLD | [LLD-0061](LLD-0061-medicine-schedule-leader-next-day.md)의 쓰기 권한(E10)을 이 문서가 대체한다. 다음 날 적용 규칙은 그대로다. [LLD-0064](LLD-0064-leader-change-and-guardian-order.md)(방장 변경) |
| 작성자 | Claude / feature-1192 |
| 작성일 | 2026-11-30 |

## 1. 목적 / 배경

2026-11-30 사용자(제품 담당) 결정으로 가족 보호자 쓰기 권한을 아래 표로 정했다. develop(`9a44e97d`) 코드는 세 곳이 표와 달랐다. 부모님 추가와 안심구역 추가, 편집, 삭제는 가족 보호자 누구나 할 수 있었고, 약 복용 일정 추가, 수정, 삭제는 방장만 할 수 있었다.

| 기능 | 권한 | 변경 전 | 이 문서 |
| --- | --- | --- | --- |
| 부모님 추가 | 방장만 | 가족 보호자 누구나 | 바꾼다 |
| 부모님 수정(이름, 전화번호, 주소, 사진, 초대코드), 삭제 | 방장만 | 방장만 | 그대로 |
| 안심구역 추가, 편집, 삭제 | 방장만 | 가족 보호자 누구나 | 바꾼다 |
| 안심구역 조회 | 가족 보호자 모두 | 가족 보호자 모두 | 그대로 |
| 약 복용 일정 추가, 수정, 삭제 | 가족 보호자 모두 | 방장만 | 바꾼다 |
| 걷기 목표 추가, 수정 | 가족 보호자 모두 | 가족 보호자 모두 | 그대로 |
| 건강 일정 추가, 수정, 삭제 | 가족 보호자 모두 | 가족 보호자 모두 | 그대로 |

## 2. 범위

### In scope
- 변경 모듈: widyu-api만. 스키마, 에러 코드 변경 없음
- 부모님 추가, 안심구역 쓰기 3개에 방장 확인을 넣는다
- 약 복용 쓰기 3개의 방장 확인을 가족 보호자 확인으로 바꾼다
- 바뀐 API의 Swagger 설명과 403 문구

### Out of scope
- 앱 화면 변경. 앱 저장소는 읽기만 한다(7절에 조사 결과)
- 시니어 본인의 쓰기 권한. 시니어는 지금처럼 안심구역과 약 복용 일정을 쓸 수 없다(403)
- 방장이 없는 가족(옛 데이터)의 복구. 방장이 없으면 부모님 추가, 안심구역 쓰기를 아무도 못 한다. 방장 변경과 위임 규칙은 LLD-0064가 지킨다

## 3. 인터페이스 / API

응답 본문과 성공 코드는 바뀌지 않는다. 바뀌는 것은 누가 200을 받는지다.

| API | 변경 전 | 변경 후 | 거부 응답 |
| --- | --- | --- | --- |
| `POST /api/v1/mypage/guardian/seniors` (부모님 추가) | 가족 보호자 | 방장 | 403 `AUTH_4030` 「방장만 수행할 수 있습니다.」 |
| `POST /api/v1/goals/parent-locations` (안심구역 추가) | 가족 보호자 | 대상 시니어 가족의 방장 | 403 `AUTH_4030` 「방장만 수정할 수 있습니다.」 |
| `PATCH /api/v1/goals/parent-locations/{parentLocationId}` (편집) | 가족 보호자 | 방장 | 같음 |
| `DELETE /api/v1/goals/parent-locations/{memberId}/{parentLocationId}` (삭제) | 가족 보호자 | 방장 | 같음 |
| `POST /api/v1/goals/medicine-schedules?memberId=` (약 일정 추가) | 방장 | 대상 시니어 가족의 보호자 | 시니어 403 「복약 일정은 보호자만 변경할 수 있습니다.」, 가족 밖 보호자 403 「가족으로 연결된 시니어만 접근할 수 있습니다.」 |
| `PUT /api/v1/goals/medicine-schedules/{scheduleId}?memberId=` (수정) | 방장 | 가족 보호자 | 같음 |
| `DELETE /api/v1/goals/medicine-schedules/{scheduleId}?memberId=` (삭제) | 방장 | 가족 보호자 | 같음 |

- 부모님 추가의 거부 응답은 기존 방장 변경, 보호자 순서 변경, 구성원 삭제와 같은 `verifyGuardianLeader`를 쓴다. 가족이 없는 보호자도 이 확인에서 403이 된다. 이전에는 404(「연결된 가족이 없습니다.」)였다.
- 약 일정 쓰기에서 `memberId`가 없으면 400(「대상 시니어 ID가 필요합니다.」)인 것은 그대로다.

## 4. 처리 흐름

### 부모님 추가
1. `GuardianMyPageCommandService.addSenior`가 `FamilyAccessService.verifyGuardianLeader(현재 보호자)`를 부른다. 보호자 `FamilyMembership.isLeader`가 false거나 행이 없으면 403.
2. 통과하면 기존 `GuardianMyPageService.addSenior`(시니어 회원, 프로필, 집 안심구역 저장)를 그대로 실행한다.

부모님 수정과 같은 커맨드 서비스 계층에서 확인한다. 같은 클래스의 방장 변경, 순서 변경, 구성원 삭제도 이 계층에서 `verifyGuardianLeader`를 부른다.

### 안심구역 쓰기
1. `ParentLocationService.create/update/delete`가 `verifyFamilyAccess` 대신 `verifyLeaderAccess(현재 보호자, 대상 시니어)`를 부른다. 이 메서드는 가족 관계를 먼저 보고(가족 아니면 403), 그 시니어의 가족에서 현재 보호자가 방장인지 본다(아니면 403).
2. 대상 시니어는 추가, 편집에서는 요청 본문 `memberId`, 삭제에서는 경로 `memberId`다. 편집, 삭제는 기존처럼 `findByIdAndMember(parentLocationId, 대상 시니어)`로 그 행이 대상 시니어 것인지 확인한다. 다른 시니어의 행 ID를 넣으면 400(「존재하지 않는 장소입니다.」, 「이미 삭제된 장소입니다.」)이다. 그래서 방장 판정은 행이 속한 시니어 기준과 같다.
3. `HOME` 유형 추가, 편집은 권한 확인 전에 400(「집 주소는 마이페이지에서만 수정할 수 있습니다.」)이다. 집 안심구역은 부모님 주소 수정(이미 방장만)으로만 바뀐다.

시니어 본인이 안심구역을 쓰는 경로는 없다. 시니어가 위 API를 부르면 `verifyLeaderAccess` 안의 가족 관계 확인(`existsByGuardianIdAndSeniorProfileId`)에서 403이다. 변경 전에도 `verifyFamilyAccess`에서 같은 403이었다. 집 안심구역은 가입(`SeniorAuthService`)과 부모님 추가 때 서버가 만든다.

### 약 복용 일정 쓰기
1. `@ValidateFamilyAccess`가 기존처럼 가족 관계를 본다.
2. `MedicineScheduleController.verifyScheduleWriteAccess`: 시니어면 403, `memberId`가 없으면 400, 그다음 `verifyLeaderAccess` 대신 `verifyFamilyAccess`를 부른다.
3. 서비스의 기존 검사는 그대로다. 수정, 삭제는 일정의 회원이 대상 시니어와 다르면 403(「해당 스케줄을 수정할 권한이 없습니다.」)이다.

방장 여부는 요청마다 `family_membership.is_leader`를 읽는다. 방장 변경(LLD-0064)이 커밋되면 다음 요청부터 새 방장 기준이다. 캐시는 없다.

## 5. 예외 / 에러 처리

새 에러 코드는 없다. 모두 기존 `ErrorCode.FORBIDDEN`(403, `AUTH_4030`)과 `BAD_REQUEST`(400)이다. 메시지만 3절 표와 같다.

## 6. 인수조건 (Acceptance Criteria)

- [x] 방장이 아닌 가족 보호자의 부모님 추가, 안심구역 추가, 편집, 삭제는 403이고 저장, 변경, 삭제가 일어나지 않는다
- [x] 방장의 부모님 추가, 안심구역 추가, 편집, 삭제는 반영된다
- [x] 방장이 아닌 가족 보호자도 약 일정을 추가, 수정, 삭제한다
- [x] 가족이 아닌 보호자의 약 일정 추가, 수정, 삭제는 403이다. 시니어 본인은 계속 403이다
- [x] 방장을 바꾸면 옛 방장의 안심구역 추가는 403, 새 방장은 성공한다
- [x] Swagger(`GuardianMyPageDocs.addSenior`, `ParentLocationDocs`, `MedicineScheduleDocs`)의 권한 설명이 위 표와 같다
- [x] `FamilyWritePermissionIntegrationTest`(H2, 실제 서비스), `ParentLocationServiceTest`, `MedicineScheduleControllerTest`와 `:backend:widyu-api:test`, `:backend:widyu-domain:test`가 통과한다

## 7. 영향 범위

### 서버
- 스키마, 설정 변경 없음. 배포만으로 적용된다.

### 보호자 앱(위듀케어, 읽기 조사 2026-11-30, `main` `62ec812`)
- 부모님 추가: 부모님 목록 화면(`widyu_profiles_view.dart`)이 `UserProvider.isLeader`일 때만 추가 버튼을 그린다. 방장이 아닌 보호자에게 버튼이 없어 403을 받을 경로가 화면에는 없다. 403이 오면 「가족 추가에 실패했습니다. 다시 시도해주세요.」 토스트가 뜬다(`add_profile_view_model.dart`).
- 안심구역: 추가 버튼(`safe_place_widget.dart`)과 편집, 삭제 버튼(`safe_place_item.dart`)이 `isLeader`일 때만 보인다. 403이 오면 추가, 편집은 「새로운 장소 등록에 실패했습니다.」, 삭제는 「장소 삭제에 실패했습니다.」 토스트다. 서버 메시지는 보여 주지 않는다.
- 약 복용: 약 일정 화면은 방장 여부를 보지 않고 모든 보호자에게 추가, 수정, 삭제를 보여 준다. 지금까지 방장이 아닌 보호자는 「저장에 실패했어요. 다시 시도해주세요.」(추가, 수정) 또는 무반응(삭제)이었고, 이 변경 뒤에는 성공한다. 앱 변경은 필요 없다.
- `isLeader`는 앱 시작(`UserProvider.init`)과 가족 관리 화면 진입 때 `GET /api/v1/mypage/guardian/family/members`의 `isCurrentUserLeader`로 갱신된다. 다른 기기에서 방장이 바뀐 직후에는 앱이 옛 값으로 버튼을 보여 줄 수 있고, 그때 서버가 403을 돌려준다.

## 8. 미결정 사항 (Open Questions)

- [ ] 방장이 아닌 보호자가 403을 받았을 때 앱이 「방장만 할 수 있어요」처럼 이유를 알려 줄지. 지금은 버튼을 숨겨 화면에서는 나오지 않고, 나오더라도 일반 실패 토스트다. 앱 정책 결정이 필요하다.

## 9. 참고
- 이슈 #1192
- `FamilyAccessService.verifyLeaderAccess`, `verifyGuardianLeader`, `verifyFamilyAccess`

## 10. 추가: 시니어 초대 코드 노출과 가족 코드 재발급 (#1253, 2026-12-05)

시니어는 전화번호와 초대 코드로 로그인한다. 방장이 아닌 보호자가 시니어 상세 조회에서 두 값을 모두 받으면 시니어로 로그인해 1절 표의 방장 전용 변경을 우회할 수 있었다. 가족 코드는 생성 뒤 바뀌지 않아 내보낸 보호자가 같은 코드로 다시 들어올 수 있었다.

- `GET /api/v1/mypage/guardian/seniors/{memberId}`의 `inviteCode`는 그 시니어 가족의 방장에게만 채운다. 방장 판정은 부모님 수정과 같은 `existsByGuardianIdAndSeniorProfileIdAndIsLeaderTrue`다. 방장이 아니면 빈 문자열이다. null이 아닌 이유: 보호자 앱(`WIDYU-care` `main` `8cae570`)의 `Senior` 모델이 `inviteCode`를 null 불가 `String`으로 읽어, null이면 부모님 프로필 화면이 로딩에서 멈춘다. 전화번호는 화면에 필요해 그대로 준다.
- 초대 코드를 담는 다른 보호자용 응답은 없다(시니어 목록 `ConnectedSeniorResponse`는 ID, 이름, 사진만). 관리자 응답과 시니어 본인 응답은 범위 밖이다.
- 방장이 보호자를 가족에서 내보내면(`DELETE /api/v1/mypage/guardian/family/members/{memberId}`) 같은 트랜잭션에서 가족 코드를 새로 발급한다. 생성 규칙은 가족 생성과 같은 `FamilyCodeGenerator`(6자리 영문 대문자, 숫자, 중복 확인 5회)다. 시니어를 내보낼 때는 바꾸지 않는다.

인수조건
- [x] 방장이 아닌 가족 보호자의 시니어 상세 응답에 초대 코드가 없고, 방장은 받는다(`FamilyInviteCodeIntegrationTest`, `GuardianMyPageServiceTest`)
- [x] 보호자를 내보낸 뒤 이전 가족 코드로는 가족 참여가 `INVITE_CODE_NOT_FOUND`이고, 새 코드로는 참여된다(`FamilyInviteCodeIntegrationTest`)
