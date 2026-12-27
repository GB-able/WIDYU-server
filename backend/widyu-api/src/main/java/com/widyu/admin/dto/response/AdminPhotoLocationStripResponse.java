package com.widyu.admin.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "저장된 사진의 촬영 위치 일괄 제거 결과. 좌표와 파일 내용은 담지 않는다.")
public record AdminPhotoLocationStripResponse(
        @Schema(description = "true면 실제로 덮어썼고, false면 세기만 했다(dry-run)")
        boolean applied,
        @Schema(description = "이번 페이지에서 읽은 객체 수")
        int scanned,
        @Schema(description = "사진 크기 상한(10MB)을 넘어 읽지 않은 객체 수")
        int skippedTooLarge,
        @Schema(description = "촬영 위치(EXIF GPS 또는 XMP GPS)가 있던 사진 수")
        int withLocation,
        @Schema(description = "위치를 지운 본문으로 덮어쓴 수. dry-run이면 0")
        int overwritten,
        @Schema(description = "읽기, 쓰기에 실패했거나 처리 중 객체가 바뀌어 건너뛴 수. 같은 범위로 다시 부르면 된다")
        int failed,
        @Schema(description = "구조를 해석하지 못해 그대로 둔 사진 수")
        int malformed,
        @Schema(description = "다음 호출의 startAfter. 더 읽을 객체가 없으면 null", nullable = true)
        String nextStartAfter,
        @Schema(description = "apply=true 페이지의 감사 로그를 남겼으면 true. 덮어쓴 뒤 감사 저장이 실패했으면 false이고 "
                + "덮어쓴 키는 서버 WARN 로그에 남는다. dry-run은 기록하지 않아 false")
        boolean auditLogged
) {

    public static AdminPhotoLocationStripResponse of(boolean applied, int scanned, int skippedTooLarge,
                                                     int withLocation, int overwritten, int failed,
                                                     int malformed, String nextStartAfter, boolean auditLogged) {
        return new AdminPhotoLocationStripResponse(applied, scanned, skippedTooLarge, withLocation,
                overwritten, failed, malformed, nextStartAfter, auditLogged);
    }
}
