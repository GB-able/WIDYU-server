package com.widyu.heart.controller.docs;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;

@Tag(name = "Admin Stage0 Record", description = "새 심박 판정 서버(ver3) 판정 기록 내려받기 API (운영자)")
public interface AdminStage0RecordDocs {

    @Operation(
            summary = "ver3 판정 기록 내려받기",
            description = """
                    새 심박 판정 서버(ver3)가 남긴 판정 기록 CSV를 zip 하나로 내려받습니다. 처음부터 지금까지의
                    모든 회원 기록이 담기며, 기간과 회원으로 거르지 않습니다.

                    - 담기는 파일: ver3 기록 폴더에 있는 CSV 전부. `alerts.csv`, `suppressed.csv`, `state_daily.csv`,
                      `baseline_updates.csv`, `server_events.csv`와 열이 바뀔 때 옮겨 둔 `<이름>.cols-<시각>.csv`
                    - 한 번도 쓰지 않은 파일은 없습니다. 알림이 없었다면 `alerts.csv`가 없습니다
                    - 열 이름과 뜻은 ver3(AI 저장소)가 정하며 서버는 내용을 바꾸지 않습니다
                    - 판정 상태 파일과 가명 처리한 기록은 담기지 않습니다

                    회원 번호와 알림 시각이 들어 있어 **개인정보로 다뤄야 합니다.** 관리자 접속기록에 관리자가 남습니다.
                    """
    )
    @ApiResponse(responseCode = "200", description = "CSV zip (`application/zip`)")
    @ApiResponse(
            responseCode = "404",
            description = "기록 파일이 하나도 없음(ver3가 없는 서버 포함)",
            content = @Content(examples = @ExampleObject(value = """
                    {"code": "SRV_4040", "message": "내려받을 ver3 판정 기록이 없습니다.", "data": null}
                    """))
    )
    ResponseEntity<byte[]> download();
}
