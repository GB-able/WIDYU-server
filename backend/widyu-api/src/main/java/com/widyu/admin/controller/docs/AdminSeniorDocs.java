package com.widyu.admin.controller.docs;

import com.widyu.admin.dto.response.AdminPageResponse;
import com.widyu.admin.dto.response.AdminSeniorLiveStatusResponse;
import com.widyu.admin.dto.response.AdminSeniorResponse;
import com.widyu.global.response.ApiResponseTemplate;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

@Tag(name = "Admin Senior", description = "어르신 목록과 지금 상태 조회 (관리자, 센터 목업 연동)")
public interface AdminSeniorDocs {

    @Operation(
            summary = "어르신 목록 조회",
            description = """
                    활성이고 탈퇴하지 않은 어르신을 최근 가입순으로 줍니다. 전화번호는 싣지 않습니다.
                    가족 관계와 상관없이 모든 어르신이 나옵니다.
                    """
    )
    @ApiResponse(responseCode = "200", description = "조회 성공")
    @ApiResponse(responseCode = "403", description = "관리자 토큰이 아닙니다.")
    ApiResponseTemplate<AdminPageResponse<AdminSeniorResponse>> getSeniors(
            // 오프셋(page × size)이 int를 넘으면 JPA가 500을 낸다. 상한을 두어 400으로 막는다.
            @Min(value = 0, message = "page는 0 이상 10000 이하여야 합니다.")
            @Max(value = 10000, message = "page는 0 이상 10000 이하여야 합니다.") int page,
            @Min(value = 1, message = "size는 1 이상 100 이하여야 합니다.")
            @Max(value = 100, message = "size는 1 이상 100 이하여야 합니다.") int size);

    @Operation(
            summary = "어르신 지금 상태 조회",
            description = """
                    마지막 위치(신선도 포함), 심박 판정과 BPM, 워치 착용 여부를 한 번에 줍니다.
                    - `location`: 보호자 위치 조회와 같은 형식입니다. 위치를 받은 적이 없으면 null입니다.
                      `ageSeconds`로 얼마나 오래된 위치인지 봅니다.
                    - `heartRate`: 최근 30초 안에 잰 값이 없으면 `UNKNOWN`이고 BPM은 null, `measuredAt`은 마지막 측정 시각입니다. 보호자 화면과 달리 10초 지연 없이 최신값입니다.
                    - `isWearing`: 최근 30초 안에 잰 심박이 있으면 true입니다(홈 카드와 같은 기준).
                    보호자 조회와 달리 어르신에게 위치 열람 통보를 보내지 않고 위치 열람 기록도 남기지 않습니다.
                    관리자 접속기록에는 남습니다.
                    """
    )
    @ApiResponse(responseCode = "200", description = "조회 성공")
    @ApiResponse(responseCode = "403", description = "관리자 토큰이 아닙니다.")
    @ApiResponse(responseCode = "404", description = "어르신이 아닌 회원이거나 없는 회원입니다.")
    ApiResponseTemplate<AdminSeniorLiveStatusResponse> getLiveStatus(
            @Parameter(description = "어르신 회원 ID") Long memberId);
}
