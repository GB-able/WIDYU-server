# LLD-0196: 저장하는 사진에서 촬영 위치(GPS)를 지우기

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1188 |
| 관련 ADR | - |
| 작성자 | Claude |
| 작성일 | 2026-11-30 |

## 1. 목적 / 배경

앨범 사진 원본에 촬영 위치(EXIF GPS 위경도)가 그대로 남아 공개 주소(`albums/`)로 나간다. 2026-11-30 개발 서버 최근 앨범 사진 12장을 확인한 결과 아이폰 원본 HEIC 6장 모두에 GPS IFD(위도 tag 2, 경도 tag 4)가 있었다. JPG 2장, PNG 4장에는 없었다. 좌표 값은 보지 않고 태그 유무만 봤다. 사진 주소가 새면 촬영 장소(대개 집)까지 드러난다.

서버는 앨범 업로드를 마칠 때 staging 객체를 최종 키로 복사만 하고(`AlbumUploadSessionFacadeImpl`), EXIF를 다루는 코드가 없었다. 서버가 multipart로 받아 바로 올리는 복약 인증 사진, 프로필 사진, 옛 앨범 multipart 업로드도 같다.

## 2. 범위

### In scope
- 변경 모듈: widyu-api(지우는 함수, 저장 경로 3곳, 관리자 일괄 처리 API), widyu-domain(`AdminAction.PHOTO_LOCATION_STRIP`)
- 새로 저장하는 사진에서 EXIF GPS IFD와 XMP의 GPS 값을 지운다. 지원 형식: JPEG, HEIC/HEIF, PNG, WebP.
- 이미 저장된 사진을 다시 처리하는 관리자 API. 기본은 세기만 한다(dry-run).

### Out of scope
- **영상의 위치 메타데이터.** 6절에 조사 결과와 후속 방안을 적는다.
- GIF, BMP. 위치 메타데이터를 담는 표준 자리가 없다.
- 위치 외 메타데이터(기기 모델, 촬영 시각, Apple MakerNote, XMP의 도시·국가 이름 같은 IPTC 위치 문자열). 좌표가 아니라 이번 범위에서 뺀다.
- JPEG MPF 보조 이미지(첫 이미지 EOI 뒤에 붙는 게인맵·깊이 이미지)의 EXIF, JPEG 확장 XMP(`http://ns.adobe.com/xmp/extension/`). 첫 이미지의 SOS 전까지만 본다. 개발 서버 표본의 JPEG에는 GPS가 없어 실제 영향은 확인하지 못했다.
- 기존 사진 일괄 처리의 **실행**. 수단만 두고, 실행 시점은 이슈의 「정책 확인 필요」로 남긴다.
- 스키마 변경, 라이브러리 추가.

## 3. 인터페이스 / API

### 3.1 지우는 함수

`com.widyu.global.util.PhotoLocationStripper.strip(byte[] original, String objectKey)` → `Result(bytes, outcome, format)`

| outcome | 뜻 | bytes |
| --- | --- | --- |
| `STRIPPED` | 위치를 지웠다 | 새 배열(길이 같음. PNG 압축 XMP만 예외, 5.1의 7) |
| `NO_LOCATION` | 지원 형식이고 위치가 없다 | 입력 배열 그대로 |
| `UNSUPPORTED` | 모르는 형식이거나 null | 입력 배열 그대로 |
| `MALFORMED` | 구조를 해석하지 못했다(GPS 값 위치가 블록 밖이거나 자료형을 모르는 경우, 위치를 구하지 못한 Exif·XMP 항목 포함). `WARN`에 키와 형식만 남긴다 | 입력 배열 그대로 |

형식은 Content-Type이 아니라 파일 앞 바이트로 정한다(`FFD8FF`, PNG 서명, `RIFF....WEBP`, 4번째 바이트부터 `ftyp`).

### 3.2 관리자 일괄 처리

```http
POST /api/v1/admin/photos/location-strip?prefix=albums/photos/&startAfter=&limit=20&apply=false
```

| 파라미터 | 필수 | 설명 |
| --- | --- | --- |
| `prefix` | 예 | `albums/photos/`, `medication-proof/`, `profile/` 중 하나로 시작. 아니면 400 `REQ_4000` |
| `startAfter` | 아니오 | 이 키 다음부터 사전순으로 읽는다. 앞 응답의 `nextStartAfter`. S3 키는 1024바이트까지라 길이를 막지 않고, 감사 로그 상세(500자)에는 앞 150자만 남긴다 |
| `limit` | 아니오(20) | 1~100 |
| `apply` | 아니오(false) | true일 때만 덮어쓴다 |

```json
{
  "code": "200",
  "message": "사진 촬영 위치 처리 완료",
  "data": {
    "applied": false,
    "scanned": 20,
    "skippedTooLarge": 0,
    "withLocation": 7,
    "overwritten": 0,
    "failed": 0,
    "malformed": 0,
    "nextStartAfter": "albums/photos/12/20261101_101010_ab12cd34.HEIC",
    "auditLogged": false
  }
}
```

인가는 `/api/v1/admin/**`의 ROLE_ADMIN 규칙과 접속기록 인터셉터를 그대로 따른다. `apply=true`면 페이지마다 `admin_audit_log`에 `PHOTO_LOCATION_STRIP`(대상 유형 `S3_PREFIX`, 상세에 prefix, startAfter, 건수)을 남긴다. dry-run은 객체를 바꾸지 않으므로 접속기록만 남는다(`auditLogged=false`). 덮어쓴 뒤 감사 저장이 실패하면 사진은 이미 바뀌었으므로 응답은 그대로 돌려주고 `auditLogged=false`로 알린다. 이 페이지에서 덮어쓴 키 목록과 건수는 서버 WARN 로그에 남긴다(키에는 좌표나 파일 내용이 없다).

## 4. 데이터 모델

변경 없음. `AdminAction`에 값 하나를 더한다. `admin_audit_log.action`은 VARCHAR(50)이고 CHECK 제약이 없어(V2) 스키마 변경이 필요 없다.

## 5. 처리 흐름

### 5.1 지우는 방식: 재인코딩 없이 제자리에서

1. 컨테이너 구조로 TIFF(EXIF) 블록과 XMP 패킷 위치를 찾는다. 문자열 검색으로 찾지 않는다.
   - JPEG: SOS(`FFDA`) 전까지 세그먼트를 돈다. APP1이 `Exif\0\0`로 시작하면 그 뒤가 TIFF, `http://ns.adobe.com/xap/1.0/\0`이면 XMP다.
   - HEIC/HEIF: 최상위 `meta` 상자의 `iinf`에서 `Exif` 항목과 `mime`(`application/rdf+xml`) 항목을 찾고 `iloc`로 위치를 구한다(구성 방식 0 파일 오프셋, 1 `idat` 오프셋). 항목이 여러 구간(extent)에 나뉘어 있으면 `iloc` 순서대로 이어 붙여 처리한 뒤 바뀐 바이트를 각 구간에 되돌려 쓴다. 다른 항목을 참조하는 구성 방식 2나 길이 0 구간은 위치를 구하지 못한 것으로 보고 `MALFORMED`다. 구간은 구성 방식 0이면 파일 안, 1이면 `idat` 본문 안에 있어야 하고, 기준 오프셋과 구간 오프셋, `idat` 시작을 더할 때 `long`이 넘치면(조작된 큰 값) `MALFORMED`다. `iinf`에 Exif·XMP 항목이 있는데 `iloc`가 없으면 `MALFORMED`다. 구간 수는 할당 전에 남은 `iloc` 바이트로 검사하고, Exif·XMP 항목의 구간만 보관한다. 구간이 겹치면 이어 붙인 크기가 입력보다 커질 수 있어, 모든 Exif·XMP 항목 구간 길이의 합이 파일 크기를 넘거나 구간끼리 겹치면(되돌려 쓸 때 지운 바이트를 원본으로 덮을 수 있다) 할당, 수정 전에 `MALFORMED`다. Exif 항목은 표준(ISO/IEC 23008-12 부록 A)대로 앞 4바이트가 그 뒤에서 TIFF 헤더까지의 거리(`exif_tiff_header_offset`)다. 적힌 거리 → 4바이트 바로 뒤 → `Exif\0\0` 뒤 순서로 TIFF 헤더를 찾는다. 보통은 거리 6과 `Exif\0\0`이고, 거리가 0이면 4바이트 뒤에 TIFF 헤더(`MM\0*`)가 바로 이어지는 경우다. 이슈 조사 때 본 「`Exif\0\0` 없이 TIFF 헤더로 바로 시작」하는 항목도 이 경우로 본다(추정, 그 파일은 다시 확인하지 못했다). **4바이트 오프셋 필드 자체가 없는 비표준 항목은 처리하지 않는다**(`MALFORMED`, 8.1절). 개발 서버 아이폰 HEIC 13장은 모두 거리 6과 `Exif\0\0`였다.
   - PNG: `eXIf` 청크가 TIFF다(`Exif\0\0`를 붙인 파일도 받는다). 키워드가 `XML:com.adobe.xmp`인 `iTXt`가 XMP다. 압축 플래그, 언어 태그, 번역 키워드 뒤의 본문만 본다.
   - WebP: `EXIF` 청크가 TIFF, `XMP ` 청크가 XMP다.
2. TIFF 헤더를 검증한다(바이트 순서 `II`/`MM`, 42, IFD 오프셋과 항목 수가 블록 안). 실패하면 `MALFORMED`다.
3. IFD0에서 GPS 포인터(tag `0x8825`)를 찾는다. 없으면 TIFF는 그대로다. 둘 이상이면 하나만 지우고 나머지 좌표를 남길 수 있어 `MALFORMED`다.
4. GPS IFD의 각 항목에 대해 값이 4바이트를 넘어 바깥에 있으면 그 데이터를 0으로 채운다(위도·경도 RATIONAL 3개 = 24바이트). 그 뒤 항목 수, 항목, 다음 IFD 포인터를 0으로 채운다. 값 위치가 TIFF 블록 밖이거나 자료형 번호를 모르면 `MALFORMED`로 원본을 둔다. 일부만 지우고 `STRIPPED`로 돌려주면 일괄 처리가 덜 지운 본문으로 원본을 덮기 때문이다. 지울 구간(GPS IFD와 그 값)이 남길 구간(TIFF 헤더, IFD0·Exif IFD·Interop IFD·IFD1의 항목 표와 값, 썸네일 본문)과 겹쳐도 `MALFORMED`다. 손상된 GPS 포인터가 IFD0를 가리키면 Orientation까지 지우게 되기 때문이다. 겹침은 두 구간 목록을 시작 위치로 정렬해 한 번에 훑어 확인하고(O(n log n)), 목록마다 4,096개를 넘으면 비교 전에 `MALFORMED`다(정상 사진은 수십~수백 개). 하위 IFD는 방문한 위치를 기록해 순환이나 중복 참조를 한 번만 보고, 깊이 4(정상 파일은 IFD0 → Exif IFD → Interop IFD의 두 단계)를 넘으면 `MALFORMED`다. 조작된 깊은 사슬의 재귀가 `StackOverflowError`를 내면 Exception이 아니어서 앨범 마무리의 정리(catch)를 건너뛰기 때문이다.
5. **IFD0에서 `0x8825` 항목 자체를 뺀다.** 뒤 항목과 다음 IFD(썸네일 IFD1) 포인터를 12바이트 당기고, 끝에 남는 12바이트를 0으로 채운 뒤 항목 수를 하나 줄인다. 다른 데이터는 TIFF 시작 기준 절대 오프셋이라 당겨도 깨지지 않는다.
   - 포인터 값을 0으로 바꾸는 방식은 쓰지 않는다. 오프셋 0은 TIFF 헤더 자체라, 그대로 IFD로 읽는 해석기가 `MM`(0x4D4D)을 항목 수로 읽는다.
   - 항목 수 0인 GPS IFD를 가리키게 두는 방식도 쓰지 않는다. TIFF 6.0은 IFD에 항목이 하나 이상 있어야 한다고 정한다.
6. XMP는 정규식이 아니라 태그 단위로 읽는다. 로컬 이름(접두사를 뗀 이름, 접두사는 `exif:`, `_exif:`, 없음 모두 가능)이 `GPS`로 시작하는 요소는 시작 태그부터 끝 태그까지, 시작 태그 안의 같은 이름 속성은 이름부터 값까지 같은 길이의 공백(0x20)으로 덮는다. 설명 본문, 주석, CDATA, 처리 지시(`<?xpacket?>`) 안의 글자는 태그가 아니므로 건드리지 않는다. `xmlns:gps="…"` 같은 네임스페이스 선언은 남긴다. 여는 태그와 닫는 태그의 이름이 맞지 않거나 끝까지 닫히지 않은 요소가 있으면 `MALFORMED`다. 공백은 XML에서 의미가 없어 패킷이 계속 올바르다. ISO-8859-1로 읽어 문자 위치가 곧 바이트 위치다.
7. PNG는 바뀐 청크의 CRC를 다시 계산한다. JPEG, HEIC, WebP는 길이가 같아 다른 구조를 고칠 필요가 없다.
   - **예외: PNG의 압축된 XMP(`iTXt` 압축 플래그 1).** 압축 본문은 같은 길이로 다시 압축할 수 없다. 본문을 풀어(사진 한 장의 압축 해제 합계 4MB 상한, 넘으면 `MALFORMED`) GPS를 덮고, GPS가 있었으면 그 청크만 압축 플래그 0인 `iTXt`로 다시 쓴다. 파일 길이가 달라지지만 PNG 청크는 절대 오프셋으로 서로를 가리키지 않아 다른 청크는 그대로다. GPS가 없으면 손대지 않는다.
8. 작업은 복사본에서 한다. 중간에 예외가 나면 복사본을 버리고 원본을 돌려준다.

**재인코딩하지 않는 이유**: 디코딩 후 다시 쓰면 화질이 떨어지고, Java 표준 ImageIO는 HEIC를 읽지 못하며, 회전(EXIF Orientation, HEIC `irot`)과 다른 메타데이터를 따로 옮겨야 한다. 제자리 수정은 GPS 구간 밖의 바이트를 하나도 바꾸지 않는다. metadata-extractor, Apache Commons Imaging은 읽기 중심이거나 HEIC 쓰기를 지원하지 않아 라이브러리를 더하지 않았다.

### 5.2 적용 지점

| 경로 | 이전 | 이후 |
| --- | --- | --- |
| 앨범 직접 업로드 마무리(`AlbumUploadSessionFacadeImpl`) | staging → 최종 키 `copyObject` | staging을 GET(`getObject`, 본문, ETag, 헤더) → 지움 → 지웠으면 같은 GET 응답의 헤더로 최종 키에 PUT(`putObject`), 없으면 그 ETag 조건으로 복사(`copyObjectIfMatch`, `x-amz-copy-source-if-match`) → staging 삭제 |
| 복약 인증, 프로필, 옛 앨범 multipart(`S3ServiceImpl.uploadFile`) | 받은 스트림 그대로 PUT | Content-Type이 `image/`로 시작하면 지운 바이트로 PUT |

- multipart 경로는 세 호출자가 모두 `S3ServiceImpl.uploadFile`을 지나므로 그 한 곳에 둔다. 영상 썸네일(FFmpeg가 만든 JPEG)도 지나가지만 GPS가 없어 그대로다.
- **복사는 검사한 본문과 같은 객체일 때만 한다.** 클라이언트에 준 staging PUT 주소는 1시간 유효해, 서버가 읽은 뒤 같은 키에 다른 사진을 다시 올릴 수 있다. 조건 없이 복사하면 검사하지 않은 사진의 좌표가 공개된다. ETag가 다르면 S3가 412로 거절하고 업로드는 실패로 끝나며 staging을 정리한다. 조건 없는 `copyObject`는 다른 호출자가 없어 지웠다.
- staging GET이 실패하면 지금 `copyObject` 실패와 같이 업로드 실패(`FILE_5000`)로 끝내고 staging을 정리한다. 위치를 지우지 못한 사진을 공개 경로에 복사해 두지 않는다.
- **메모리**: 10MB는 사진 **입력** 상한(`AlbumMediaPolicy.MAX_PHOTO_BYTES`, 세션 발급과 multipart 검증에서 건다)이고, 처리 중 메모리는 그 몇 배다. 입력 크기를 N이라 하면 앨범 마무리는 SDK가 받은 바이트(`ResponseBytes`)와 꺼낸 배열, 작업 복사본, PUT 요청 본문 복사로 대략 4N이다. multipart 경로는 `getBytes`, 작업 복사본, 요청 본문 복사로 대략 3N이다. 형식별로 더 든다. HEIF는 Exif·XMP 항목을 이어 붙인 배열(항목 합은 N 이하로 막고, 실제 아이폰 Exif 항목은 3KB 안팎)이, PNG 압축 XMP는 푼 본문(사진 한 장 합계 4MB 이하)과 다시 조립한 출력 버퍼와 반환 배열(각 N+4MB 안팎)이 더해진다. 그래서 사진 한 장의 최악은 PNG 압축 XMP로 약 6N+8MB(10MB 입력이면 70MB 안팎), 보통의 JPEG, HEIC는 약 4N(40MB 안팎)이다. 사진은 한 장씩 처리해 한 요청 안에서 겹치지 않고, 동시 요청 수만큼 곱해진다. 상한을 올리면 범위 GET으로 메타데이터 구간만 읽는 방식을 다시 검토한다(HEIC는 `meta` 상자가 앞에 오지만 Exif 데이터는 `mdat` 안 어디에나 있을 수 있어, 이번에는 단순성과 정확성을 우선했다).
- 지울 것이 없을 때 copy를 쓰므로 PNG, 대부분의 JPEG는 지금과 같은 전송 비용이다. 대신 판단을 위해 GET 한 번이 늘어난다.

### 5.3 기존 사진 일괄 처리

1. `prefix`를 허용 목록으로 검사한다. 영상 경로(`albums/videos/`)는 크기가 커서 받지 않는다.
2. `ListObjectsV2(prefix, startAfter, maxKeys=limit)`로 한 페이지를 읽는다. 키 기반 페이지라 중간에 멈춰도 `nextStartAfter`로 이어 부를 수 있다.
3. 객체마다: 10MB를 넘으면 `skippedTooLarge`. 아니면 GET → 지움 → 위치가 있으면 `withLocation`.
4. `apply=true`이고 위치가 있으면 같은 키에 덮어쓴다(`overwriteIfUnchanged`). 검사한 GET 응답의 Content-Type, Cache-Control, Content-Disposition, Content-Encoding, Content-Language, 사용자 메타데이터를 그대로 싣고 **같은 응답의 ETag를 `If-Match` 조건으로 PUT한다.** 본문과 헤더를 한 응답에서 가져와 둘이 어긋나지 않는다. **한계**: `If-Match`(ETag)는 본문 변경만 막는다. 같은 본문에서 Cache-Control 같은 헤더만 바뀌면 ETag가 같아 GET 당시 헤더로 덮어쓴다. 헤더 변경을 직렬화하는 장치는 두지 않았으므로 **일괄 실행 중에는 대상 경로 객체의 헤더를 바꾸지 않는다**(운영 절차). 지금 서버 코드에는 저장된 사진의 헤더만 바꾸는 경로가 없다. 그 사이 사용자가 사진을 지웠으면(PUT 404) 되살리지 않고, 바꿨으면(412) 새 사진을 옛 본문으로 덮지 않고 `failed`로 센다. 지금 SDK(2.21.29)의 `PutObjectRequest`에는 `ifMatch` 필드가 없어 서명되는 요청 헤더(`overrideConfiguration().putHeader`)로 넣는다. 실제 S3에 대한 412 동작은 개발 버킷에 쓰지 않기로 해 확인하지 않았다.
5. 객체 하나의 실패는 `failed`로 세고 다음 객체로 넘어간다.
6. `apply=true`면 페이지 결과를 감사 로그에 남긴다. 감사 저장이 실패해도 응답은 돌려주고 `auditLogged=false`와 WARN 로그(덮어쓴 키 목록)로 알린다.

**실행 절차(승인 뒤)**: ① `apply` 없이 `prefix=albums/photos/`를 `nextStartAfter`가 null이 될 때까지 불러 `withLocation` 합계를 본다. ② 같은 순서로 `apply=true`를 부른다. ③ `failed`가 있으면 그 페이지의 `startAfter`로 다시 부른다(이미 지운 사진은 `withLocation`에 다시 잡히지 않는다). ④ `medication-proof/`, `profile/`도 같다. 같은 키에 덮어쓰므로 DB의 주소는 바뀌지 않는다. 버킷 버전 관리가 켜져 있으면 이전 버전에 GPS가 남으므로 이전 버전 정리를 따로 확인한다(9절).

### 5.4 트랜잭션

DB 트랜잭션과 무관하다. 앨범 마무리는 기존 흐름(S3 작업 → `saveAlbum`) 그대로이고, 실패 시 보상 삭제도 그대로다. 감사 로그는 `AdminAuditLogService.log`(REQUIRES_NEW)를 쓴다.

## 6. 영상: 조사 결과와 후속 방안

아이폰 MOV/MP4에는 `moov/udta/©xyz`(ISO 6709 문자열)와 `moov/meta`의 `com.apple.quicktime.location.ISO6709` 키가 있을 수 있다. 현재 영상 처리(`AlbumVideoProcessingService` → `AlbumFileService.uploadAlbumVideoWithThumbnail`)는 원본을 거의 그대로 올린다.

| 영상 | 처리 | 위치 메타데이터 |
| --- | --- | --- |
| 500MB 이하, 60초 이하(대부분) | 원본 그대로 업로드 | 그대로 남는다(코드로 확인) |
| 60초 초과 | FFmpeg `-c copy -t 60` | FFmpeg는 기본으로 전역 메타데이터를 옮기므로 `©xyz`는 남을 가능성이 높다. 추정, 미확인 |
| 500MB 초과 | libx264 재인코딩 | 같은 이유로 남을 가능성이 높다. 추정, 미확인 |
| 썸네일 JPEG | FFmpeg 한 프레임 추출 | EXIF를 쓰지 않는다 |

그래서 이번 PR에서는 영상을 고치지 않는다. 후속 방안은 FFmpeg `-map_metadata -1 -c copy`로 재포장하는 것이다. 다만 `-map_metadata -1`은 회전 정보(트랙 `tkhd` 행렬, `rotate` 태그)와 생성 시각도 지울 수 있어 아이폰 세로 영상이 눕는지 실기기 표본으로 확인해야 하고, 2GB까지의 원본을 한 번 더 디스크에 쓰는 비용이 든다. 이를 확인한 뒤 별도 이슈로 다룬다.

## 7. 인수조건 (Acceptance Criteria)

- [x] JPEG(APP1 EXIF+GPS)에서 지우면 IFD0에 GPS 포인터가 없고 Orientation, 다른 IFD0 태그, 파일 길이, TIFF 블록 밖 바이트가 그대로다. (`PhotoLocationStripperTest`)
- [x] 리틀 엔디언 TIFF도 같다.
- [x] HEIC Exif 항목의 4바이트 오프셋 뒤가 `Exif\0\0`일 때와 TIFF 헤더가 바로 이어질 때(오프셋 0) 모두 GPS를 지우고, Exif 항목 앞 바이트는 바뀌지 않는다.
- [x] 하위 IFD가 상한보다 깊게 이어진 파일은 `MALFORMED`로 원본을 돌려주고, 정상 깊이는 지운다.
- [x] 겹침 검사 구간이 상한을 넘는 파일은 3초 안에 `MALFORMED`이고, 상한 안의 많은 구간(3,000개)은 지운다.
- [x] `idat`에 둔 Exif 항목(구성 방식 1)은 지우고, 오프셋 합이 넘치거나 `idat`을 벗어나면 `MALFORMED`다.
- [x] PNG `eXIf`의 GPS를 지우고 그 청크 CRC가 맞으며 이미지 데이터 청크는 그대로다.
- [x] PNG 압축 XMP(`iTXt`)의 GPS는 그 청크만 압축 없이 다시 써서 지우고, CRC와 이미지 데이터가 맞다.
- [x] HEIC Exif 항목이 여러 구간에 나뉘어 있어도 GPS를 지우고 길이와 이미지 데이터 위치가 그대로다.
- [x] WebP `EXIF` 청크의 GPS를 지운다.
- [x] XMP의 GPS 속성과 요소(접두사 없음, 밑줄 접두사 포함)를 같은 길이의 공백으로 덮고 다른 XMP 값, 네임스페이스 선언, 설명 본문과 CDATA 안의 글자는 남긴다.
- [x] GPS가 없는 사진, 손상된 EXIF(IFD 위치나 GPS 값 위치가 블록 밖, GPS 포인터가 IFD0를 가리킴, GPS 값이 Exif IFD 값과 겹침, GPS 포인터가 둘), 짝이 맞지 않는 XMP, 잘린 HEIC, 구간이 겹치는 HEIC, `iloc`가 없거나 구간 수가 손상된 HEIC, 겹친 구간으로 커지는 HEIC 항목, 압축 해제 합계가 상한을 넘는 PNG, 모르는 형식은 원본 배열을 그대로 돌려주고 입력을 바꾸지 않는다.
- [x] 앨범 마무리는 GPS가 있으면 지운 바이트를 같은 GET 응답의 헤더로 PUT하고 copy하지 않으며, 없으면 검사한 본문의 ETag 조건으로 copy한다. 조건부 복사가 거절되면 업로드가 실패하고 staging을 지운다. (`AlbumUploadSessionFacadeImplTest`)
- [x] multipart 사진 업로드는 지운 바이트를 저장하고, 사진이 아닌 파일은 그대로 저장한다. (`S3ServiceImplTest`)
- [x] 일괄 처리는 기본이 dry-run이고, `apply=true`일 때만 위치가 있는 사진을 검사한 본문의 ETag 조건으로 덮어쓰고 감사 로그를 남긴다. 허용하지 않는 prefix는 400이다. 긴 키도 이어 읽을 수 있고 감사 로그 상세는 500자를 넘지 않는다. 덮어쓴 뒤 감사 저장이 실패해도 결과를 돌려주고 `auditLogged=false`다. (`AdminPhotoLocationServiceTest`)
- [x] GET은 본문, ETag, 헤더를 함께 돌려주고, 덮어쓰기는 그 ETag의 `If-Match` 헤더와 그 헤더를 실어 PUT하며 412나 404면 쓰지 않은 것으로 돌려준다. (`S3DirectUploadServiceImplTest`)
- [x] 개발 서버 JPG 2장, PNG 2장(GPS 없음)은 `NO_LOCATION`이다(`MALFORMED` 아님).
- [x] 개발 서버 앨범의 HEIC 13장 전부(Exif 항목은 모두 거리 6 + `Exif\0\0`)가 `STRIPPED`다.
- [x] 개발 서버 아이폰 HEIC 3장을 로컬에서 함수에 넣어 GPS 포인터 제거, 길이 동일, EXIF Orientation과 다른 IFD0 태그 동일, 바뀐 바이트가 모두 Exif 항목 안임을 확인한다(독립 Python 해석기로 대조, macOS `sips`로 디코딩과 크기 확인). 좌표는 출력하지 않았고 파일은 확인 뒤 지웠다.
- [x] Swagger에 일괄 처리 API의 성공, 400 응답이 반영된다.
- [x] `./gradlew :backend:widyu-api:test`, `:backend:widyu-domain:test`가 통과한다.

## 8. 영향 범위 / 마이그레이션

- 스키마 변경 없음. `AdminAction` 값 추가만 있다.
- 앨범 사진 마무리마다 S3 GET이 하나 늘고, GPS가 있는 사진은 copy 대신 PUT이 된다(서버 → S3 업로드 최대 10MB).
- multipart 사진은 스트림 대신 메모리 바이트로 올린다(10MB 상한).
- 클라이언트 영향 없음. 주소, 응답 형식이 같다.
- 열린 PR #1187(LLD-0194, S3 서명 주소)과 코드 파일은 겹치지 않는다. 그 PR이 `medication-proof/`, `profile/`을 비공개로 돌려도 원본에 GPS가 남는 문제는 그대로라 이 변경과 독립이다.

### 8.1 알고 받아들인 한계

위협 모델은 **평범한 폰 사진(아이폰 카메라 HEIC, 안드로이드·아이폰 JPEG, 스크린샷 PNG)의 촬영 위치가 공개 주소로 새지 않는 것**과 **손상된 파일 때문에 업로드가 실패하거나 서버 예외가 나지 않는 것**이다. 일부러 조작한 파일에서 위치가 남더라도 드러나는 것은 올린 사람 자신의 위치라 위협 모델 밖으로 본다. 아래 경우는 알고 받아들였다(2026-11-30 Codex 6차 검수 지적 중 2건).

| 경우 | 동작 | 받아들인 이유 |
| --- | --- | --- |
| HEIC Exif 항목에 표준의 4바이트 오프셋 필드가 아예 없고 TIFF 헤더로 시작 | `MALFORMED`, 원본 저장(위치 남음) | ISO/IEC 23008-12가 오프셋 필드를 요구한다. 개발 서버 HEIC 13장 모두 표준 형식(거리 6 + `Exif\0\0`)이었고 13장 모두 `STRIPPED`였다 |
| HEIC Exif·XMP 구간이 이미지 항목 구간과 바이트를 공유 | 이미지 구간과 대조하지 않는다. Exif·XMP 구간끼리의 겹침만 막는다 | 폰 인코더는 메타데이터와 이미지 데이터를 따로 쓴다. 조작한 파일에서만 생긴다 |
| GPS IFD는 정상인데 Exif IFD나 IFD1 포인터가 TIFF 블록 밖 | GPS를 지우고 `STRIPPED` | 이미 손상된 부분은 건드리지 않아 파일이 더 나빠지지 않는다. 폰 카메라가 만들지 않는 구조다 |



- [ ] 기존 사진 일괄 처리 실행 시점과 담당자. (이슈의 「정책 확인 필요」)
- [ ] 버킷 버전 관리가 켜져 있으면 덮어쓰기 전 버전에 GPS가 남는다. 버전 관리 여부와 이전 버전 정리 방식은 운영 버킷 구축 때 확인한다(운영 서버 미구축).
- [ ] 영상 위치 메타데이터 제거(6절)를 별도 이슈로 열지.
- [ ] 일괄 처리의 `If-Match` 헤더 조건부 쓰기가 실제 S3에서 412로 거절되는지. 처음 실행할 때 테스트용 객체로 먼저 확인한다.

## 10. 참고

- [LLD-0021 앨범 presigned 업로드](LLD-0021-album-presigned-multipart-upload.md), [LLD-0150 서버 직접 업로드 사진 검증](LLD-0150-direct-image-upload-validation.md), [LLD-0057 관리자 접속기록](LLD-0057-admin-access-log.md)
- EXIF 2.32(CIPA DC-008) 4.6.3 GPS IFD, TIFF 6.0 2절 IFD 구조, ISO/IEC 23008-12(HEIF) `iinf`, `iloc`, Exif 항목, PNG 3rd Edition `eXIf`, WebP RIFF 컨테이너 사양
