package com.widyu.location.realtime.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 위치 갱신 페이로드(LLD-0048 3절). v2는 부록 B의 snake_case 필드를 함께 싣고,
 * 기존 앱은 {@code memberId·latitude·longitude·timestamp} 4필드만 보낸다(하위 호환).
 *
 * <p>좌표는 {@code lat}/{@code lon}이 오면 그것을, 없으면 {@code latitude}/{@code longitude}를 쓴다.
 * 좌표 필수 검사는 이 결정 뒤에 해야 하므로 Bean Validation이 아니라 서비스가 한다.
 */
public record LocationUpdateRequest(
    @NotNull(message = "멤버 ID는 필수입니다")
    Long memberId,

    Double latitude,

    Double longitude,

    Long timestamp,  // 클라이언트에서 측정한 시각 (optional)

    @JsonProperty("v") Integer v,

    // 위치 원본(location_fix)과 체류 상태 행(senior_stay_state.changed_by_*)의 VARCHAR(64)에 맞춘다(LLD-0048, LLD-0218).
    // 넘으면 판정 커밋이 실패하고 재전송해도 같으므로 입력 오류로 거절한다.
    @Size(max = 64) @JsonProperty("device_id") String deviceId,

    @Size(max = 64) @JsonProperty("session_id") String sessionId,

    @JsonProperty("seq") Long seq,

    @JsonProperty("study_id") String studyId,

    @JsonProperty("participation_id") String participationId,

    @JsonProperty("run_id") String runId,

    @JsonProperty("lat") Double lat,

    @JsonProperty("lon") Double lon,

    @JsonProperty("accuracy_m") Double accuracyM,

    @JsonProperty("speed_mps") Double speedMps,

    @JsonProperty("speed_accuracy_mps") Double speedAccuracyMps,

    @JsonProperty("heading_deg") Double headingDeg,

    @JsonProperty("altitude_m") Double altitudeM,

    @JsonProperty("provider") String provider,

    @JsonProperty("is_mock") Boolean isMock,

    @JsonProperty("ts_ms") Long tsMs,

    @JsonProperty("reason") String reason
) {

    public static LocationUpdateRequest of(Long memberId, Double latitude, Double longitude, Long timestamp) {
        return new LocationUpdateRequest(
                memberId, latitude, longitude, timestamp,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null);
    }

    public Double resolvedLatitude() {
        if (lat != null) {
            return lat;
        }
        return latitude;
    }

    public Double resolvedLongitude() {
        if (lon != null) {
            return lon;
        }
        return longitude;
    }

    /** v2를 선언했는가. 선언했으면 v2 필수 필드를 검증하고 실시간 처리 결과로 ACK한다(LLD-0143). */
    public boolean isV2() {
        return v != null && v == 2;
    }
}
