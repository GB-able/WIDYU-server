package com.widyu.admin.dto.response;

import com.widyu.heart.dto.response.HeartRateStatusResponse;
import com.widyu.location.realtime.dto.LocationUpdateResponse;
import io.swagger.v3.oas.annotations.media.Schema;

/** 관리자가 보는 어르신 한 명의 지금 상태(LLD-0214). 위치, 심박은 보호자 API와 같은 응답 형식을 그대로 싣는다. */
public record AdminSeniorLiveStatusResponse(
        @Schema(description = "어르신 회원 ID", example = "12")
        Long memberId,
        @Schema(description = "마지막 위치와 신선도. 위치를 받은 적이 없으면 null")
        LocationUpdateResponse location,
        @Schema(description = "최근 30초 안에 잰 심박 판정. 없으면 UNKNOWN이고 heartRate, measuredAt은 null")
        HeartRateStatusResponse heartRate,
        @Schema(description = "워치 착용 여부. 최근 30초 안에 잰 심박이 있으면 true", example = "true")
        boolean isWearing
) {
    public static AdminSeniorLiveStatusResponse of(
            Long memberId, LocationUpdateResponse location, HeartRateStatusResponse heartRate) {
        return new AdminSeniorLiveStatusResponse(memberId, location, heartRate, heartRate.measuredAt() != null);
    }
}
