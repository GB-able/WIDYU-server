package com.widyu.admin.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

import com.widyu.admin.dto.response.AdminSeniorLiveStatusResponse;
import com.widyu.global.entity.Status;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.heart.HeartRateStatus;
import com.widyu.heart.application.HeartRateService;
import com.widyu.heart.dto.response.HeartRateStatusResponse;
import com.widyu.location.realtime.application.LocationQueryService;
import com.widyu.location.realtime.dto.LocationFreshness;
import com.widyu.location.realtime.dto.LocationSource;
import com.widyu.location.realtime.dto.LocationUpdateResponse;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.repository.MemberRepository;
import java.time.LocalDateTime;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
@DisplayName("관리자 어르신 지금 상태 조회")
class AdminSeniorFacadeTest {

    private static final Long SENIOR_ID = 12L;

    @Mock private MemberRepository memberRepository;
    @Mock private LocationQueryService locationQueryService;
    @Mock private HeartRateService heartRateService;
    @InjectMocks private AdminSeniorFacade adminSeniorFacade;

    @Test
    @DisplayName("최근 30초 안에 잰 심박이 있으면 착용 중으로 위치, BPM과 함께 반환한다")
    void 최근_심박이_있으면_착용_중으로_반환한다() {
        // given
        Member senior = activeSenior();
        given(memberRepository.findById(SENIOR_ID)).willReturn(Optional.of(senior));
        LocationUpdateResponse location = LocationUpdateResponse.of(SENIOR_ID, "김복순", null, 37.5, 127.0,
                null, null, null, LocationFreshness.unknown(LocationSource.STAY));
        given(locationQueryService.findLastLocationForAdmin(senior)).willReturn(Optional.of(location));
        given(heartRateService.getHeartRateStatus(SENIOR_ID)).willReturn(
                HeartRateStatusResponse.of(SENIOR_ID, HeartRateStatus.NORMAL, 72, LocalDateTime.now()));

        // when
        AdminSeniorLiveStatusResponse response = adminSeniorFacade.getLiveStatus(SENIOR_ID);

        // then
        assertThat(response.isWearing()).isTrue();
        assertThat(response.heartRate().heartRate()).isEqualTo(72);
        assertThat(response.location().latitude()).isEqualTo(37.5);
    }

    @Test
    @DisplayName("위치와 최근 심박이 없으면 위치는 null, 미착용으로 반환한다")
    void 위치와_최근_심박이_없으면_위치_null_미착용으로_반환한다() {
        // given
        Member senior = activeSenior();
        given(memberRepository.findById(SENIOR_ID)).willReturn(Optional.of(senior));
        given(locationQueryService.findLastLocationForAdmin(senior)).willReturn(Optional.empty());
        given(heartRateService.getHeartRateStatus(SENIOR_ID)).willReturn(HeartRateStatusResponse.unknown(SENIOR_ID));

        // when
        AdminSeniorLiveStatusResponse response = adminSeniorFacade.getLiveStatus(SENIOR_ID);

        // then
        assertThat(response.location()).isNull();
        assertThat(response.isWearing()).isFalse();
        assertThat(response.heartRate().heartRate()).isNull();
    }

    @Test
    @DisplayName("마지막 심박이 30초보다 오래됐으면 측정 시각이 있어도 미착용으로 반환한다")
    void 마지막_심박이_30초보다_오래됐으면_미착용으로_반환한다() {
        // given
        Member senior = activeSenior();
        LocalDateTime lastMeasuredAt = LocalDateTime.now().minusMinutes(5);
        given(memberRepository.findById(SENIOR_ID)).willReturn(Optional.of(senior));
        given(locationQueryService.findLastLocationForAdmin(senior)).willReturn(Optional.empty());
        given(heartRateService.getHeartRateStatus(SENIOR_ID))
                .willReturn(HeartRateStatusResponse.unknownSince(SENIOR_ID, lastMeasuredAt));

        // when
        AdminSeniorLiveStatusResponse response = adminSeniorFacade.getLiveStatus(SENIOR_ID);

        // then
        assertThat(response.isWearing()).isFalse();
        assertThat(response.heartRate().measuredAt()).isEqualTo(lastMeasuredAt);
    }

    @Test
    @DisplayName("탈퇴한 어르신의 상태를 조회하면 위치, 심박을 읽지 않고 NOT_FOUND 예외가 발생한다")
    void 탈퇴한_어르신의_상태를_조회하면_예외가_발생한다() {
        // given
        Member withdrawn = activeSenior();
        withdrawn.markWithdrawn(LocalDateTime.now());
        given(memberRepository.findById(SENIOR_ID)).willReturn(Optional.of(withdrawn));

        // when & then
        assertThatThrownBy(() -> adminSeniorFacade.getLiveStatus(SENIOR_ID))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.NOT_FOUND);
        then(locationQueryService).shouldHaveNoInteractions();
        then(heartRateService).shouldHaveNoInteractions();
    }

    private Member activeSenior() {
        Member member = Member.createMember(MemberType.SENIOR, "김복순", "01000000000");
        ReflectionTestUtils.setField(member, "id", SENIOR_ID);
        ReflectionTestUtils.setField(member, "status", Status.ACTIVE);
        return member;
    }
}
