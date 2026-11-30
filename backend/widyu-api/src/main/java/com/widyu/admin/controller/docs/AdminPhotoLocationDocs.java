package com.widyu.admin.controller.docs;

import com.widyu.admin.dto.response.AdminPhotoLocationStripResponse;
import com.widyu.global.response.ApiResponseTemplate;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

@Tag(name = "Admin Photo Location", description = "저장된 사진의 촬영 위치 일괄 제거 (운영자)")
public interface AdminPhotoLocationDocs {

    @Operation(
            summary = "저장된 사진의 촬영 위치 제거",
            description = """
                    S3의 `prefix` 아래 사진을 키 사전순으로 최대 `limit`개 읽어 촬영 위치(EXIF GPS, XMP GPS)를 찾습니다.
                    **기본은 세기만 합니다(dry-run).** `apply=true`일 때만 위치를 지운 본문으로 같은 키에 덮어쓰고
                    감사 로그(`PHOTO_LOCATION_STRIP`)를 남깁니다. 감사 저장이 실패하면 `auditLogged=false`로 알리고
                    덮어쓴 키는 서버 WARN 로그에 남깁니다. 재인코딩하지 않아 화질, 회전, Content-Type 등 헤더는 그대로이고
                    파일 길이도 같습니다. 단 압축된 XMP에 위치가 있는 PNG는 그 청크를 압축 없는 iTXt로 다시 써서 길이가 달라질 수 있습니다.
                    덮어쓰기는 읽은 본문의 ETag 조건(If-Match)으로 해 그 사이 바뀌거나 지워진 사진은 건너뜁니다. 헤더만 바뀐 경우는
                    막지 못하므로 일괄 실행 중에는 해당 경로 객체의 Cache-Control 등 헤더를 바꾸지 않습니다.
                    다음 페이지는 응답의 `nextStartAfter`를 `startAfter`로 넘겨 부릅니다.
                    `prefix`는 `albums/photos/`, `medication-proof/`, `profile/` 중 하나로 시작해야 합니다.
                    """
    )
    @ApiResponse(responseCode = "200", description = "처리 성공. 객체별 실패는 failed로 셉니다.")
    @ApiResponse(responseCode = "400", description = "허용하지 않는 prefix이거나 limit 범위를 벗어났습니다.")
    ApiResponseTemplate<AdminPhotoLocationStripResponse> stripLocations(
            @Parameter(description = "읽을 경로. 예: albums/photos/, albums/photos/12/") String prefix,
            @Parameter(description = "이 키 다음부터 읽습니다. 처음이면 생략") String startAfter,
            @Min(value = 1, message = "limit는 1 이상 100 이하여야 합니다.")
            @Max(value = 100, message = "limit는 1 이상 100 이하여야 합니다.") int limit,
            @Parameter(description = "true일 때만 덮어씁니다") boolean apply);
}
