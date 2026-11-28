package com.widyu.location.realtime.application;

import static org.mockito.BDDMockito.given;

import com.widyu.global.entity.Status;
import com.widyu.location.parentlocation.repository.ParentLocationRepository;
import com.widyu.location.stay.application.SeniorStayStateService;
import com.widyu.member.Family;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.SeniorProfile;
import com.widyu.member.repository.SeniorProfileRepository;
import com.widyu.parentlocation.LocationType;
import com.widyu.parentlocation.ParentLocation;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

/** 이탈 확정 지연 단위 테스트(LLD-0192)용 조립. 집 안심구역 하나를 등록한 시니어와 판정 서비스를 만든다. */
final class SafeZoneExitConfirmFixture {

    static final long MEMBER_ID = 1L;
    static final double HOME_LAT = 37.5665;
    static final double HOME_LNG = 126.9780;

    private SafeZoneExitConfirmFixture() {
    }

    /**
     * 집 안심구역 하나를 가진 시니어를 저장소 대역에 심고, 이탈 확정 시간이 {@code exitConfirmSec}초인 판정 서비스를 만든다.
     * 알림 판정은 실제 {@link SafeZoneAlertService}가 하고 이벤트는 {@code eventPublisher}로 나간다.
     */
    static LocationJudgeService judgeWithHome(SeniorProfileRepository seniorProfileRepository,
                                              ParentLocationRepository parentLocationRepository,
                                              SeniorStayStateService stayStateService,
                                              ApplicationEventPublisher eventPublisher, long exitConfirmSec) {
        Member member = Member.createMember(MemberType.SENIOR, "부모님", "01011112222");
        ReflectionTestUtils.setField(member, "id", MEMBER_ID);
        SeniorProfile profile = SeniorProfile.createSeniorProfile(
                member, Family.createFamily("ABC123"), "서울시", "INV1234", LocalDate.of(1950, 1, 1));
        ReflectionTestUtils.setField(member, "seniorProfile", profile);
        given(seniorProfileRepository.findByMemberId(MEMBER_ID)).willReturn(Optional.of(profile));
        given(parentLocationRepository.findAllByMember(member)).willReturn(List.of(ParentLocation.builder()
                .member(member).locationType(LocationType.HOME).placeAddress("서울")
                .latitude(HOME_LAT).longitude(HOME_LNG).name("집").status(Status.ACTIVE).build()));
        LocationJudgeService judgeService = new LocationJudgeService(seniorProfileRepository,
                parentLocationRepository, stayStateService, new SafeZoneAlertService(eventPublisher));
        ReflectionTestUtils.setField(judgeService, "exitConfirmSec", exitConfirmSec);
        return judgeService;
    }
}
