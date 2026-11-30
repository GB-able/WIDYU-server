package com.widyu.goal.home.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.widyu.global.entity.Status;
import com.widyu.global.infrastructure.s3.S3ReadUrlSignerFixture;
import com.widyu.global.util.MemberUtil;
import com.widyu.goal.DailyGoalStatus;
import com.widyu.goal.healthschedule.HealthScheduleFixture;
import com.widyu.goal.healthschedule.dto.response.TodayHealthScheduleItem;
import com.widyu.goal.healthschedule.repository.HealthScheduleRepository;
import com.widyu.goal.home.dto.response.GuardianGoalHomeResponse;
import com.widyu.goal.home.dto.response.GuardianGoalStatsResponse;
import com.widyu.goal.home.dto.response.SeniorGoalHomeResponse;
import com.widyu.goal.home.dto.response.SeniorWeeklyGoalStatusResponse;
import com.widyu.goal.medicineschedule.application.TodayMedication;
import com.widyu.goal.medicineschedule.application.TodayMedicationQuery;
import com.widyu.goal.medicineschedule.repository.MedicationProofRepository;
import com.widyu.goal.medicineschedule.repository.MedicineScheduleRepository;
import com.widyu.goal.walk.repository.WalkRepository;
import com.widyu.healthschedule.ProgressStatus;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.repository.FamilyMembershipRepository;
import com.widyu.member.repository.MemberRepository;
import com.widyu.member.repository.SeniorProfileRepository;
import com.widyu.medicine.MedicationProof;
import com.widyu.medicine.Medicine;
import com.widyu.medicine.MedicineCategory;
import com.widyu.medicine.MedicineSchedule;
import com.widyu.medicine.MedicineScheduleDetail;
import com.widyu.member.SeniorProfile;
import com.widyu.walk.Walk;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
@DisplayName("GoalHomeService 주간 통계 단위 테스트")
class GoalHomeServiceTest {

    @Mock private FamilyMembershipRepository familyMembershipRepository;
    @Mock private SeniorProfileRepository seniorProfileRepository;
    @Mock private MedicineScheduleRepository medicineScheduleRepository;
    @Mock private MedicationProofRepository medicationProofRepository;
    @Mock private WalkRepository walkRepository;
    @Mock private HealthScheduleRepository healthScheduleRepository;
    @Mock private MemberRepository memberRepository;
    @Mock private MemberUtil memberUtil;

    private GoalHomeService goalHomeService() {
        return new GoalHomeService(familyMembershipRepository, seniorProfileRepository, medicineScheduleRepository,
                medicationProofRepository, walkRepository, healthScheduleRepository, memberRepository, memberUtil,
                new TodayMedicationQuery(medicineScheduleRepository, medicationProofRepository),
                S3ReadUrlSignerFixture.signer());
    }

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 23, 10, 0);

    @Test
    @DisplayName("시니어 주간 상태는 기간 데이터를 한 번씩 조회하고 기존 날짜별 상태를 유지한다")
    void 시니어_주간_상태는_기간_데이터를_한_번씩_조회한다() {
        // given
        LocalDate today = LocalDate.now();
        LocalDate startOfWeek = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY));
        LocalDate endOfWeek = startOfWeek.plusDays(6);
        Member member = mock(Member.class);
        MedicineSchedule schedule = mock(MedicineSchedule.class);
        MedicationProof proof = mock(MedicationProof.class);

        given(memberUtil.getCurrentMember()).willReturn(member);
        given(member.getId()).willReturn(11L);
        given(schedule.getId()).willReturn(1L);
        given(schedule.isEffectiveOn(any(LocalDate.class))).willReturn(true);
        given(proof.getMedicineSchedule()).willReturn(schedule);
        given(proof.getVerifiedDate()).willReturn(today);
        given(medicineScheduleRepository.findEffectiveByMemberAndDateRange(
                member, Status.ACTIVE, startOfWeek, endOfWeek)).willReturn(List.of(schedule));
        given(medicationProofRepository.findByMemberIdAndDateRange(
                11L, startOfWeek, endOfWeek))
                .willReturn(List.of(proof));
        given(walkRepository.findByMemberAndWalkDateBetweenOrderByWalkDateAsc(
                member, startOfWeek, endOfWeek)).willReturn(List.of());

        // when
        SeniorWeeklyGoalStatusResponse response = goalHomeService().getSeniorWeeklyGoalStatus();

        // then
        List<DailyGoalStatus> expected = new ArrayList<>();
        for (LocalDate date = startOfWeek; !date.isAfter(endOfWeek); date = date.plusDays(1)) {
            if (date.isBefore(today)) {
                expected.add(DailyGoalStatus.FAILED);
            } else if (date.isEqual(today)) {
                expected.add(DailyGoalStatus.COMPLETED);
            } else {
                expected.add(DailyGoalStatus.NOT_STARTED);
            }
        }
        assertThat(response.thisWeekGoalRates()).containsExactlyElementsOf(expected);
        verify(medicineScheduleRepository, times(1))
                .findEffectiveByMemberAndDateRange(member, Status.ACTIVE, startOfWeek, endOfWeek);
        verify(medicationProofRepository, times(1))
                .findByMemberIdAndDateRange(11L, startOfWeek, endOfWeek);
        verify(walkRepository, times(1))
                .findByMemberAndWalkDateBetweenOrderByWalkDateAsc(member, startOfWeek, endOfWeek);
    }

    @Test
    @DisplayName("보호자 주간 통계는 14일 데이터를 한 번씩 조회하고 이번 주 일별 결과를 재사용한다")
    void 보호자_주간_통계는_기간_데이터를_한_번씩_조회한다() {
        // given
        LocalDate today = LocalDate.now();
        LocalDate thisWeekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY));
        LocalDate thisWeekEnd = thisWeekStart.plusDays(6);
        LocalDate lastWeekStart = thisWeekStart.minusWeeks(1);
        Member member = mock(Member.class);
        MedicineSchedule schedule = mock(MedicineSchedule.class);
        MedicationProof proof = mock(MedicationProof.class);

        given(memberRepository.findById(11L)).willReturn(Optional.of(member));
        given(member.getId()).willReturn(11L);
        given(schedule.getId()).willReturn(1L);
        given(schedule.isEffectiveOn(any(LocalDate.class))).willReturn(true);
        given(proof.getMedicineSchedule()).willReturn(schedule);
        given(proof.getVerifiedDate()).willReturn(today);
        given(medicineScheduleRepository.findEffectiveByMemberAndDateRange(
                member, Status.ACTIVE, lastWeekStart, thisWeekEnd)).willReturn(List.of(schedule));
        given(medicationProofRepository.findByMemberIdAndDateRange(
                11L, lastWeekStart, thisWeekEnd))
                .willReturn(List.of(proof));
        given(walkRepository.findByMemberAndWalkDateBetweenOrderByWalkDateAsc(
                member, lastWeekStart, thisWeekEnd)).willReturn(List.of());

        // when
        GuardianGoalStatsResponse response = goalHomeService().getGuardianGoalStats(11L);

        // then
        List<Double> expectedDailyRates = new ArrayList<>();
        for (LocalDate date = thisWeekStart; !date.isAfter(thisWeekEnd); date = date.plusDays(1)) {
            if (date.isEqual(today)) {
                expectedDailyRates.add(1.0);
            } else {
                expectedDailyRates.add(0.0);
            }
        }
        assertThat(response.lastWeekGoalRate()).isZero();
        assertThat(response.todayGoalRate()).isEqualTo(1.0);
        assertThat(response.thisWeekGoalRates()).containsExactlyElementsOf(expectedDailyRates);
        verify(medicineScheduleRepository, times(1))
                .findEffectiveByMemberAndDateRange(member, Status.ACTIVE, lastWeekStart, thisWeekEnd);
        verify(medicationProofRepository, times(1)).findByMemberIdAndDateRange(
                11L, lastWeekStart, thisWeekEnd);
        verify(walkRepository, times(1))
                .findByMemberAndWalkDateBetweenOrderByWalkDateAsc(member, lastWeekStart, thisWeekEnd);
    }

    @Test
    @DisplayName("걸음 수를 받지 못한 날도 걷기 목표가 있었으면 미달성으로 달성률 분모에 포함한다")
    void 걸음_미수신_날도_걷기_목표를_분모에_포함한다() {
        // given: 약 1건은 오늘 복용, 걸음 기록은 기간 내에 없음, 첫 걸음 기록은 지난주보다 앞섬
        LocalDate today = LocalDate.now();
        LocalDate thisWeekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY));
        LocalDate thisWeekEnd = thisWeekStart.plusDays(6);
        LocalDate lastWeekStart = thisWeekStart.minusWeeks(1);
        Member member = mock(Member.class);
        SeniorProfile seniorProfile = mock(SeniorProfile.class);
        MedicineSchedule schedule = mock(MedicineSchedule.class);
        MedicationProof proof = mock(MedicationProof.class);
        Walk firstWalk = mock(Walk.class);

        given(memberRepository.findById(11L)).willReturn(Optional.of(member));
        given(member.getId()).willReturn(11L);
        given(member.getSeniorProfile()).willReturn(seniorProfile);
        given(seniorProfile.hasDefaultWalkGoal()).willReturn(true);
        given(firstWalk.getWalkDate()).willReturn(lastWeekStart.minusDays(10));
        given(walkRepository.findFirstByMemberOrderByWalkDateAsc(member)).willReturn(Optional.of(firstWalk));
        given(schedule.getId()).willReturn(1L);
        given(schedule.isEffectiveOn(any(LocalDate.class))).willReturn(true);
        given(proof.getMedicineSchedule()).willReturn(schedule);
        given(proof.getVerifiedDate()).willReturn(today);
        given(medicineScheduleRepository.findEffectiveByMemberAndDateRange(
                member, Status.ACTIVE, lastWeekStart, thisWeekEnd)).willReturn(List.of(schedule));
        given(medicationProofRepository.findByMemberIdAndDateRange(
                11L, lastWeekStart, thisWeekEnd))
                .willReturn(List.of(proof));
        given(walkRepository.findByMemberAndWalkDateBetweenOrderByWalkDateAsc(
                member, lastWeekStart, thisWeekEnd)).willReturn(List.of());

        // when
        GuardianGoalStatsResponse response = goalHomeService().getGuardianGoalStats(11L);

        // then: 오늘은 약 1/1 + 걷기 0/1 = 0.5 (걷기가 빠지면 1.0이 된다)
        assertThat(response.todayGoalRate()).isEqualTo(0.5);
        assertThat(response.thisWeekGoalRates()).filteredOn(rate -> rate != 0.0).containsExactly(0.5);
    }

    @Test
    @DisplayName("첫 걸음 기록 이전 날짜는 걷기 목표 없이 약 복용만으로 달성률을 계산한다")
    void 첫_걸음_기록_이전은_약_복용만_계산한다() {
        // given: 기본 목표는 있지만 첫 걸음 기록이 이번 주 이후
        LocalDate today = LocalDate.now();
        LocalDate thisWeekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY));
        LocalDate thisWeekEnd = thisWeekStart.plusDays(6);
        LocalDate lastWeekStart = thisWeekStart.minusWeeks(1);
        Member member = mock(Member.class);
        SeniorProfile seniorProfile = mock(SeniorProfile.class);
        MedicineSchedule schedule = mock(MedicineSchedule.class);
        MedicationProof proof = mock(MedicationProof.class);
        Walk firstWalk = mock(Walk.class);

        given(memberRepository.findById(11L)).willReturn(Optional.of(member));
        given(member.getId()).willReturn(11L);
        given(member.getSeniorProfile()).willReturn(seniorProfile);
        given(seniorProfile.hasDefaultWalkGoal()).willReturn(true);
        given(firstWalk.getWalkDate()).willReturn(thisWeekEnd.plusDays(1));
        given(walkRepository.findFirstByMemberOrderByWalkDateAsc(member)).willReturn(Optional.of(firstWalk));
        given(schedule.getId()).willReturn(1L);
        given(schedule.isEffectiveOn(any(LocalDate.class))).willReturn(true);
        given(proof.getMedicineSchedule()).willReturn(schedule);
        given(proof.getVerifiedDate()).willReturn(today);
        given(medicineScheduleRepository.findEffectiveByMemberAndDateRange(
                member, Status.ACTIVE, lastWeekStart, thisWeekEnd)).willReturn(List.of(schedule));
        given(medicationProofRepository.findByMemberIdAndDateRange(
                11L, lastWeekStart, thisWeekEnd))
                .willReturn(List.of(proof));
        given(walkRepository.findByMemberAndWalkDateBetweenOrderByWalkDateAsc(
                member, lastWeekStart, thisWeekEnd)).willReturn(List.of());

        // when
        GuardianGoalStatsResponse response = goalHomeService().getGuardianGoalStats(11L);

        // then
        assertThat(response.todayGoalRate()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("주중에 교체된 스케줄은 버전별 유효기간에 따라 날짜별로 다르게 집계된다")
    void 주중에_교체된_스케줄은_버전별_유효기간을_따른다() {
        // given: 어제까지 유효했던 구버전 + 오늘부터 유효한 신버전 (실제 isEffectiveOn 동작 검증)
        LocalDate today = LocalDate.now();
        LocalDate startOfWeek = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY));
        LocalDate endOfWeek = startOfWeek.plusDays(6);
        Member member = mock(Member.class);

        MedicineSchedule closedVersion = schedule(member, 1L, startOfWeek, today.minusDays(1));
        MedicineSchedule currentVersion = schedule(member, 2L, today, null);

        MedicationProof proof = mock(MedicationProof.class);
        given(proof.getMedicineSchedule()).willReturn(currentVersion);
        given(proof.getVerifiedDate()).willReturn(today);

        given(memberUtil.getCurrentMember()).willReturn(member);
        given(member.getId()).willReturn(11L);
        given(medicineScheduleRepository.findEffectiveByMemberAndDateRange(
                member, Status.ACTIVE, startOfWeek, endOfWeek))
                .willReturn(List.of(closedVersion, currentVersion));
        given(medicationProofRepository.findByMemberIdAndDateRange(
                11L, startOfWeek, endOfWeek))
                .willReturn(List.of(proof));
        given(walkRepository.findByMemberAndWalkDateBetweenOrderByWalkDateAsc(
                member, startOfWeek, endOfWeek)).willReturn(List.of());

        // when
        SeniorWeeklyGoalStatusResponse response = goalHomeService().getSeniorWeeklyGoalStatus();

        // then: 오늘은 신버전 1개만 목표이므로 COMPLETED (두 버전이 모두 잡히면 IN_PROGRESS가 된다)
        List<DailyGoalStatus> expected = new ArrayList<>();
        for (LocalDate date = startOfWeek; !date.isAfter(endOfWeek); date = date.plusDays(1)) {
            if (date.isBefore(today)) {
                expected.add(DailyGoalStatus.FAILED);
            } else if (date.isEqual(today)) {
                expected.add(DailyGoalStatus.COMPLETED);
            } else {
                expected.add(DailyGoalStatus.NOT_STARTED);
            }
        }
        assertThat(response.thisWeekGoalRates()).containsExactlyElementsOf(expected);
    }

    @Test
    @DisplayName("보호자 지난주 달성률은 7일 합계로 항목별 달성률을 구해 목표가 있는 항목끼리 평균한다")
    void 지난주_달성률은_항목별_합계의_평균이다() {
        // given: 지난주 의약품 7회 중 3회, 건강방문 2회 중 1회, 걷기 목표 없음
        LocalDate today = LocalDate.now();
        LocalDate thisWeekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY));
        LocalDate thisWeekEnd = thisWeekStart.plusDays(6);
        LocalDate lastWeekStart = thisWeekStart.minusWeeks(1);
        Member member = mock(Member.class);
        MedicineSchedule schedule = schedule(member, 1L, lastWeekStart, null);

        given(memberRepository.findById(11L)).willReturn(Optional.of(member));
        given(member.getId()).willReturn(11L);
        given(medicineScheduleRepository.findEffectiveByMemberAndDateRange(
                member, Status.ACTIVE, lastWeekStart, thisWeekEnd)).willReturn(List.of(schedule));
        given(medicationProofRepository.findByMemberIdAndDateRange(11L, lastWeekStart, thisWeekEnd))
                .willReturn(List.of(
                        verifiedOn(schedule, member, lastWeekStart),
                        verifiedOn(schedule, member, lastWeekStart.plusDays(1)),
                        verifiedOn(schedule, member, lastWeekStart.plusDays(2))));
        given(walkRepository.findByMemberAndWalkDateBetweenOrderByWalkDateAsc(
                member, lastWeekStart, thisWeekEnd)).willReturn(List.of());
        given(healthScheduleRepository.findByMemberIdAndWeek(
                11L, lastWeekStart.atStartOfDay(), thisWeekEnd.plusDays(1).atStartOfDay()))
                .willReturn(List.of(
                        HealthScheduleFixture.schedule(member, 1L, lastWeekStart.plusDays(1).atTime(10, 0),
                                ProgressStatus.COMPLETED),
                        HealthScheduleFixture.schedule(member, 2L, lastWeekStart.plusDays(3).atTime(10, 0),
                                ProgressStatus.INCOMPLETE)));

        // when
        GuardianGoalStatsResponse response = goalHomeService().getGuardianGoalStats(11L);

        // then: (1/2 + 3/7) ÷ 2 = 46.4% → 46 (모두 끝낸 날 비율이면 3/7 = 0.43)
        assertThat(response.lastWeekGoalRate()).isEqualTo(0.46);
    }

    @Test
    @DisplayName("보호자 오늘 달성률은 건강방문, 의약품, 걷기 항목별 달성률의 평균이다")
    void 오늘_달성률은_세_항목의_평균이다() {
        // given: 오늘 건강방문 1/1, 의약품 1/2, 걷기 미달성
        LocalDate today = LocalDate.now();
        LocalDate thisWeekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY));
        LocalDate thisWeekEnd = thisWeekStart.plusDays(6);
        LocalDate lastWeekStart = thisWeekStart.minusWeeks(1);
        Member member = mock(Member.class);
        MedicineSchedule morning = schedule(member, 1L, lastWeekStart, null);
        MedicineSchedule evening = schedule(member, 2L, lastWeekStart, null);
        Walk walk = mock(Walk.class);

        given(memberRepository.findById(11L)).willReturn(Optional.of(member));
        given(member.getId()).willReturn(11L);
        given(walk.getWalkDate()).willReturn(today);
        given(walk.isGoalAchieved()).willReturn(false);
        given(medicineScheduleRepository.findEffectiveByMemberAndDateRange(
                member, Status.ACTIVE, lastWeekStart, thisWeekEnd)).willReturn(List.of(morning, evening));
        given(medicationProofRepository.findByMemberIdAndDateRange(11L, lastWeekStart, thisWeekEnd))
                .willReturn(List.of(verifiedOn(morning, member, today)));
        given(walkRepository.findByMemberAndWalkDateBetweenOrderByWalkDateAsc(
                member, lastWeekStart, thisWeekEnd)).willReturn(List.of(walk));
        given(healthScheduleRepository.findByMemberIdAndWeek(
                11L, lastWeekStart.atStartOfDay(), thisWeekEnd.plusDays(1).atStartOfDay()))
                .willReturn(List.of(HealthScheduleFixture.schedule(
                        member, 1L, today.atStartOfDay(), ProgressStatus.COMPLETED)));

        // when
        GuardianGoalStatsResponse response = goalHomeService().getGuardianGoalStats(11L);

        // then: (100 + 50 + 0) ÷ 3 = 50 (예전처럼 약과 걷기를 한데 모으면 1/3)
        assertThat(response.todayGoalRate()).isEqualTo(0.5);
    }

    @Test
    @DisplayName("오늘 약을 모두 먹어도 건강방문을 마치지 않았으면 시니어 주간 상태는 진행 중이다")
    void 건강방문이_남은_오늘은_진행_중이다() {
        // given
        LocalDate today = LocalDate.now();
        LocalDate startOfWeek = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY));
        LocalDate endOfWeek = startOfWeek.plusDays(6);
        Member member = mock(Member.class);
        MedicineSchedule schedule = schedule(member, 1L, today, null);

        given(memberUtil.getCurrentMember()).willReturn(member);
        given(member.getId()).willReturn(11L);
        given(medicineScheduleRepository.findEffectiveByMemberAndDateRange(
                member, Status.ACTIVE, startOfWeek, endOfWeek)).willReturn(List.of(schedule));
        given(medicationProofRepository.findByMemberIdAndDateRange(11L, startOfWeek, endOfWeek))
                .willReturn(List.of(verifiedOn(schedule, member, today)));
        given(walkRepository.findByMemberAndWalkDateBetweenOrderByWalkDateAsc(
                member, startOfWeek, endOfWeek)).willReturn(List.of());
        given(healthScheduleRepository.findByMemberIdAndWeek(
                11L, startOfWeek.atStartOfDay(), endOfWeek.plusDays(1).atStartOfDay()))
                .willReturn(List.of(HealthScheduleFixture.schedule(
                        member, 1L, today.atTime(23, 59), ProgressStatus.UPCOMING)));

        // when
        SeniorWeeklyGoalStatusResponse response = goalHomeService().getSeniorWeeklyGoalStatus();

        // then: 약 1/1, 건강방문 0/1 → 50%
        int todayIndex = today.getDayOfWeek().getValue() % 7;
        assertThat(response.thisWeekGoalRates().get(todayIndex)).isEqualTo(DailyGoalStatus.IN_PROGRESS);
    }

    @Test
    @DisplayName("오늘 남은 알람이 없으면 마지막 알람을 다음 알람으로 반환한다")
    void 오늘_남은_알람이_없으면_마지막_알람을_반환한다() {
        // given
        Member member = mock(Member.class);
        List<MedicineSchedule> schedules = List.of(
                alarmSchedule(member, 1L, LocalTime.of(8, 0)),
                alarmSchedule(member, 2L, LocalTime.of(13, 0)),
                alarmSchedule(member, 3L, LocalTime.of(20, 0)));

        // when
        MedicineSchedule nextSchedule = TodayMedication.findNextSchedule(schedules, LocalTime.of(23, 0), Set.of());

        // then
        assertThat(nextSchedule.getId()).isEqualTo(3L);
        assertThat(nextSchedule.getAlarmTime()).isEqualTo(LocalTime.of(20, 0));
    }

    @Test
    @DisplayName("오늘 남은 알람이 있으면 가장 가까운 알람을 다음 알람으로 반환한다")
    void 오늘_남은_알람이_있으면_가장_가까운_알람을_반환한다() {
        // given
        Member member = mock(Member.class);
        List<MedicineSchedule> schedules = List.of(
                alarmSchedule(member, 1L, LocalTime.of(8, 0)),
                alarmSchedule(member, 2L, LocalTime.of(13, 0)),
                alarmSchedule(member, 3L, LocalTime.of(20, 0)));

        // when
        MedicineSchedule nextSchedule = TodayMedication.findNextSchedule(schedules, LocalTime.of(9, 0), Set.of());

        // then
        assertThat(nextSchedule.getId()).isEqualTo(2L);
        assertThat(nextSchedule.getAlarmTime()).isEqualTo(LocalTime.of(13, 0));
    }

    @ParameterizedTest
    @CsvSource({"16:42, 1", "17:12, 1", "17:34, 1", "17:42, 1",
            "17:42:00.000000001, 2", "17:43, 2", "21:39, 2", "22:10, 2"})
    @DisplayName("현재 일정을 조회하면 알람 후 30분까지 유지하고 마감 후 다음 일정을 반환한다")
    void 인증_마감까지_현재_일정을_유지한다(LocalTime now, long expectedId) {
        // given
        Member member = mock(Member.class);
        List<MedicineSchedule> schedules = List.of(
                alarmSchedule(member, 1L, LocalTime.of(17, 12)),
                alarmSchedule(member, 2L, LocalTime.of(21, 39)));

        // when
        MedicineSchedule selected = TodayMedication.findNextSchedule(schedules, now, Set.of());

        // then
        assertThat(selected.getId()).isEqualTo(expectedId);
    }

    @ParameterizedTest
    @CsvSource({"17:34, 1", "17:42, 1", "17:42:00.000000001, 2", "17:55:00.000000001, 3"})
    @DisplayName("인증창이 겹치면 마감되지 않은 일정 중 가장 이른 알람을 반환한다")
    void 인증창이_겹치면_가장_이른_일정을_유지한다(LocalTime now, long expectedId) {
        // given
        Member member = mock(Member.class);
        List<MedicineSchedule> schedules = List.of(
                alarmSchedule(member, 1L, LocalTime.of(17, 12)),
                alarmSchedule(member, 2L, LocalTime.of(17, 25)),
                alarmSchedule(member, 3L, LocalTime.of(21, 39)));

        // when
        MedicineSchedule selected = TodayMedication.findNextSchedule(schedules, now, Set.of());

        // then
        assertThat(selected.getId()).isEqualTo(expectedId);
    }

    @Test
    @DisplayName("인증창이 겹칠 때 앞 일정을 인증했으면 인증하지 않은 다음 일정을 반환한다")
    void 인증창이_겹칠_때_인증한_일정은_건너뛴다() {
        // given
        Member member = mock(Member.class);
        List<MedicineSchedule> schedules = List.of(
                alarmSchedule(member, 1L, LocalTime.of(17, 13)),
                alarmSchedule(member, 2L, LocalTime.of(17, 15)),
                alarmSchedule(member, 3L, LocalTime.of(17, 20)));

        // when
        MedicineSchedule afterFirst = TodayMedication.findNextSchedule(schedules, LocalTime.of(17, 14), Set.of(1L));
        MedicineSchedule afterSecond = TodayMedication.findNextSchedule(schedules, LocalTime.of(17, 19), Set.of(1L, 2L));
        MedicineSchedule allVerified = TodayMedication.findNextSchedule(schedules, LocalTime.of(17, 21), Set.of(1L, 2L, 3L));

        // then
        assertThat(afterFirst.getId()).isEqualTo(2L);
        assertThat(afterSecond.getId()).isEqualTo(3L);
        assertThat(allVerified.getId()).isEqualTo(3L);
    }

    @ParameterizedTest
    @CsvSource({"00:05, 1", "00:10, 1", "00:40, 1", "00:40:00.000000001, 2", "23:59, 2"})
    @DisplayName("자정 근처에 조회하면 오늘 일정의 인증 마감을 날짜 순환 없이 비교한다")
    void 자정_근처에도_오늘_일정의_마감을_비교한다(LocalTime now, long expectedId) {
        // given
        Member member = mock(Member.class);
        List<MedicineSchedule> schedules = List.of(
                alarmSchedule(member, 1L, LocalTime.of(0, 10)),
                alarmSchedule(member, 2L, LocalTime.of(23, 50)));

        // when
        MedicineSchedule selected = TodayMedication.findNextSchedule(schedules, now, Set.of());

        // then
        assertThat(selected.getId()).isEqualTo(expectedId);
    }

    @Test
    @DisplayName("인증 마감이 자정을 넘는 알람이 여러 개면 오늘 가장 이른 알람을 유지한다")
    void 인증_마감이_자정을_넘어도_더_이른_일정을_유지한다() {
        // given
        Member member = mock(Member.class);
        List<MedicineSchedule> schedules = List.of(
                alarmSchedule(member, 1L, LocalTime.of(23, 40)),
                alarmSchedule(member, 2L, LocalTime.of(23, 50)));

        // when
        MedicineSchedule selected = TodayMedication.findNextSchedule(schedules, LocalTime.of(23, 55), Set.of());

        // then
        assertThat(selected.getId()).isEqualTo(1L);
    }

    @Test
    @DisplayName("오늘 유효한 복약 일정이 없으면 복약 카드 정보를 반환하지 않는다")
    void 오늘_일정이_없으면_복약_정보는_null이다() {
        // given
        Member member = mock(Member.class);
        given(memberUtil.getCurrentMember()).willReturn(member);

        // when
        SeniorGoalHomeResponse response = goalHomeService().getSeniorGoalHome();

        // then
        assertThat(response.medicine()).isNull();
    }

    @Test
    @DisplayName("한 스케줄에 인증이 여러 건이면 조회 순서와 무관하게 최초 인증 이미지를 반환한다")
    void 중복_인증이면_최초_인증_이미지를_반환한다() {
        // given
        LocalDate today = LocalDate.now();
        Member member = mock(Member.class);
        MedicineSchedule schedule = alarmSchedule(member, 1L, LocalTime.of(8, 0));
        MedicationProof earlier = proof(schedule, member, today.atTime(8, 5), "https://cdn.widyu.shop/earlier.jpg");
        MedicationProof later = proof(schedule, member, today.atTime(8, 25), "https://cdn.widyu.shop/later.jpg");

        given(memberUtil.getCurrentMember()).willReturn(member);
        given(member.getId()).willReturn(11L);
        given(medicineScheduleRepository.findEffectiveByMemberAndDateWithDetails(
                member, Status.ACTIVE, today)).willReturn(List.of(schedule));
        // 조회 쿼리에 정렬이 없으므로 늦은 인증이 먼저 반환되는 순서를 재현한다.
        given(medicationProofRepository.findByMemberIdAndDateRange(
                11L, today, today))
                .willReturn(List.of(later, earlier));
        given(walkRepository.findByMemberAndWalkDate(member, today)).willReturn(Optional.empty());
        given(healthScheduleRepository.findByMemberIdAndWeek(any(), any(), any())).willReturn(List.of());

        // when
        SeniorGoalHomeResponse response = goalHomeService().getSeniorGoalHome();

        // then
        assertThat(response.medicine().proofImageUrl()).isEqualTo("https://cdn.widyu.shop/earlier.jpg");
        assertThat(response.medicine().takenCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("오늘 유효 목록에서 빠진 스케줄의 인증은 복용 횟수에 포함하지 않는다")
    void 유효하지_않은_스케줄의_인증은_복용_횟수에서_제외한다() {
        // given: 오전에 인증한 뒤 스케줄을 수정해 구 버전이 오늘 유효 목록에서 빠진 상황
        LocalDate today = LocalDate.now();
        Member member = mock(Member.class);
        MedicineSchedule closedSchedule = alarmSchedule(member, 1L, LocalTime.of(8, 0));
        MedicineSchedule currentSchedule = alarmSchedule(member, 2L, LocalTime.of(9, 0));
        MedicationProof closedProof = proof(closedSchedule, member, today.atTime(8, 5), "https://cdn.widyu.shop/old.jpg");

        given(memberUtil.getCurrentMember()).willReturn(member);
        given(member.getId()).willReturn(11L);
        given(medicineScheduleRepository.findEffectiveByMemberAndDateWithDetails(
                member, Status.ACTIVE, today)).willReturn(List.of(currentSchedule));
        given(medicationProofRepository.findByMemberIdAndDateRange(
                11L, today, today))
                .willReturn(List.of(closedProof));
        given(walkRepository.findByMemberAndWalkDate(member, today)).willReturn(Optional.empty());
        given(healthScheduleRepository.findByMemberIdAndWeek(any(), any(), any())).willReturn(List.of());

        // when
        SeniorGoalHomeResponse response = goalHomeService().getSeniorGoalHome();

        // then
        assertThat(response.medicine().takenCount()).isZero();
        assertThat(response.medicine().totalCount()).isEqualTo(1);
        assertThat(response.medicine().proofImageUrl()).isNull();
    }

    @Test
    @DisplayName("오늘 일정이 셋이고 하나만 인증했으면 일정별 복용 상태를 알람 시각 순으로 모두 반환한다")
    void 오늘_일정별_복용_상태를_알람_시각_순으로_반환한다() {
        // given
        LocalDate today = LocalDate.now();
        Member member = mock(Member.class);
        MedicineSchedule morning = dosedSchedule(member, 1L, LocalTime.of(10, 40), 1);
        MedicineSchedule noon = dosedSchedule(member, 2L, LocalTime.of(10, 45), 1);
        MedicineSchedule night = dosedSchedule(member, 3L, LocalTime.of(23, 0), 2);
        MedicationProof morningProof = proof(morning, member, today.atTime(10, 42), "https://cdn.widyu.shop/morning.jpg");

        given(memberUtil.getCurrentMember()).willReturn(member);
        given(member.getId()).willReturn(11L);
        given(medicineScheduleRepository.findEffectiveByMemberAndDateWithDetails(
                member, Status.ACTIVE, today)).willReturn(List.of(morning, noon, night));
        given(medicationProofRepository.findByMemberIdAndDateRange(11L, today, today))
                .willReturn(List.of(morningProof));
        given(walkRepository.findByMemberAndWalkDate(member, today)).willReturn(Optional.empty());
        given(healthScheduleRepository.findByMemberIdAndWeek(any(), any(), any())).willReturn(List.of());

        // when
        SeniorGoalHomeResponse response = goalHomeService().getSeniorGoalHome();

        // then
        assertThat(response.medicine().scheduleStatuses())
                .extracting(
                        SeniorGoalHomeResponse.ScheduleStatus::medicineScheduleId,
                        SeniorGoalHomeResponse.ScheduleStatus::doseTime,
                        SeniorGoalHomeResponse.ScheduleStatus::doseCount,
                        SeniorGoalHomeResponse.ScheduleStatus::taken,
                        SeniorGoalHomeResponse.ScheduleStatus::proofImageUrl)
                .containsExactly(
                        tuple(1L, "10:40", 1.0, true, "https://cdn.widyu.shop/morning.jpg"),
                        tuple(2L, "10:45", 1.0, false, null),
                        tuple(3L, "23:00", 2.0, false, null));
        assertThat(response.medicine().takenCount()).isEqualTo(1);
        assertThat(response.medicine().totalCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("오늘 지난 일정·완료 일정·남은 일정과 내일 일정이 있으면 시니어 목표 홈은 오늘 일정만 오름차순으로 담고 다음 일정은 오늘 남은 일정을 반환한다")
    void 시니어_목표_홈은_오늘_일정만_담고_다음_일정은_오늘_남은_일정이다() {
        // given
        Member senior = member(11L, MemberType.SENIOR);
        LocalDateTime todayStart = NOW.toLocalDate().atStartOfDay();
        given(memberUtil.getCurrentMember()).willReturn(senior);
        given(healthScheduleRepository.findByMemberIdAndWeek(11L, todayStart, NOW.plusMonths(1)))
                .willReturn(List.of(
                        HealthScheduleFixture.schedule(senior, 4L, NOW.plusDays(1).withHour(9), ProgressStatus.UPCOMING),
                        HealthScheduleFixture.schedule(senior, 3L, NOW.withHour(11), ProgressStatus.UPCOMING),
                        HealthScheduleFixture.schedule(senior, 2L, NOW.withHour(9).withMinute(30), ProgressStatus.UPCOMING),
                        HealthScheduleFixture.schedule(senior, 1L, NOW.withHour(8), ProgressStatus.COMPLETED)));

        // when
        SeniorGoalHomeResponse response = goalHomeService().getSeniorGoalHome(NOW);

        // then
        assertThat(response.todaySchedules())
                .extracting(TodayHealthScheduleItem::healthScheduleId, TodayHealthScheduleItem::progressStatus,
                        TodayHealthScheduleItem::elapsed)
                .containsExactly(
                        tuple(1L, ProgressStatus.COMPLETED, true),
                        tuple(2L, ProgressStatus.UPCOMING, true),
                        tuple(3L, ProgressStatus.UPCOMING, false));
        assertThat(response.hospital().hospitalScheduleId()).isEqualTo(3L);
        then(healthScheduleRepository).should().findByMemberIdAndWeek(11L, todayStart, NOW.plusMonths(1));
        then(healthScheduleRepository).shouldHaveNoMoreInteractions();
    }

    @Test
    @DisplayName("현재 시각 이후 일정이 없으면 시니어 목표 홈의 다음 일정은 null이고 오늘 일정 목록은 유지한다")
    void 시니어_목표_홈은_남은_일정이_없으면_다음_일정이_null이고_오늘_목록을_유지한다() {
        // given
        Member senior = member(11L, MemberType.SENIOR);
        given(memberUtil.getCurrentMember()).willReturn(senior);
        given(healthScheduleRepository.findByMemberIdAndWeek(11L, NOW.toLocalDate().atStartOfDay(), NOW.plusMonths(1)))
                .willReturn(List.of(
                        HealthScheduleFixture.schedule(senior, 1L, NOW.withHour(7), ProgressStatus.UPCOMING),
                        HealthScheduleFixture.schedule(senior, 2L, NOW.withHour(8), ProgressStatus.COMPLETED)));

        // when
        SeniorGoalHomeResponse response = goalHomeService().getSeniorGoalHome(NOW);

        // then
        assertThat(response.hospital()).isNull();
        assertThat(response.todaySchedules())
                .extracting(TodayHealthScheduleItem::healthScheduleId, TodayHealthScheduleItem::progressStatus,
                        TodayHealthScheduleItem::elapsed)
                .containsExactly(
                        tuple(1L, ProgressStatus.INCOMPLETE, true),
                        tuple(2L, ProgressStatus.COMPLETED, true));
    }

    @Test
    @DisplayName("오늘 일정이 없으면 시니어 목표 홈의 오늘 일정 목록은 빈 배열을 반환한다")
    void 시니어_목표_홈은_오늘_일정이_없으면_빈_배열을_반환한다() {
        // given
        Member senior = member(11L, MemberType.SENIOR);
        given(memberUtil.getCurrentMember()).willReturn(senior);

        // when
        SeniorGoalHomeResponse response = goalHomeService().getSeniorGoalHome(NOW);

        // then
        assertThat(response.todaySchedules()).isNotNull().isEmpty();
        assertThat(response.hospital()).isNull();
    }

    @Test
    @DisplayName("2.5정과 1정 알람 중 하나를 인증하면 보호자 목표 홈은 복용 횟수 1/2와 0.5 단위 약별 개수를 반환한다")
    void 보호자_목표_홈은_복용_횟수를_알람_수로_센다() {
        // given: 알약 개수 합(3.5)이 아니라 알람 수(2)로 세고, 약별 개수는 0.5 단위를 잘라내지 않는다 (#1021, #1007)
        Member senior = member(21L, MemberType.SENIOR);
        LocalDate today = NOW.toLocalDate();
        MedicineSchedule morning = dosedSchedule(senior, 1L, LocalTime.of(8, 0), 2.5);
        MedicineSchedule night = dosedSchedule(senior, 2L, LocalTime.of(20, 0), 1.0);
        given(memberRepository.findById(21L)).willReturn(Optional.of(senior));
        given(medicineScheduleRepository.findEffectiveByMemberAndDateWithDetails(senior, Status.ACTIVE, today))
                .willReturn(List.of(morning, night));
        given(medicationProofRepository.findByMemberIdAndDateRange(21L, today, today))
                .willReturn(List.of(proof(morning, senior, today.atTime(8, 5), "https://cdn.widyu.shop/m.jpg")));

        // when
        GuardianGoalHomeResponse response = goalHomeService().getGuardianGoalHome(21L, NOW);

        // then
        assertThat(response.medicine().totalCount()).isEqualTo(2);
        assertThat(response.medicine().takenCount()).isEqualTo(1);
        assertThat(response.medicine().medicineSchedules())
                .extracting(schedule -> schedule.medicines().getFirst().count())
                .containsExactly(2.5, 1.0);
    }

    @Test
    @DisplayName("1정과 2정 알람을 모두 인증하면 보호자 목표 홈은 복용 횟수 2/2를 반환한다")
    void 보호자_목표_홈은_모두_인증하면_알람_수만큼_센다() {
        // given
        Member senior = member(21L, MemberType.SENIOR);
        LocalDate today = NOW.toLocalDate();
        MedicineSchedule morning = dosedSchedule(senior, 1L, LocalTime.of(8, 0), 1.0);
        MedicineSchedule night = dosedSchedule(senior, 2L, LocalTime.of(9, 0), 2.0);
        given(memberRepository.findById(21L)).willReturn(Optional.of(senior));
        given(medicineScheduleRepository.findEffectiveByMemberAndDateWithDetails(senior, Status.ACTIVE, today))
                .willReturn(List.of(morning, night));
        given(medicationProofRepository.findByMemberIdAndDateRange(21L, today, today))
                .willReturn(List.of(
                        proof(morning, senior, today.atTime(8, 5), "https://cdn.widyu.shop/m.jpg"),
                        proof(night, senior, today.atTime(9, 5), "https://cdn.widyu.shop/n.jpg")));

        // when
        GuardianGoalHomeResponse response = goalHomeService().getGuardianGoalHome(21L, NOW);

        // then
        assertThat(response.medicine().totalCount()).isEqualTo(2);
        assertThat(response.medicine().takenCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("같은 알람의 인증이 둘이면 보호자 목표 홈은 가장 먼저 한 인증의 사진을 반환한다")
    void 보호자_목표_홈은_중복_인증의_최초_인증_사진을_반환한다() {
        // given: 조회 쿼리에 정렬이 없으므로 늦은 인증이 먼저 반환되는 순서를 재현한다.
        Member senior = member(21L, MemberType.SENIOR);
        LocalDate today = NOW.toLocalDate();
        MedicineSchedule morning = alarmSchedule(senior, 1L, LocalTime.of(8, 0));
        given(memberRepository.findById(21L)).willReturn(Optional.of(senior));
        given(medicineScheduleRepository.findEffectiveByMemberAndDateWithDetails(senior, Status.ACTIVE, today))
                .willReturn(List.of(morning));
        given(medicationProofRepository.findByMemberIdAndDateRange(21L, today, today))
                .willReturn(List.of(
                        proof(morning, senior, today.atTime(8, 25), "https://cdn.widyu.shop/later.jpg"),
                        proof(morning, senior, today.atTime(8, 5), "https://cdn.widyu.shop/earlier.jpg")));

        // when
        GuardianGoalHomeResponse response = goalHomeService().getGuardianGoalHome(21L, NOW);

        // then
        assertThat(response.medicine().takenCount()).isEqualTo(1);
        assertThat(response.medicine().medicineSchedules())
                .extracting(GuardianGoalHomeResponse.ScheduleItem::proofImageUrl)
                .containsExactly("https://cdn.widyu.shop/earlier.jpg");
    }

    @Test
    @DisplayName("버킷의 복약 인증 사진이면 보호자 목표 홈은 저장 주소 대신 서명 주소를 반환한다")
    void 보호자_목표_홈은_인증_사진을_서명_주소로_반환한다() {
        // given
        Member senior = member(21L, MemberType.SENIOR);
        LocalDate today = NOW.toLocalDate();
        MedicineSchedule morning = alarmSchedule(senior, 1L, LocalTime.of(8, 0));
        String storedUrl = S3ReadUrlSignerFixture.BASE_URL + "/medication-proof/21/morning.jpg";
        given(memberRepository.findById(21L)).willReturn(Optional.of(senior));
        given(medicineScheduleRepository.findEffectiveByMemberAndDateWithDetails(senior, Status.ACTIVE, today))
                .willReturn(List.of(morning));
        given(medicationProofRepository.findByMemberIdAndDateRange(21L, today, today))
                .willReturn(List.of(proof(morning, senior, today.atTime(8, 5), storedUrl)));

        // when
        GuardianGoalHomeResponse response = goalHomeService().getGuardianGoalHome(21L, NOW);

        // then
        assertThat(response.medicine().medicineSchedules().getFirst().proofImageUrl())
                .startsWith(storedUrl + "?")
                .contains("X-Amz-Signature=");
    }

    @Test
    @DisplayName("오늘 지난 일정·완료 일정·남은 일정과 내일 일정이 있으면 보호자 목표 홈은 오늘 일정만 오름차순으로 담고 다음 일정은 오늘 남은 일정을 반환한다")
    void 보호자_목표_홈은_오늘_일정만_담고_다음_일정은_오늘_남은_일정이다() {
        // given
        Member senior = member(21L, MemberType.SENIOR);
        LocalDateTime todayStart = NOW.toLocalDate().atStartOfDay();
        given(memberRepository.findById(21L)).willReturn(Optional.of(senior));
        given(healthScheduleRepository.findByMemberIdAndWeek(21L, todayStart, NOW.plusMonths(1)))
                .willReturn(List.of(
                        HealthScheduleFixture.schedule(senior, 4L, NOW.plusDays(1).withHour(9), ProgressStatus.UPCOMING),
                        HealthScheduleFixture.schedule(senior, 3L, NOW.withHour(11), ProgressStatus.UPCOMING),
                        HealthScheduleFixture.schedule(senior, 2L, NOW.withHour(9).withMinute(30), ProgressStatus.UPCOMING),
                        HealthScheduleFixture.schedule(senior, 1L, NOW.withHour(8), ProgressStatus.COMPLETED)));

        // when
        GuardianGoalHomeResponse response = goalHomeService().getGuardianGoalHome(21L, NOW);

        // then
        assertThat(response.todaySchedules())
                .extracting(TodayHealthScheduleItem::healthScheduleId, TodayHealthScheduleItem::progressStatus,
                        TodayHealthScheduleItem::elapsed)
                .containsExactly(
                        tuple(1L, ProgressStatus.COMPLETED, true),
                        tuple(2L, ProgressStatus.UPCOMING, true),
                        tuple(3L, ProgressStatus.UPCOMING, false));
        assertThat(response.hospital().hospitalScheduleId()).isEqualTo(3L);
        then(healthScheduleRepository).should().findByMemberIdAndWeek(21L, todayStart, NOW.plusMonths(1));
        then(healthScheduleRepository).shouldHaveNoMoreInteractions();
    }

    @Test
    @DisplayName("현재 시각 이후 일정이 없으면 보호자 목표 홈의 다음 일정은 null이고 오늘 일정 목록은 유지한다")
    void 보호자_목표_홈은_남은_일정이_없으면_다음_일정이_null이고_오늘_목록을_유지한다() {
        // given
        Member senior = member(21L, MemberType.SENIOR);
        given(memberRepository.findById(21L)).willReturn(Optional.of(senior));
        given(healthScheduleRepository.findByMemberIdAndWeek(21L, NOW.toLocalDate().atStartOfDay(), NOW.plusMonths(1)))
                .willReturn(List.of(
                        HealthScheduleFixture.schedule(senior, 1L, NOW.withHour(7), ProgressStatus.UPCOMING),
                        HealthScheduleFixture.schedule(senior, 2L, NOW.withHour(8), ProgressStatus.COMPLETED)));

        // when
        GuardianGoalHomeResponse response = goalHomeService().getGuardianGoalHome(21L, NOW);

        // then
        assertThat(response.hospital()).isNull();
        assertThat(response.todaySchedules())
                .extracting(TodayHealthScheduleItem::healthScheduleId, TodayHealthScheduleItem::progressStatus,
                        TodayHealthScheduleItem::elapsed)
                .containsExactly(
                        tuple(1L, ProgressStatus.INCOMPLETE, true),
                        tuple(2L, ProgressStatus.COMPLETED, true));
    }

    @Test
    @DisplayName("오늘 일정이 없으면 보호자 목표 홈의 오늘 일정 목록은 빈 배열을 반환한다")
    void 보호자_목표_홈은_오늘_일정이_없으면_빈_배열을_반환한다() {
        // given
        Member senior = member(21L, MemberType.SENIOR);
        given(memberRepository.findById(21L)).willReturn(Optional.of(senior));

        // when
        GuardianGoalHomeResponse response = goalHomeService().getGuardianGoalHome(21L, NOW);

        // then
        assertThat(response.todaySchedules()).isNotNull().isEmpty();
        assertThat(response.hospital()).isNull();
    }

    private Member member(Long id, MemberType type) {
        Member member = Member.createMember(type, "회원", "01011112222");
        ReflectionTestUtils.setField(member, "id", id);
        return member;
    }

    private MedicationProof proof(MedicineSchedule schedule, Member member, LocalDateTime verifiedAt, String imageUrl) {
        return MedicationProof.create(schedule, member, List.of(imageUrl), verifiedAt, verifiedAt.toLocalDate());
    }

    private MedicineSchedule alarmSchedule(Member member, Long id, LocalTime alarmTime) {
        MedicineSchedule schedule = MedicineSchedule.create(member, alarmTime);
        ReflectionTestUtils.setField(schedule, "id", id);
        return schedule;
    }

    private MedicineSchedule dosedSchedule(Member member, Long id, LocalTime alarmTime, double dose) {
        MedicineSchedule schedule = alarmSchedule(member, id, alarmTime);
        MedicineCategory category = MedicineCategory.create("식후");
        category.addMedicine(MedicineScheduleDetail.create(mock(Medicine.class), dose));
        schedule.addCategory(category);
        return schedule;
    }

    private MedicationProof verifiedOn(MedicineSchedule schedule, Member member, LocalDate date) {
        return MedicationProof.create(schedule, member, List.of("proof.jpg"), date.atTime(8, 0), date);
    }

    private MedicineSchedule schedule(Member member, Long id, LocalDate effectiveFrom, LocalDate effectiveTo) {
        MedicineSchedule schedule = MedicineSchedule.create(member, LocalTime.of(8, 0));
        ReflectionTestUtils.setField(schedule, "id", id);
        ReflectionTestUtils.setField(schedule, "effectiveFrom", effectiveFrom);
        ReflectionTestUtils.setField(schedule, "effectiveTo", effectiveTo);
        return schedule;
    }
}
