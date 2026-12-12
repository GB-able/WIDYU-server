package com.widyu.location.realtime.application;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;

import com.widyu.heart.application.Stage0SampleBuffer;
import com.widyu.location.realtime.dto.LocationAckResult;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** 위치 수신에서 ver3로 보낼 시각, 속도, 정확도를 버퍼에 넘기는 자리(LLD-0220 4.5, 5.1). */
@ExtendWith(MockitoExtension.class)
@DisplayName("위치 수신의 ver3 버퍼 훅 단위 테스트")
class LocationIngestStage0Test {

    private static final Long MEMBER_ID = 7L;
    private static final long TS_MS = 1_796_000_000_000L;
    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

    @Mock private Stage0SampleBuffer stage0SampleBuffer;

    @Test
    @DisplayName("입력 검증을 통과한 v2 위치는 좌표 없이 시각, 속도, 정확도만 ver3 버퍼에 넘긴다")
    void 입력_검증을_통과한_v2_위치는_시각_속도_정확도만_넘긴다() {
        // given
        byte[] payload = payload("\"is_mock\":false,\"speed_mps\":1.2,\"accuracy_m\":8.0,\"reason\":\"move\"");

        // when
        LocationIngestService.Prepared prepared = service().prepare(payload, MEMBER_ID);

        // then
        assertThat(prepared.rejection()).isNull();
        then(stage0SampleBuffer).should().addLocation(MEMBER_ID, TS_MS, 1.2, 8.0);
    }

    @Test
    @DisplayName("입력 오류로 거절한 위치, 모의 위치, 구형 위치는 ver3 버퍼에 넘기지 않는다")
    void 거절한_위치_모의_위치_구형_위치는_넘기지_않는다() {
        // given
        byte[] rejected = payload("\"is_mock\":false,\"speed_mps\":1.2,\"accuracy_m\":8.0,\"reason\":\"walk\"");
        byte[] mock = payload("\"is_mock\":true,\"speed_mps\":1.2,\"accuracy_m\":8.0,\"reason\":\"move\"");
        byte[] legacy = """
                {"memberId":7,"latitude":37.5,"longitude":127.0,"timestamp":1796000000000}""".getBytes(UTF_8);

        // when
        LocationIngestService.Prepared rejectedPrepared = service().prepare(rejected, MEMBER_ID);
        service().prepare(mock, MEMBER_ID);
        service().prepare(legacy, MEMBER_ID);

        // then
        assertThat(rejectedPrepared.rejection().result()).isEqualTo(LocationAckResult.REJECTED);
        then(stage0SampleBuffer).should(never()).addLocation(any(), anyLong(), any(), any());
    }

    private LocationIngestService service() {
        return new LocationIngestService(VALIDATOR, null, null, null, null, null, stage0SampleBuffer);
    }

    private static byte[] payload(String tail) {
        return """
                {"v":2,"memberId":7,"device_id":"ph-1","session_id":"s-1","seq":1,
                 "lat":37.5,"lon":127.0,"ts_ms":%d,%s}""".formatted(TS_MS, tail).getBytes(UTF_8);
    }
}
