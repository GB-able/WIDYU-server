package com.widyu.location.realtime.application;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;

import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.websocket.WebSocketWorkDispatcher;
import com.widyu.heart.application.Stage0SampleBuffer;
import com.widyu.location.realtime.application.MemberLocationMailbox.Job;
import com.widyu.location.realtime.application.MemberLocationMailbox.Outcome;
import com.widyu.location.realtime.dto.LocationAckResponse;
import com.widyu.location.realtime.dto.LocationAckResult;
import com.widyu.location.realtime.dto.LocationFreshness;
import com.widyu.location.realtime.dto.LocationSource;
import com.widyu.location.realtime.dto.LocationUpdateResponse;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.security.Principal;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * 위치 수신에서 ver3로 보낼 시각, 속도, 정확도를 버퍼에 넘기는 자리(LLD-0220 4.5, 5.1). 시니어 확인을 통과해 APPLIED나
 * SKIPPED로 끝난 v2 위치만 넘긴다. 우편함이 실행 없이 SKIPPED로 끝내는 밀린 위치도 넘긴다.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("위치 수신의 ver3 버퍼 훅 단위 테스트")
class LocationIngestStage0Test {

    private static final Long MEMBER_ID = 7L;
    /** 15분 넘게 지난 시각. 실시간 반영 없이 SKIPPED가 되고 시니어 확인(requireSenior)을 거친다. */
    private static final long OLD_TS_MS = 1_796_000_000_000L;
    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

    @Mock private Stage0SampleBuffer stage0SampleBuffer;
    @Mock private LocationJudgeService judgeService;
    @Mock private MemberLocationSequencer sequencer;
    @Mock private LocationProjectionService projectionService;
    @Mock private MemberLocationMailbox mailbox;
    @Mock private WebSocketWorkDispatcher workDispatcher;
    @Mock private Principal user;

    @Test
    @DisplayName("시니어 위치가 실시간에 반영되면 좌표 없이 시각, 속도, 정확도만 ver3 버퍼에 넘긴다")
    void 시니어_위치가_반영되면_시각_속도_정확도만_넘긴다() {
        // given
        long tsMs = System.currentTimeMillis() - 1_000L;
        LocationIngestService service = service();
        given(sequencer.run(eq(MEMBER_ID), anyLong(), any(), any()))
                .willAnswer(invocation -> ((Supplier<?>) invocation.getArgument(2)).get());
        given(judgeService.judge(any(), anyLong())).willReturn(LocationUpdateResponse.of(MEMBER_ID, "시니어", null,
                37.5, 127.0, null, null, null,
                LocationFreshness.of(tsMs, tsMs, LocationSource.LATEST, System.currentTimeMillis())));

        // when
        LocationAckResponse ack = service.receive(payload(tsMs, false, "move"), MEMBER_ID);

        // then
        assertThat(ack.result()).isEqualTo(LocationAckResult.APPLIED);
        then(stage0SampleBuffer).should().addLocation(MEMBER_ID, tsMs, 1.2, 8.0);
    }

    @Test
    @DisplayName("시니어 위치가 생략(SKIPPED)으로 끝나도 ver3 버퍼에 넘긴다")
    void 시니어_위치가_생략으로_끝나도_넘긴다() {
        // when
        LocationAckResponse ack = service().receive(payload(OLD_TS_MS, false, "move"), MEMBER_ID);

        // then
        assertThat(ack.result()).isEqualTo(LocationAckResult.SKIPPED);
        then(judgeService).should().requireSenior(MEMBER_ID);
        then(stage0SampleBuffer).should().addLocation(MEMBER_ID, OLD_TS_MS, 1.2, 8.0);
    }

    @Test
    @DisplayName("시니어가 아닌 회원이 본인 ID로 보낸 위치는 REJECTED이고 ver3 버퍼에 넘기지 않는다")
    void 시니어가_아닌_회원의_위치는_넘기지_않는다() {
        // given: 보호자는 시니어 프로필이 없다
        willThrow(new BusinessException(ErrorCode.BAD_REQUEST, "존재하지 않는 시니어입니다."))
                .given(judgeService).requireSenior(MEMBER_ID);

        // when
        LocationAckResponse ack = service().receive(payload(OLD_TS_MS, false, "move"), MEMBER_ID);

        // then
        assertThat(ack.result()).isEqualTo(LocationAckResult.REJECTED);
        then(stage0SampleBuffer).should(never()).addLocation(any(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("입력 오류로 거절한 위치, 모의 위치, 구형 위치는 ver3 버퍼에 넘기지 않는다")
    void 거절한_위치_모의_위치_구형_위치는_넘기지_않는다() {
        // given
        LocationIngestService service = service();
        byte[] legacy = """
                {"memberId":7,"latitude":37.5,"longitude":127.0,"timestamp":1796000000000}""".getBytes(UTF_8);
        given(sequencer.run(eq(MEMBER_ID), any(), any(), any()))
                .willAnswer(invocation -> ((Supplier<?>) invocation.getArgument(3)).get());

        // when
        LocationAckResponse rejected = service.receive(payload(OLD_TS_MS, false, "walk"), MEMBER_ID);
        LocationAckResponse mock = service.receive(payload(OLD_TS_MS, true, "move"), MEMBER_ID);
        service.receive(legacy, MEMBER_ID);

        // then
        assertThat(rejected.result()).isEqualTo(LocationAckResult.REJECTED);
        assertThat(mock.result()).isEqualTo(LocationAckResult.SKIPPED);
        then(stage0SampleBuffer).should(never()).addLocation(any(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("우편함이 실행 없이 생략으로 끝낸 밀린 위치는 넘기고 거절로 끝낸 위치는 넘기지 않는다")
    void 우편함이_생략으로_끝낸_밀린_위치는_넘기고_거절은_넘기지_않는다() {
        // given
        LocationIngestService service = service();
        given(user.getName()).willReturn("7");
        service.submit(payload(OLD_TS_MS, false, "move"), MEMBER_ID, user, "session-1");
        service.submit(payload(OLD_TS_MS + 1_000L, false, "move"), MEMBER_ID, user, "session-1");
        ArgumentCaptor<Job> jobs = ArgumentCaptor.forClass(Job.class);
        then(mailbox).should(org.mockito.Mockito.times(2)).submit(eq(MEMBER_ID), jobs.capture());

        // when: 같은 회원의 더 늦은 위치가 끝난 결과로 밀린 위치를 정리한다
        jobs.getAllValues().get(0).settledBy(Outcome.SKIPPED);
        jobs.getAllValues().get(1).settledBy(Outcome.REJECTED);

        // then
        then(stage0SampleBuffer).should().addLocation(MEMBER_ID, OLD_TS_MS, 1.2, 8.0);
        then(stage0SampleBuffer).should(never()).addLocation(MEMBER_ID, OLD_TS_MS + 1_000L, 1.2, 8.0);
    }

    private LocationIngestService service() {
        return new LocationIngestService(VALIDATOR, sequencer, judgeService, projectionService, mailbox,
                workDispatcher, stage0SampleBuffer);
    }

    private static byte[] payload(long tsMs, boolean mock, String reason) {
        return """
                {"v":2,"memberId":7,"device_id":"ph-1","session_id":"s-1","seq":1,
                 "lat":37.5,"lon":127.0,"ts_ms":%d,"is_mock":%s,"speed_mps":1.2,"accuracy_m":8.0,"reason":"%s"}"""
                .formatted(tsMs, mock, reason).getBytes(UTF_8);
    }
}
