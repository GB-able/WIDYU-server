package com.widyu.location.access.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;

import com.widyu.location.access.LocationAccessLog;
import com.widyu.location.access.LocationAccessPath;
import com.widyu.location.access.dto.response.LocationAccessLogResponse;
import com.widyu.location.access.repository.LocationAccessLogRepository;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import java.lang.reflect.RecordComponent;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
@DisplayName("LocationAccessLogService 위치 열람 기록 단위 테스트")
class LocationAccessLogServiceTest {

    private static final Long VIEWER_ID = 55L;
    private static final Long SENIOR_ID = 7L;

    @Mock private LocationAccessLogRepository locationAccessLogRepository;
    @Mock private com.widyu.member.repository.MemberRepository memberRepository;

    private LocationAccessLogService locationAccessLogService;

    @BeforeEach
    void setUp() {
        locationAccessLogService = new LocationAccessLogService(
                locationAccessLogRepository,
                memberRepository);
    }

    @Test
    @DisplayName("시니어가 자기 위치를 조회하면 기록을 남기지 않는다")
    void 본인_조회는_기록하지_않는다() {
        // given & when
        locationAccessLogService.record(SENIOR_ID, SENIOR_ID, LocationAccessPath.REST_LAST);

        // then
        then(locationAccessLogRepository).should(never()).save(any(LocationAccessLog.class));
    }

    @Test
    @DisplayName("어르신이 이미 탈퇴했으면 보호자 조회를 기록하지 않는다")
    void 탈퇴한_어르신이면_기록하지_않는다() {
        // given
        Member withdrawn = senior();
        withdrawn.markWithdrawn(LocalDateTime.now());
        given(memberRepository.findByIdForShare(SENIOR_ID)).willReturn(Optional.of(withdrawn));

        // when
        locationAccessLogService.record(VIEWER_ID, SENIOR_ID, LocationAccessPath.REST_LAST);

        // then
        then(locationAccessLogRepository).should(never()).save(any(LocationAccessLog.class));
    }

    @Test
    @DisplayName("관리자가 정지만 한 어르신을 보호자가 조회하면 열람 기록을 남긴다")
    void 정지된_어르신을_조회하면_기록을_남긴다() {
        // given
        Member suspended = senior();
        suspended.withdraw();
        given(memberRepository.findByIdForShare(SENIOR_ID)).willReturn(Optional.of(suspended));
        given(locationAccessLogRepository.save(any(LocationAccessLog.class)))
                .willAnswer(invocation -> invocation.getArgument(0));

        // when
        locationAccessLogService.record(VIEWER_ID, SENIOR_ID, LocationAccessPath.HOME_OUTING);

        // then
        assertThat(savedLog().getSeniorMemberId()).isEqualTo(SENIOR_ID);
    }

    @ParameterizedTest
    @EnumSource(LocationAccessPath.class)
    @DisplayName("보호자가 어느 경로로 위치를 봐도 기록만 남기고 통보 시각은 비워 둔다")
    void 모든_경로의_열람은_기록만_남기고_알리지_않는다(LocationAccessPath path) {
        // given
        givenSaveReturnsArgument();

        // when
        locationAccessLogService.record(VIEWER_ID, SENIOR_ID, path);

        // then
        LocationAccessLog saved = savedLog();
        assertThat(saved.getViewerMemberId()).isEqualTo(VIEWER_ID);
        assertThat(saved.getSeniorMemberId()).isEqualTo(SENIOR_ID);
        assertThat(saved.getPath()).isEqualTo(path);
        assertThat(saved.getNotifiedAt()).isNull();
    }

    @Test
    @DisplayName("기간을 주지 않고 조회하면 요청한 본인의 최근 30일 기록을 최근순으로 돌려준다")
    void 기간을_주지_않으면_최근_30일을_최근순으로_돌려준다() {
        // given
        LocationAccessLog accessLog = accessLog(LocationAccessPath.HOME_OUTING);
        given(locationAccessLogRepository.findBySeniorMemberIdAndAccessedAtBetween(
                eq(SENIOR_ID), any(LocalDateTime.class), any(LocalDateTime.class), any(Pageable.class)))
                .willReturn(new PageImpl<>(List.of(accessLog)));
        given(memberRepository.findAllById(List.of(VIEWER_ID))).willReturn(List.of(guardian()));

        // when
        Page<LocationAccessLogResponse> result =
                locationAccessLogService.myLogs(SENIOR_ID, null, null, 0, 30);

        // then
        ArgumentCaptor<LocalDateTime> from = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        then(locationAccessLogRepository).should().findBySeniorMemberIdAndAccessedAtBetween(
                eq(SENIOR_ID), from.capture(), any(LocalDateTime.class), pageable.capture());
        assertThat(from.getValue()).isBefore(LocalDateTime.now().minusDays(29));
        assertThat(pageable.getValue()).isEqualTo(
                PageRequest.of(0, 30, org.springframework.data.domain.Sort.by("accessedAt").descending()));
        assertThat(result.getContent()).singleElement()
                .satisfies(response -> {
                    assertThat(response.viewerMemberId()).isEqualTo(VIEWER_ID);
                    assertThat(response.viewerName()).isEqualTo("김보호");
                    assertThat(response.path()).isEqualTo(LocationAccessPath.HOME_OUTING);
                });
    }

    @Test
    @DisplayName("다른 회원의 기록을 섞어 달라고 할 입구가 없어 조회 대상은 언제나 요청한 본인이다")
    void 조회_대상은_언제나_요청한_본인이다() {
        // given
        given(locationAccessLogRepository.findBySeniorMemberIdAndAccessedAtBetween(
                eq(SENIOR_ID), any(LocalDateTime.class), any(LocalDateTime.class), any(Pageable.class)))
                .willReturn(new PageImpl<>(List.of()));

        // when
        Page<LocationAccessLogResponse> result =
                locationAccessLogService.myLogs(SENIOR_ID, null, null, 0, 30);

        // then
        assertThat(result.getContent()).isEmpty();
        then(locationAccessLogRepository).should().findBySeniorMemberIdAndAccessedAtBetween(
                eq(SENIOR_ID), any(LocalDateTime.class), any(LocalDateTime.class), any(Pageable.class));
        then(memberRepository).should(never()).findAllById(any());
    }

    @Test
    @DisplayName("열람 기록 응답을 만들면 좌표에 해당하는 필드가 하나도 없다")
    void 응답에_좌표가_없다() {
        // given
        List<String> fieldNames = Arrays.stream(LocationAccessLogResponse.class.getRecordComponents())
                .map(RecordComponent::getName)
                .toList();

        // when & then
        assertThat(fieldNames).containsExactly(
                "id", "viewerMemberId", "viewerName", "path", "accessedAt", "notifiedAt");
        assertThat(fieldNames).noneMatch(name ->
                name.toLowerCase().contains("lat") || name.toLowerCase().contains("lon"));
    }

    private void givenSaveReturnsArgument() {
        given(memberRepository.findByIdForShare(SENIOR_ID)).willReturn(Optional.of(senior()));
        given(locationAccessLogRepository.save(any(LocationAccessLog.class)))
                .willAnswer(invocation -> invocation.getArgument(0));
    }

    private LocationAccessLog savedLog() {
        ArgumentCaptor<LocationAccessLog> saved = ArgumentCaptor.forClass(LocationAccessLog.class);
        then(locationAccessLogRepository).should().save(saved.capture());
        return saved.getValue();
    }

    private LocationAccessLog accessLog(LocationAccessPath path) {
        LocationAccessLog accessLog =
                LocationAccessLog.of(VIEWER_ID, SENIOR_ID, path, LocalDateTime.now());
        ReflectionTestUtils.setField(accessLog, "id", 912L);
        return accessLog;
    }

    private Member senior() {
        Member member = Member.createMember(MemberType.SENIOR, "부모님", "01033334444");
        ReflectionTestUtils.setField(member, "id", SENIOR_ID);
        return member;
    }

    private Member guardian() {
        Member member = Member.createMember(MemberType.GUARDIAN, "김보호", "01011112222");
        ReflectionTestUtils.setField(member, "id", VIEWER_ID);
        return member;
    }
}
