# LLD-0194: S3 버킷 공개 읽기를 프로필과 앨범으로 좁히고 복약 인증 사진은 서명 주소로 내려준다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1184 |
| 관련 ADR | ADR-0004(서버 경유 업로드), ADR-0030(센서 원본 S3). 내보내기 서명 주소는 [LLD-0050](LLD-0050-run-export.md) 그대로 |
| 작성자 | Claude |
| 작성일 | 2026-11-29 |

## 1. 목적 / 배경

개발 서버 버킷은 목록 조회만 막혀 있고, 객체 주소를 알면 경로와 상관없이 로그인 없이 받을 수 있다. 2026-11-29 경로별 표본 익명 GET이 `profile/`, `albums/`, `medication-proof/`, `sensor/` 모두 200이었다. 버킷 정책이 버킷 전체(`<bucket>/*`) 공개 읽기로 보인다(정책 원문은 직접 보지 못했다).

`sensor/`에는 심박을 포함한 센서 원본이, `medication-proof/`에는 어르신이 찍은 복약 사진이 있다. 객체 이름에 ULID, SHA-256, 무작위 값이 들어가 추측은 어렵지만, 주소가 한 번 로그나 화면 공유로 새면 기한 없이 누구나 받을 수 있다.

이 작업은 익명 읽기를 앱이 공개 주소로 직접 여는 `profile/`, `albums/`로 좁히고, 그 밖의 경로 가운데 앱이 여는 복약 인증 사진은 서버가 짧게 유효한 서명 주소로 내려주게 바꾼다.

## 2. 범위

### In scope
- 변경 모듈: widyu-api만. 스키마 변경 없음
- `S3ReadUrlSigner`(새 컴포넌트): 저장 주소를 앱이 열 주소로 바꾼다
- 복약 인증 사진을 내려주는 응답 다섯 곳(3절)
- 설정 `cloud.aws.s3.private-read-url-ttl`(환경변수 `S3_PRIVATE_READ_URL_TTL`, 기본 `10m`)
- 버킷 정책 초안과 적용 순서(7절). 적용은 AWS 권한이 있는 사람이 콘솔에서 한다

### Out of scope
- `profile/`, `albums/`의 비공개 전환. 앱 화면, 알림 푸시 이미지, 알림센터가 모두 공개 주소를 그대로 쓰므로 앱 영향이 크다. 후속으로 둔다
- `albums/staging/`만 따로 막기. 앱은 서명 PUT으로 올리기만 하고 읽지 않지만, 이번 정책은 `albums/*` 단위로 둔다
- DB에 저장한 주소를 키로 바꾸는 이관. 응답에서 키를 뽑아 서명하면 충분하다(5절)
- 버킷 정책을 코드나 IaC로 관리하기. 저장소에 AWS 관리 권한이 없다
- 앱 코드. 앱은 받은 주소를 그대로 연다

## 3. 경로 분류와 바뀌는 응답

버킷에 쓰는 코드를 모두 찾아 경로별로 나눴다. 앱 동작은 GB-able/WIDYU-widyu(위듀, 시니어), GB-able/WIDYU-care(위듀케어, 보호자) 2026-11-29 기본 브랜치를 읽어 확인했다.

| 경로 | 쓰는 코드 | DB에 남는 값 | 누가 읽는가 | 이번 처리 |
| --- | --- | --- | --- | --- |
| `profile/` | `MyPageProfileService` | `member.profile_image` 전체 주소 | 두 앱이 공개 주소로 연다(프로필 위젯). 알림 푸시 `image`와 알림센터 `imageUrl`도 모두 이 값이다 | 공개 유지 |
| `albums/photos`, `albums/videos`, `albums/thumbnails` | `AlbumFileService`, `AlbumUploadSessionFacadeImpl`(staging에서 복사) | `album_media_url.media_url`, `album_thumbnail_url.thumbnail_url` 전체 주소 | 두 앱이 공개 주소로 연다 | 공개 유지 |
| `albums/staging` | `AlbumUploadSessionFacadeImpl`(서명 PUT 발급) | 업로드 세션의 키 | 앱은 올리기만 한다. 서버가 복사 후 지운다 | `albums/*`에 묶여 공개 유지 |
| `medication-proof/{memberId}/` | `MedicationProofService` | `medication_proof_images.image_url` 전체 주소 | 위듀케어가 연다(`home_medicine_card.dart`, `goal/_widgets/medicine_card.dart`의 `CustomNetworkImage`). 위듀는 응답을 파싱만 하고 화면에 쓰지 않는다 | **서명 주소로 응답** |
| `sensor/{memberId}/...` | `SensorBatchService`, `HeartRateBatchIngest` | `sensor_batch.s3_key`(키만) | 서버만 SDK로 읽는다(`RunExportAssembler`, `SensorWindowExportService`, `FallAssessmentService`) | 코드 변경 없음, 정책으로 비공개 |
| `exports/{runId}/...` | `RunExportWorker` | `run_export.s3_key`(키만) | 관리자가 이미 서명 주소로 받는다(`RunExportService.status`, LLD-0050) | 코드 변경 없음, 정책으로 비공개 |

알림 푸시 이미지: `FcmSendDto`의 `image`를 채우는 곳(앨범, 안심구역, 걷기, 건강 일정, 복약 일정, 가족 메시지, DB 장애 중 긴급 알림 스냅샷)은 모두 보낸 사람이나 어르신의 `profile_image`다. 복약 인증 사진을 푸시에 싣는 곳은 없다. 그래서 푸시와 알림센터는 이번 변경과 정책 적용의 영향을 받지 않는다.

복약 인증 사진 주소가 바뀌는 응답:

| API | 응답 필드 | 쓰는 앱 |
| --- | --- | --- |
| `GET /api/v1/home/guardian/cards` | `medicine.latestProofImageUrl` | 위듀케어 홈 |
| `GET /api/v1/goals/home/guardian` | `medicine.medicineSchedules[].proofImageUrl` | 위듀케어 목표 |
| `GET /api/v1/goals/medicine-schedules/daily` | `medicineSchedules[].proofImageUrl` | 두 앱 모델(화면 사용은 미확인) |
| `GET /api/v1/home/senior/cards` | `medicine.proofImageUrl` | 위듀(화면 미사용) |
| `GET /api/v1/goals/home/senior` | `medicine.proofImageUrl`, `medicine.scheduleStatuses[].proofImageUrl` | 위듀(화면 미사용) |

## 4. 인터페이스 / API

API 경로와 필드 이름, 타입은 그대로다. 값만 바뀐다.

- 이전: `https://<bucket-host>/medication-proof/7/20261129_101500_ab12cd34.jpg`
- 이후: 같은 주소 뒤에 `?X-Amz-Algorithm=AWS4-HMAC-SHA256&...&X-Amz-Expires=600&X-Amz-Signature=...`

`null`이던 값은 계속 `null`이다. 이 버킷 밖의 주소(개발 데이터의 외부 이미지 등)는 서명할 수 없으므로 그대로 내려간다.

## 5. 처리 흐름

`S3ReadUrlSigner.readableUrl(storedUrl)`:

1. 값이 없거나 `S3_BASE_URL + "/"`로 시작하지 않으면 그대로 돌려준다.
2. 앞부분을 떼어 객체 키를 얻는다(`S3Service.extractObjectKey`와 같은 규칙).
3. 키가 `profile/`, `albums/`로 시작하면 저장 주소를 그대로 돌려준다. 이 목록은 7절 정책의 공개 경로와 같아야 한다.
4. 나머지는 `S3DirectUploadService.presignGet(key, privateReadUrlTtl)`로 서명 GET 주소를 만든다. 서명은 서버 자격증명으로 로컬에서 계산하며 S3를 호출하지 않는다.

응답을 만드는 서비스(`GuardianHomeService`, `GoalHomeService`, `MedicineScheduleService`, `SeniorHomeService`)가 대표 인증의 첫 사진 주소를 꺼낸 뒤 이 메서드를 거쳐 DTO에 넣는다. 시니어 응답 DTO 두 개는 인증 엔티티 대신 완성된 주소를 받도록 팩토리 인자를 바꿨다. 트랜잭션 경계는 그대로다.

### 선택 이유
- **DB는 그대로 두고 응답에서 서명한다.** 저장 주소에서 키를 뽑는 규칙이 이미 삭제 경로(`S3Service.extractObjectKey`)에 있고, 스키마 변경과 기존 행 이관이 필요 없다. 롤백도 코드만 되돌리면 된다.
- **경로 목록은 "공개 예외"로 둔다.** 서명 대상 목록(`medication-proof/`)을 두면 새 비공개 경로를 앱에 줄 때 빠뜨리기 쉽다. 정책과 같은 공개 목록을 두고 나머지를 모두 서명하면 새 경로가 생겨도 기본이 비공개 쪽이다.
- **유효 시간 기본 10분.** 화면을 여는 동안 사진을 받기에 충분하고, 주소가 새도 10분 뒤 열리지 않는다. 설정값이라 배포 환경에서 바꿀 수 있다. IAM 사용자 자격증명의 서명 주소 상한은 7일이다.

### 감수하는 단점
- 위듀케어는 `CachedNetworkImage`로 주소를 캐시 키로 쓴다. 서명 주소는 조회할 때마다 달라 같은 사진을 다시 받는다. 복약 사진은 작고 하루 몇 장이라 받아들인다.
- 화면을 10분 넘게 띄워 둔 채 이미지가 메모리 캐시에서 빠지면 다시 그릴 때 403이 나고 앱의 오류 자리표시가 보인다. 화면을 새로 고치면 새 주소를 받는다.

## 6. 예외 / 에러 처리

새 에러 코드는 없다. 서명은 로컬 계산이라 네트워크 실패가 없다. 서명기 생성 실패(지역 설정 누락 등)는 지금 업로드 세션, 내보내기와 같이 기동 뒤 첫 사용 때 예외가 난다.

## 7. 버킷 정책 초안과 적용 순서

### 정책 초안

`<BUCKET_NAME>`은 대상 버킷 이름(개발: 이슈 #1184의 버킷)이다. 계정 ID, IAM 사용자 이름은 저장소에 적지 않는다.

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "PublicReadProfileAndAlbums",
      "Effect": "Allow",
      "Principal": "*",
      "Action": "s3:GetObject",
      "Resource": [
        "arn:aws:s3:::<BUCKET_NAME>/profile/*",
        "arn:aws:s3:::<BUCKET_NAME>/albums/*"
      ]
    }
  ]
}
```

기존 정책에 공개 읽기 말고 다른 Statement(예: `arn:aws:iam::<ACCOUNT_ID>:user/<SERVER_IAM_USER>`의 쓰기 권한)가 있으면 지우지 않고 그대로 둔다. 바꾸는 것은 `Principal: "*"`인 공개 읽기 Statement의 `Resource`뿐이다.

### 적용 순서

1. 이 변경을 개발 서버에 배포한다.
2. 위듀케어 홈과 목표 탭에서 복약 인증 사진이 보이는지 본다. 응답의 주소에 `X-Amz-Signature`가 붙어 있는지 확인한다.
3. 콘솔에서 지금 버킷 정책 JSON을 복사해 보관한다(롤백용).
4. 공개 읽기 Statement의 `Resource`를 위 초안처럼 바꿔 저장한다.
5. 확인한다.
   - `sensor/`, `medication-proof/`, `exports/` 표본 객체의 공개 주소 익명 GET이 403
   - `profile/`, `albums/` 표본 익명 GET이 200
   - 위듀케어에서 복약 인증 사진이 계속 보인다(서명 주소가 IAM 권한으로 열린다). 정책 적용 전에는 공개 읽기가 대신 허용하므로 이 확인은 4번 뒤에만 의미가 있다
   - 응답에서 받은 서명 주소를 10분 뒤 열면 403

5번에서 복약 사진이 403이면 서버 IAM 사용자에 `medication-proof/*`의 `s3:GetObject`가 없는 것이다. 3번에서 보관한 정책으로 되돌리고 IAM 권한을 먼저 넓힌다.

## 8. 인수조건 (Acceptance Criteria)

- [x] AC1. 버킷 안 `profile/`, `albums/` 밖 경로의 저장 주소는 같은 키의 서명 GET 주소로 바뀐다(`X-Amz-Signature` 포함)
- [x] AC2. 서명 주소의 유효 시간은 `cloud.aws.s3.private-read-url-ttl`이고 기본 10분이다(`X-Amz-Expires=600`)
- [x] AC3. `profile/`, `albums/` 주소는 그대로다. `profile-backup/`처럼 이름만 비슷한 경로는 서명한다
- [x] AC4. `null`과 이 버킷 밖 주소(외부 이미지, 모양만 비슷한 다른 호스트)는 그대로다
- [x] AC5. 3절 응답 다섯 곳의 복약 인증 사진 주소가 서명 주소로 나간다(보호자 홈, 보호자 목표 홈, 일자별 조회는 서비스 테스트로 확인)
- [ ] AC6. 정책 적용 뒤 `sensor/`, `medication-proof/` 익명 GET이 403이고 위듀케어 복약 사진은 보인다(7절, 사람이 확인)
- [ ] AC7. 정책 적용 뒤 서명 주소가 만료되면 열리지 않는다(7절, 사람이 확인)
- [x] Swagger 필드 설명에 서명 주소와 유효 시간을 적는다
- [x] `./gradlew :backend:widyu-api:test`, `:backend:widyu-domain:test`가 통과한다

## 9. 영향 범위 / 마이그레이션

- **DB**: 변경 없음. 저장된 주소는 그대로이며 응답 때만 서명한다.
- **설정**: `S3_PRIVATE_READ_URL_TTL`(선택, 기본 `10m`). 없으면 기본값을 쓴다.
- **앱**: 필드 이름, 타입 그대로. 위듀케어는 받은 주소를 그대로 열므로 앱 수정이 필요 없다. 주소를 저장해 두고 나중에 여는 동작은 확인한 코드에 없다.
- **알림 푸시, 알림센터**: 프로필 사진만 쓰므로 영향 없음.
- **기존 저장 주소**: `S3_BASE_URL`과 다른 호스트 형식으로 저장된 옛 행이 있으면 서명되지 않고 그대로 나가며, 정책 적용 뒤 403이 된다. 개발 DB에서 이런 행이 있는지는 확인하지 못했다(10절 미결정).
- **롤백**: 정책을 먼저 7절 3번에서 보관한 원본으로 되돌리고 코드를 되돌린다. 코드만 되돌리면 정책이 적용된 상태에서 복약 사진이 403이다.

## 10. 미결정 사항 (Open Questions)

- [ ] 서명 주소 유효 시간 10분 확정 여부(이슈 #1184 정책 확인 항목)
- [ ] `profile/`, `albums/` 비공개 전환 시점. 앱 화면, 푸시 이미지, 알림센터를 함께 바꿔야 한다
- [ ] 개발 DB `medication_proof_images.image_url` 중 `S3_BASE_URL`로 시작하지 않는 행이 있는지. 있으면 정책 적용 전에 정리한다
- [ ] 운영 버킷에도 같은 정책을 둘지. 운영 서버는 아직 없다

## 11. 참고

- 이슈 #1184
- `S3DirectUploadService.presignGet`: 내보내기 다운로드(LLD-0050 5.8)와 같은 메서드를 쓴다
- AWS 문서: Sharing objects with presigned URLs, Bucket policy examples
