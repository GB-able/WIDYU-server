package com.widyu.goal.medicineschedule.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.never;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;

import com.widyu.global.entity.Status;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.infrastructure.s3.S3ReadUrlSigner;
import com.widyu.global.infrastructure.s3.S3ReadUrlSignerFixture;
import com.widyu.global.util.MemberUtil;
import com.widyu.fcm.application.FcmService;
import com.widyu.fcm.NotificationType;
import com.widyu.fcm.dto.FcmSendDto;
import com.widyu.goal.medicineschedule.dto.response.MedicationStatus;
import com.widyu.goal.medicineschedule.dto.response.MedicineMonthlyResponse;
import com.widyu.goal.medicineschedule.dto.response.MedicineScheduleDailyResponse;
import com.widyu.goal.rate.GoalTally;
import com.widyu.goal.medicineschedule.dto.response.MedicineScheduleDailyResponse.ScheduleItem;
import com.widyu.goal.medicineschedule.dto.response.MedicineScheduleIdResponse;
import com.widyu.goal.medicineschedule.dto.response.MedicineScheduleChangeResponse;
import com.widyu.goal.medicineschedule.dto.response.MedicineScheduleDetailResponse;
import com.widyu.goal.medicineschedule.dto.response.MedicineHomeResponse;
import com.widyu.goal.medicineschedule.dto.request.CreateMedicineScheduleRequest;
import com.widyu.goal.medicineschedule.repository.MedicationProofRepository;
import com.widyu.goal.medicineschedule.repository.MedicineRepository;
import com.widyu.goal.medicineschedule.repository.MedicineScheduleRepository;
import com.widyu.goal.medicineschedule.dto.request.UpdateMedicineScheduleRequest;
import com.widyu.medicine.MedicationProof;
import com.widyu.medicine.Medicine;
import com.widyu.medicine.MedicineSchedule;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.repository.MemberRepository;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
@DisplayName("MedicineScheduleService 일자별 조회 단위 테스트")
class MedicineScheduleServiceTest {

    @Mock private MedicineScheduleRepository medicineScheduleRepository;
    @Mock private MedicineRepository medicineRepository;
    @Mock private MedicationProofRepository medicationProofRepository;
    @Mock private MemberRepository memberRepository;
    @Mock private MemberUtil memberUtil;
    @Mock private FcmService fcmService;
    @Spy private S3ReadUrlSigner s3ReadUrlSigner = S3ReadUrlSignerFixture.signer();

    @InjectMocks private MedicineScheduleService medicineScheduleService;

    private MedicineSchedule scheduleWithId(Long id, LocalTime alarmTime) {
        Member member = mock(Member.class);
        MedicineSchedule schedule = MedicineSchedule.create(member, alarmTime);
        ReflectionTestUtils.setField(schedule, "id", id);
        return schedule;
    }

    @Test
    @DisplayName("이번 달을 보면 비교 왼쪽은 지난달 전체, 오른쪽은 이번 달 1일부터 오늘까지의 복용 횟수다")
    void 이번_달을_보면_지난달과_이번_달_오늘까지를_비교한다() {
        // given: 지난달 1일부터 하루 1회, 지난달 20회·이번 달 5회 복용, 오늘은 이번 달 11일
        YearMonth currentMonth = YearMonth.now(SEOUL);
        YearMonth previousMonth = currentMonth.minusMonths(1);
        fixClockAt(currentMonth.atDay(11));
        Long memberId = 1L;
        Member targetMember = mock(Member.class);
        // #1005의 월 범위 검사가 들어오면 현재 회원 유형을 본다. 그 전에는 쓰이지 않는다.
        lenient().when(memberUtil.getCurrentMember()).thenReturn(seniorWithId(memberId));
        given(memberRepository.findById(memberId)).willReturn(Optional.of(targetMember));
        given(targetMember.getId()).willReturn(memberId);
        MedicineSchedule schedule = scheduleEffectiveFrom(1L, targetMember, LocalTime.of(8, 0), previousMonth.atDay(1));
        List<MedicationProof> proofs = List.of(
                proofsOn(schedule, targetMember, previousMonth, 20),
                proofsOn(schedule, targetMember, currentMonth, 5)).stream().flatMap(List::stream).toList();
        given(medicineScheduleRepository.findEffectiveByMemberAndDateRange(any(), any(), any(), any()))
                .willReturn(List.of(schedule));
        given(medicationProofRepository.findByMemberIdAndDateRange(anyLong(), any(), any())).willReturn(proofs);

        // when
        MedicineMonthlyResponse response = medicineScheduleService.getMonthlyStats(
                currentMonth.getYear(), currentMonth.getMonthValue(), memberId);

        // then: 오른쪽 분모는 이번 달 30여 회가 아니라 1~11일의 11회다
        assertThat(response.comparison().left()).isEqualTo(MedicineMonthlyResponse.MonthProgress.of(
                previousMonth, GoalTally.of(20, previousMonth.lengthOfMonth())));
        assertThat(response.comparison().left().rate())
                .isEqualTo((int) Math.round(2000.0 / previousMonth.lengthOfMonth()));
        assertThat(response.comparison().right()).extracting("year", "month", "achieved", "total", "rate")
                .containsExactly(currentMonth.getYear(), currentMonth.getMonthValue(), 5L, 11L, 45);
        // 기존 필드는 그대로 요청 달·전달의 모두 먹은 날 수다
        assertThat(response.lastMonthAchieveCount()).isEqualTo(20);
        assertThat(response.currentMonthAchieveCount()).isEqualTo(5);
    }

    @Test
    @DisplayName("지난 달을 보면 비교 왼쪽은 보는 달, 오른쪽은 이번 달이다")
    void 지난_달을_보면_보는_달과_이번_달을_비교한다() {
        // given: 두 달 전 1일부터 하루 1회, 두 달 전 10회·이번 달 5회 복용
        YearMonth currentMonth = YearMonth.now(SEOUL);
        YearMonth viewedMonth = currentMonth.minusMonths(2);
        fixClockAt(currentMonth.atDay(11));
        Long memberId = 1L;
        Member targetMember = mock(Member.class);
        // #1005의 월 범위 검사가 들어오면 현재 회원 유형을 본다. 그 전에는 쓰이지 않는다.
        lenient().when(memberUtil.getCurrentMember()).thenReturn(seniorWithId(memberId));
        given(memberRepository.findById(memberId)).willReturn(Optional.of(targetMember));
        given(targetMember.getId()).willReturn(memberId);
        MedicineSchedule schedule = scheduleEffectiveFrom(1L, targetMember, LocalTime.of(8, 0), viewedMonth.atDay(1));
        List<MedicationProof> proofs = List.of(
                proofsOn(schedule, targetMember, viewedMonth, 10),
                proofsOn(schedule, targetMember, currentMonth, 5)).stream().flatMap(List::stream).toList();
        given(medicineScheduleRepository.findEffectiveByMemberAndDateRange(any(), any(), any(), any()))
                .willReturn(List.of(schedule));
        given(medicationProofRepository.findByMemberIdAndDateRange(anyLong(), any(), any())).willReturn(proofs);

        // when
        MedicineMonthlyResponse response = medicineScheduleService.getMonthlyStats(
                viewedMonth.getYear(), viewedMonth.getMonthValue(), memberId);

        // then
        assertThat(response.comparison().left()).extracting("year", "month", "achieved", "total")
                .containsExactly(viewedMonth.getYear(), viewedMonth.getMonthValue(), 10L,
                        (long) viewedMonth.lengthOfMonth());
        assertThat(response.comparison().right()).extracting("year", "month", "achieved", "total", "rate")
                .containsExactly(currentMonth.getYear(), currentMonth.getMonthValue(), 5L, 11L, 45);
    }

    private void fixClockAt(LocalDateTime dateTime) {
        ReflectionTestUtils.setField(medicineScheduleService, "clock",
                Clock.fixed(dateTime.atZone(SEOUL).toInstant(), SEOUL));
    }

    private void fixClockAt(LocalDate date) {
        ReflectionTestUtils.setField(medicineScheduleService, "clock",
                Clock.fixed(date.atTime(12, 0).atZone(SEOUL).toInstant(), SEOUL));
    }

    /** 그 달 1일부터 days일까지 하루 한 번 인증한 기록. */
    private List<MedicationProof> proofsOn(MedicineSchedule schedule, Member member, YearMonth month, int days) {
        return month.atDay(1).datesUntil(month.atDay(days + 1))
                .map(date -> MedicationProof.create(schedule, member, List.of("proof.jpg"), date.atTime(8, 0), date))
                .toList();
    }

    @Test
    @DisplayName("지난 날짜를 조회하면 인증 스케줄은 DONE과 인증 이미지, 미인증 스케줄은 MISSED와 null을 반환한다")
    void 지난_날짜_조회하면_인증_스케줄은_DONE과_이미지_미인증은_MISSED와_null을_반영한다() {
        // given
        Long memberId = 1L;
        LocalDate pastDate = LocalDate.of(2020, 1, 1);
        Member targetMember = mock(Member.class);

        MedicineSchedule verified = scheduleWithId(10L, LocalTime.of(8, 0));
        MedicineSchedule notVerified = scheduleWithId(20L, LocalTime.of(20, 0));

        MedicationProof proof = mock(MedicationProof.class);
        given(proof.getMedicineSchedule()).willReturn(verified);
        given(proof.getProofImageUrls()).willReturn(List.of("https://widyu.shop/proof/10.jpg"));

        given(memberRepository.findById(memberId)).willReturn(Optional.of(targetMember));
        given(targetMember.getId()).willReturn(memberId);
        given(medicineScheduleRepository.findEffectiveByMemberAndDateWithDetails(targetMember, Status.ACTIVE, pastDate))
                .willReturn(List.of(verified, notVerified));
        given(medicationProofRepository.findByMemberIdAndDateRange(anyLong(), any(), any()))
                .willReturn(List.of(proof));

        // when
        MedicineScheduleDailyResponse response = medicineScheduleService.getDailySchedules(memberId, pastDate);

        // then
        Map<Long, ScheduleItem> itemByScheduleId = response.medicineSchedules().stream()
                .collect(Collectors.toMap(ScheduleItem::medicineScheduleId, item -> item));
        assertThat(itemByScheduleId.get(10L).status()).isEqualTo(MedicationStatus.DONE);
        assertThat(itemByScheduleId.get(10L).proofImageUrl()).isEqualTo("https://widyu.shop/proof/10.jpg");
        assertThat(itemByScheduleId.get(20L).status()).isEqualTo(MedicationStatus.MISSED);
        assertThat(itemByScheduleId.get(20L).proofImageUrl()).isNull();
    }

    @Test
    @DisplayName("버킷의 복약 인증 사진이면 일자별 조회는 저장 주소 대신 서명 주소를 반환한다")
    void 일자별_조회는_인증_사진을_서명_주소로_반환한다() {
        // given
        Long memberId = 1L;
        LocalDate pastDate = LocalDate.of(2020, 1, 1);
        Member targetMember = mock(Member.class);
        MedicineSchedule verified = scheduleWithId(10L, LocalTime.of(8, 0));
        String storedUrl = S3ReadUrlSignerFixture.BASE_URL + "/medication-proof/1/20200101_080000_ab12cd34.jpg";

        MedicationProof proof = mock(MedicationProof.class);
        given(proof.getMedicineSchedule()).willReturn(verified);
        given(proof.getProofImageUrls()).willReturn(List.of(storedUrl));

        given(memberRepository.findById(memberId)).willReturn(Optional.of(targetMember));
        given(targetMember.getId()).willReturn(memberId);
        given(medicineScheduleRepository.findEffectiveByMemberAndDateWithDetails(targetMember, Status.ACTIVE, pastDate))
                .willReturn(List.of(verified));
        given(medicationProofRepository.findByMemberIdAndDateRange(anyLong(), any(), any()))
                .willReturn(List.of(proof));

        // when
        MedicineScheduleDailyResponse response = medicineScheduleService.getDailySchedules(memberId, pastDate);

        // then
        assertThat(response.medicineSchedules().getFirst().proofImageUrl())
                .startsWith(storedUrl + "?")
                .contains("X-Amz-Expires=600");
    }

    @Test
    @DisplayName("활성 스케줄이 없으면 빈 목록을 반환하고 복용 인증 조회를 하지 않는다")
    void 활성_스케줄이_없으면_빈_목록을_반환하고_인증조회를_생략한다() {
        // given
        Long memberId = 1L;
        LocalDate date = LocalDate.of(2026, 7, 6);
        Member targetMember = mock(Member.class);

        given(memberRepository.findById(memberId)).willReturn(Optional.of(targetMember));
        given(medicineScheduleRepository.findEffectiveByMemberAndDateWithDetails(targetMember, Status.ACTIVE, date))
                .willReturn(List.of());

        // when
        MedicineScheduleDailyResponse response = medicineScheduleService.getDailySchedules(memberId, date);

        // then
        assertThat(response.medicineSchedules()).isEmpty();
        then(medicationProofRepository).should(never()).findByMemberIdAndDateRange(anyLong(), any(), any());
    }

    private UpdateMedicineScheduleRequest updateRequest(String alarmTime) {
        return new UpdateMedicineScheduleRequest(
                alarmTime,
                List.of(new UpdateMedicineScheduleRequest.CategoryItem(
                        "아침약",
                        List.of(new UpdateMedicineScheduleRequest.MedicineItem(
                                "타이레놀", 1.0, null, null, null))))
        );
    }

    private CreateMedicineScheduleRequest createRequest(String alarmTime) {
        return new CreateMedicineScheduleRequest(
                alarmTime,
                List.of(new CreateMedicineScheduleRequest.CategoryItem(
                        "아침약",
                        List.of(new CreateMedicineScheduleRequest.MedicineItem(
                                "타이레놀", 1.0, null, null, null))))
        );
    }

    private MedicineSchedule scheduleEffectiveFrom(Long id, Member member, LocalTime alarmTime, LocalDate effectiveFrom) {
        MedicineSchedule schedule = MedicineSchedule.create(member, alarmTime, effectiveFrom);
        ReflectionTestUtils.setField(schedule, "id", id);
        return schedule;
    }

    private Member seniorWithId(Long id) {
        Member member = Member.createMember(MemberType.SENIOR, "시니어", "01012345678");
        ReflectionTestUtils.setField(member, "id", id);
        return member;
    }

    private LocalDate today() {
        return TODAY;
    }

    // 서비스 시각을 정오로 고정해 실행 시각과 무관하게 알람이 끝났는지 판정한다.
    private static final LocalDate TODAY = LocalDate.of(2026, 10, 28);
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    // 정오 기준으로 인증 가능 시간(알람 ±30분)이 남은 "아직 안 끝난 알람"이다.
    private static final LocalTime OPEN_ALARM = LocalTime.of(23, 59);
    // 정오 기준으로 인증 가능 시간이 끝난 알람이다.
    private static final LocalTime CLOSED_ALARM = LocalTime.of(0, 0);

    @BeforeEach
    void fixClock() {
        ReflectionTestUtils.setField(medicineScheduleService, "clock",
                Clock.fixed(TODAY.atTime(12, 0).atZone(SEOUL).toInstant(), SEOUL));
    }

    private void givenSavedScheduleId(Long id) {
        given(medicineScheduleRepository.save(any(MedicineSchedule.class))).willAnswer(invocation -> {
            MedicineSchedule schedule = invocation.getArgument(0);
            ReflectionTestUtils.setField(schedule, "id", id);
            return schedule;
        });
    }

    private void givenProvedToday(MedicineSchedule schedule, boolean proved) {
        given(medicationProofRepository.existsByMedicineScheduleAndVerifiedDate(schedule, today()))
                .willReturn(proved);
    }

    @Test
    @DisplayName("아직 안 끝난 알람을 수정하면 어제까지 마감하고 오늘부터 새 버전을 적용한다")
    void 아직_안_끝난_알람을_수정하면_어제까지_마감하고_오늘부터_새_버전을_적용한다() {
        // given
        Long memberId = 1L;
        Long scheduleId = 100L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        MedicineSchedule existing = scheduleEffectiveFrom(scheduleId, targetMember, OPEN_ALARM, today().minusDays(5));
        given(medicineScheduleRepository.findByIdAndStatusWithDetails(scheduleId, Status.ACTIVE))
                .willReturn(Optional.of(existing));
        given(medicineRepository.findByItemName("타이레놀")).willReturn(Optional.of(mock(Medicine.class)));
        givenProvedToday(existing, false);
        givenSavedScheduleId(101L);

        // when
        MedicineScheduleIdResponse response = medicineScheduleService.updateSchedule(
                scheduleId, updateRequest("09:00"), memberId);

        // then
        assertThat(existing.getEffectiveTo()).isEqualTo(today().minusDays(1));
        assertThat(existing.isEffectiveOn(today())).isFalse();
        ArgumentCaptor<MedicineSchedule> scheduleCaptor = ArgumentCaptor.forClass(MedicineSchedule.class);
        then(medicineScheduleRepository).should().save(scheduleCaptor.capture());
        assertThat(scheduleCaptor.getValue().getEffectiveFrom()).isEqualTo(today());
        assertThat(scheduleCaptor.getValue().getAlarmTime()).isEqualTo(LocalTime.of(9, 0));
        assertThat(response.medicineScheduleId()).isEqualTo(101L);
        assertThat(response.scheduleRevision()).isEqualTo(targetMember.getMedicationAlarmRevision()).isEqualTo(1);
        assertThat(response.effectiveFromDate()).isEqualTo(today());
        ArgumentCaptor<FcmSendDto> messageCaptor = ArgumentCaptor.forClass(FcmSendDto.class);
        then(fcmService).should(times(2)).sendMessageToUser(
                org.mockito.ArgumentMatchers.eq(memberId), messageCaptor.capture());
        assertThat(messageCaptor.getAllValues().getFirst().data())
                .containsEntry("notificationType", "MEDICATION_SCHEDULE_CHANGED")
                .doesNotContainKey("type")
                .containsKey("revision");
        assertThat(messageCaptor.getAllValues().getFirst().content())
                .isEqualTo("이미 인증한 포인트는 사라지지 않아요.");
        assertThat(messageCaptor.getAllValues().get(1).notificationType())
                .isEqualTo(NotificationType.MEDICATION_SCHEDULE_SYNC);
    }

    @Test
    @DisplayName("오늘 인증한 알람을 수정하면 오늘 버전과 인증을 그대로 두고 내일부터 새 버전을 적용한다")
    void 오늘_인증한_알람을_수정하면_오늘_버전과_인증을_두고_내일부터_새_버전을_적용한다() {
        // given
        Long memberId = 1L;
        Long scheduleId = 100L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        MedicineSchedule existing = scheduleEffectiveFrom(scheduleId, targetMember, OPEN_ALARM, today().minusDays(5));
        given(medicineScheduleRepository.findByIdAndStatusWithDetails(scheduleId, Status.ACTIVE))
                .willReturn(Optional.of(existing));
        given(medicineRepository.findByItemName("타이레놀")).willReturn(Optional.of(mock(Medicine.class)));
        givenProvedToday(existing, true);
        givenSavedScheduleId(101L);
        MedicationProof proof = MedicationProof.create(
                existing, targetMember, List.of(), today().atTime(OPEN_ALARM), today());

        // when
        MedicineScheduleIdResponse response = medicineScheduleService.updateSchedule(
                scheduleId, updateRequest("12:00"), memberId);

        // then
        assertThat(existing.getEffectiveTo()).isEqualTo(today());
        assertThat(existing.isEffectiveOn(today())).isTrue();
        assertThat(existing.getAlarmTime()).isEqualTo(OPEN_ALARM);
        assertThat(proof.getMedicineSchedule()).isSameAs(existing);
        ArgumentCaptor<MedicineSchedule> scheduleCaptor = ArgumentCaptor.forClass(MedicineSchedule.class);
        then(medicineScheduleRepository).should().save(scheduleCaptor.capture());
        assertThat(scheduleCaptor.getValue().getEffectiveFrom()).isEqualTo(today().plusDays(1));
        assertThat(scheduleCaptor.getValue().getAlarmTime()).isEqualTo(LocalTime.of(12, 0));
        assertThat(response.medicineScheduleId()).isEqualTo(101L);
        assertThat(response.effectiveFromDate()).isEqualTo(today().plusDays(1));
        ArgumentCaptor<FcmSendDto> messageCaptor = ArgumentCaptor.forClass(FcmSendDto.class);
        then(fcmService).should(times(2)).sendMessageToUser(
                org.mockito.ArgumentMatchers.eq(memberId), messageCaptor.capture());
        FcmSendDto changed = messageCaptor.getAllValues().getFirst();
        assertThat(changed.title()).isEqualTo("약 알람이 변경되었습니다.");
        assertThat(changed.content()).isEqualTo("이미 인증한 포인트는 사라지지 않아요.");
        assertThat(changed.effectiveFromDate()).isEqualTo(today().plusDays(1).toString());
    }

    @Test
    @DisplayName("인증 가능 시간이 지난 미인증 알람을 수정하면 오늘은 미인증으로 두고 내일부터 새 버전을 적용한다")
    void 인증_가능_시간이_지난_미인증_알람을_수정하면_내일부터_새_버전을_적용한다() {
        // given
        Long memberId = 1L;
        Long scheduleId = 100L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        MedicineSchedule existing = scheduleEffectiveFrom(scheduleId, targetMember, CLOSED_ALARM, today().minusDays(5));
        given(medicineScheduleRepository.findByIdAndStatusWithDetails(scheduleId, Status.ACTIVE))
                .willReturn(Optional.of(existing));
        given(medicineRepository.findByItemName("타이레놀")).willReturn(Optional.of(mock(Medicine.class)));
        givenSavedScheduleId(101L);

        // when
        MedicineScheduleIdResponse response = medicineScheduleService.updateSchedule(
                scheduleId, updateRequest("23:00"), memberId);

        // then
        assertThat(existing.getEffectiveTo()).isEqualTo(today());
        assertThat(existing.isEffectiveOn(today())).isTrue();
        assertThat(response.effectiveFromDate()).isEqualTo(today().plusDays(1));
    }

    @Test
    @DisplayName("오늘 시작한 아직 안 끝난 알람을 수정하면 새 버전 없이 같은 버전을 갱신한다")
    void 오늘_시작한_아직_안_끝난_알람을_수정하면_같은_버전을_갱신한다() {
        // given
        Long memberId = 1L;
        Long scheduleId = 100L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        MedicineSchedule existing = scheduleEffectiveFrom(scheduleId, targetMember, OPEN_ALARM, today());
        given(medicineScheduleRepository.findByIdAndStatusWithDetails(scheduleId, Status.ACTIVE))
                .willReturn(Optional.of(existing));
        given(medicineRepository.findByItemName("타이레놀")).willReturn(Optional.of(mock(Medicine.class)));
        givenProvedToday(existing, false);

        // when
        MedicineScheduleIdResponse response = medicineScheduleService.updateSchedule(
                scheduleId, updateRequest("09:00"), memberId);

        // then
        assertThat(existing.getEffectiveTo()).isNull();
        assertThat(existing.getAlarmTime()).isEqualTo(LocalTime.of(9, 0));
        assertThat(response.medicineScheduleId()).isEqualTo(scheduleId);
        assertThat(response.effectiveFromDate()).isEqualTo(today());
        then(medicineScheduleRepository).should(never()).save(any(MedicineSchedule.class));
    }

    @Test
    @DisplayName("오늘 시작해 이미 인증한 알람을 수정하면 오늘 버전을 오늘까지 두고 내일 버전을 만든다")
    void 오늘_시작해_이미_인증한_알람을_수정하면_내일_버전을_만든다() {
        // given
        Long memberId = 1L;
        Long scheduleId = 100L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        MedicineSchedule existing = scheduleEffectiveFrom(scheduleId, targetMember, OPEN_ALARM, today());
        given(medicineScheduleRepository.findByIdAndStatusWithDetails(scheduleId, Status.ACTIVE))
                .willReturn(Optional.of(existing));
        given(medicineRepository.findByItemName("타이레놀")).willReturn(Optional.of(mock(Medicine.class)));
        givenProvedToday(existing, true);
        givenSavedScheduleId(101L);

        // when
        MedicineScheduleIdResponse response = medicineScheduleService.updateSchedule(
                scheduleId, updateRequest("12:00"), memberId);

        // then
        assertThat(existing.getEffectiveTo()).isEqualTo(today());
        assertThat(existing.getAlarmTime()).isEqualTo(OPEN_ALARM);
        assertThat(response.medicineScheduleId()).isEqualTo(101L);
        assertThat(response.effectiveFromDate()).isEqualTo(today().plusDays(1));
    }

    @Test
    @DisplayName("아직 안 끝난 알람을 삭제하면 오늘부터 중단한다")
    void 아직_안_끝난_알람을_삭제하면_오늘부터_중단한다() {
        // given
        Long memberId = 1L;
        Long scheduleId = 100L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        MedicineSchedule existing = scheduleEffectiveFrom(scheduleId, targetMember, OPEN_ALARM, today().minusDays(3));
        given(medicineScheduleRepository.findById(scheduleId)).willReturn(Optional.of(existing));
        givenProvedToday(existing, false);

        // when
        MedicineScheduleChangeResponse response = medicineScheduleService.deleteSchedule(scheduleId, memberId);

        // then
        assertThat(existing.getEffectiveTo()).isEqualTo(today().minusDays(1));
        assertThat(existing.isEffectiveOn(today())).isFalse();
        assertThat(response.scheduleRevision()).isEqualTo(targetMember.getMedicationAlarmRevision()).isEqualTo(1);
        assertThat(response.effectiveFromDate()).isEqualTo(today());
        ArgumentCaptor<FcmSendDto> messages = ArgumentCaptor.forClass(FcmSendDto.class);
        then(fcmService).should(times(2)).sendMessageToUser(
                org.mockito.ArgumentMatchers.eq(memberId), messages.capture());
        assertThat(messages.getAllValues().getFirst().notificationType())
                .isEqualTo(NotificationType.MEDICATION_SCHEDULE_DELETED);
        assertThat(messages.getAllValues().getFirst().content())
                .isEqualTo("이미 인증한 포인트는 사라지지 않아요.");
        assertThat(messages.getAllValues().get(1).notificationType())
                .isEqualTo(NotificationType.MEDICATION_SCHEDULE_SYNC);
    }

    @Test
    @DisplayName("오늘 인증한 알람을 삭제하면 오늘 기록을 두고 내일부터 중단한다")
    void 오늘_인증한_알람을_삭제하면_오늘_기록을_두고_내일부터_중단한다() {
        // given
        Long memberId = 1L;
        Long scheduleId = 100L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        MedicineSchedule existing = scheduleEffectiveFrom(scheduleId, targetMember, OPEN_ALARM, today().minusDays(3));
        given(medicineScheduleRepository.findById(scheduleId)).willReturn(Optional.of(existing));
        givenProvedToday(existing, true);

        // when
        MedicineScheduleChangeResponse response = medicineScheduleService.deleteSchedule(scheduleId, memberId);

        // then
        assertThat(existing.getEffectiveTo()).isEqualTo(today());
        assertThat(existing.isEffectiveOn(today())).isTrue();
        assertThat(existing.isEffectiveOn(today().plusDays(1))).isFalse();
        assertThat(response.effectiveFromDate()).isEqualTo(today().plusDays(1));
    }

    @Test
    @DisplayName("인증 가능 시간이 지난 미인증 알람을 삭제하면 오늘은 미인증으로 두고 내일부터 중단한다")
    void 인증_가능_시간이_지난_미인증_알람을_삭제하면_내일부터_중단한다() {
        // given
        Long memberId = 1L;
        Long scheduleId = 100L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        MedicineSchedule existing = scheduleEffectiveFrom(scheduleId, targetMember, CLOSED_ALARM, today().minusDays(3));
        given(medicineScheduleRepository.findById(scheduleId)).willReturn(Optional.of(existing));

        // when
        MedicineScheduleChangeResponse response = medicineScheduleService.deleteSchedule(scheduleId, memberId);

        // then
        assertThat(existing.getEffectiveTo()).isEqualTo(today());
        assertThat(response.effectiveFromDate()).isEqualTo(today().plusDays(1));
    }

    @Test
    @DisplayName("아직 인증 가능 시간이 남은 시각으로 스케줄을 생성하면 오늘부터 적용하고 현재 revision을 반환한다")
    void 아직_인증_가능한_시각으로_스케줄을_생성하면_오늘부터_적용한다() {
        // given
        Long memberId = 1L;
        Member targetMember = seniorWithId(memberId);
        Member actor = Member.createMember(MemberType.GUARDIAN, "방장", "01099998888");
        given(memberUtil.getCurrentMember()).willReturn(actor);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        given(medicineRepository.findByItemName("타이레놀")).willReturn(Optional.of(mock(Medicine.class)));
        givenSavedScheduleId(1L);

        // when
        MedicineScheduleIdResponse response = medicineScheduleService.createSchedule(
                createRequest("23:59"), memberId);

        // then
        ArgumentCaptor<MedicineSchedule> scheduleCaptor = ArgumentCaptor.forClass(MedicineSchedule.class);
        then(medicineScheduleRepository).should().save(scheduleCaptor.capture());
        assertThat(scheduleCaptor.getValue().isEffectiveOn(today())).isTrue();
        assertThat(response.medicineScheduleId()).isEqualTo(1L);
        assertThat(response.scheduleRevision()).isEqualTo(targetMember.getMedicationAlarmRevision()).isEqualTo(1);
        assertThat(response.effectiveFromDate()).isEqualTo(today());
        ArgumentCaptor<FcmSendDto> messages = ArgumentCaptor.forClass(FcmSendDto.class);
        then(fcmService).should(times(2)).sendMessageToUser(
                org.mockito.ArgumentMatchers.eq(memberId), messages.capture());
        assertThat(messages.getAllValues().getFirst().notificationType())
                .isEqualTo(NotificationType.MEDICATION_SCHEDULE_CREATED);
        assertThat(messages.getAllValues().getFirst().title())
                .isEqualTo("약 알람이 생성되었습니다.");
        assertThat(messages.getAllValues().getFirst().content()).isNull();
        assertThat(messages.getAllValues().getFirst().actorDisplayName()).isEqualTo("방장");
        assertThat(messages.getAllValues().getFirst().effectiveFromDate())
                .isEqualTo(today().toString());
        assertThat(messages.getAllValues().get(1).notificationType())
                .isEqualTo(NotificationType.MEDICATION_SCHEDULE_SYNC);
    }

    @Test
    @DisplayName("2.5정과 1정으로 알람을 생성하면 복용량을 자르지 않고 저장해 상세 조회에 2.5정과 총 3.5정을 반환한다")
    void 반_알약_복용량으로_알람을_생성하면_그대로_저장한다() {
        // given
        Long memberId = 1L;
        Member targetMember = seniorWithId(memberId);
        Member actor = Member.createMember(MemberType.GUARDIAN, "방장", "01099998888");
        given(memberUtil.getCurrentMember()).willReturn(actor);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        given(medicineRepository.findByItemName("타이레놀")).willReturn(Optional.of(mock(Medicine.class)));
        given(medicineRepository.findByItemName("비타민")).willReturn(Optional.of(mock(Medicine.class)));
        givenSavedScheduleId(1L);
        CreateMedicineScheduleRequest request = new CreateMedicineScheduleRequest(
                "23:59",
                List.of(new CreateMedicineScheduleRequest.CategoryItem(
                        "아침약",
                        List.of(new CreateMedicineScheduleRequest.MedicineItem("타이레놀", 2.5, null, null, null),
                                new CreateMedicineScheduleRequest.MedicineItem("비타민", 1.0, null, null, null)))));

        // when
        medicineScheduleService.createSchedule(request, memberId);

        // then
        ArgumentCaptor<MedicineSchedule> scheduleCaptor = ArgumentCaptor.forClass(MedicineSchedule.class);
        then(medicineScheduleRepository).should().save(scheduleCaptor.capture());
        MedicineScheduleDetailResponse detail = MedicineScheduleDetailResponse.from(scheduleCaptor.getValue());
        assertThat(detail.categories().getFirst().medicines())
                .extracting(MedicineScheduleDetailResponse.MedicineItem::dose)
                .containsExactly(2.5, 1.0);
        assertThat(detail.categories().getFirst().countSum()).isEqualTo(3.5);
        assertThat(detail.totalCount()).isEqualTo(3.5);
    }

    @Test
    @DisplayName("인증 가능 시간이 이미 지난 시각으로 스케줄을 생성하면 내일부터 적용한다")
    void 인증_가능_시간이_지난_시각으로_스케줄을_생성하면_내일부터_적용한다() {
        // given
        Long memberId = 1L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        given(medicineRepository.findByItemName("타이레놀")).willReturn(Optional.of(mock(Medicine.class)));
        givenSavedScheduleId(1L);

        // when
        MedicineScheduleIdResponse response = medicineScheduleService.createSchedule(
                createRequest("00:00"), memberId);

        // then
        ArgumentCaptor<MedicineSchedule> scheduleCaptor = ArgumentCaptor.forClass(MedicineSchedule.class);
        then(medicineScheduleRepository).should().save(scheduleCaptor.capture());
        assertThat(scheduleCaptor.getValue().isEffectiveOn(today())).isFalse();
        assertThat(scheduleCaptor.getValue().isEffectiveOn(today().plusDays(1))).isTrue();
        assertThat(response.effectiveFromDate()).isEqualTo(today().plusDays(1));
    }

    @Test
    @DisplayName("현재 알람이 5개면 새 알람을 생성한다")
    void 현재_알람이_5개면_새_알람을_생성한다() {
        // given
        Long memberId = 1L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        given(medicineScheduleRepository.countByMemberAndStatusAndEffectiveToIsNull(targetMember, Status.ACTIVE))
                .willReturn(5L);
        given(medicineRepository.findByItemName("타이레놀")).willReturn(Optional.of(mock(Medicine.class)));
        givenSavedScheduleId(6L);

        // when
        MedicineScheduleIdResponse response = medicineScheduleService.createSchedule(
                createRequest("23:59"), memberId);

        // then
        assertThat(response.medicineScheduleId()).isEqualTo(6L);
    }

    @Test
    @DisplayName("현재 알람이 이미 6개면 새 알람 생성을 거부하고 저장·알림을 하지 않는다")
    void 현재_알람이_6개면_새_알람_생성을_거부한다() {
        // given
        Long memberId = 1L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        given(medicineScheduleRepository.countByMemberAndStatusAndEffectiveToIsNull(targetMember, Status.ACTIVE))
                .willReturn(6L);

        // when & then
        assertThatThrownBy(() -> medicineScheduleService.createSchedule(createRequest("23:59"), memberId))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("최대 6개");
        then(medicineScheduleRepository).should(never()).save(any(MedicineSchedule.class));
        then(fcmService).shouldHaveNoInteractions();
        assertThat(targetMember.getMedicationAlarmRevision()).isZero();
    }

    @Test
    @DisplayName("같은 시각의 알람이 이미 있으면 새 알람 생성을 409로 거부하고 저장·알림을 하지 않는다")
    void 같은_시각의_알람이_이미_있으면_새_알람_생성을_409로_거부한다() {
        // given
        Long memberId = 1L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        given(medicineScheduleRepository.existsByMemberAndStatusAndAlarmTimeAndEffectiveToIsNull(
                targetMember, Status.ACTIVE, LocalTime.of(23, 59))).willReturn(true);

        // when & then
        assertThatThrownBy(() -> medicineScheduleService.createSchedule(createRequest("23:59"), memberId))
                .isInstanceOf(BusinessException.class)
                .extracting(thrown -> ((BusinessException) thrown).getErrorCode())
                .isEqualTo(ErrorCode.MEDICINE_SCHEDULE_TIME_DUPLICATED);
        then(medicineScheduleRepository).should(never()).save(any(MedicineSchedule.class));
        then(fcmService).shouldHaveNoInteractions();
        assertThat(targetMember.getMedicationAlarmRevision()).isZero();
    }

    @Test
    @DisplayName("알람이 6개여도 같은 시각이면 개수 초과 400이 아니라 중복 409로 거부한다")
    void 알람이_6개여도_같은_시각이면_중복_409로_거부한다() {
        // given
        Long memberId = 1L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        // 중복 검사가 먼저면 개수는 조회되지 않는다. 순서가 뒤집히면 이 6개 때문에 400이 나가 테스트가 깨진다.
        lenient().when(medicineScheduleRepository.countByMemberAndStatusAndEffectiveToIsNull(
                targetMember, Status.ACTIVE)).thenReturn(6L);
        given(medicineScheduleRepository.existsByMemberAndStatusAndAlarmTimeAndEffectiveToIsNull(
                targetMember, Status.ACTIVE, LocalTime.of(23, 59))).willReturn(true);

        // when & then
        assertThatThrownBy(() -> medicineScheduleService.createSchedule(createRequest("23:59"), memberId))
                .isInstanceOf(BusinessException.class)
                .extracting(thrown -> ((BusinessException) thrown).getErrorCode())
                .isEqualTo(ErrorCode.MEDICINE_SCHEDULE_TIME_DUPLICATED);
    }

    @Test
    @DisplayName("다른 알람과 같은 시각으로 수정하면 409로 거부하고 기존 버전을 마감하지 않는다")
    void 다른_알람과_같은_시각으로_수정하면_409로_거부하고_기존_버전을_마감하지_않는다() {
        // given
        Long memberId = 1L;
        Long scheduleId = 100L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        MedicineSchedule existing = scheduleEffectiveFrom(scheduleId, targetMember, OPEN_ALARM, today().minusDays(5));
        given(medicineScheduleRepository.findByIdAndStatusWithDetails(scheduleId, Status.ACTIVE))
                .willReturn(Optional.of(existing));
        given(medicineScheduleRepository.existsByMemberAndStatusAndAlarmTimeAndEffectiveToIsNull(
                targetMember, Status.ACTIVE, LocalTime.of(9, 0))).willReturn(true);

        // when & then
        assertThatThrownBy(() -> medicineScheduleService.updateSchedule(scheduleId, updateRequest("09:00"), memberId))
                .isInstanceOf(BusinessException.class)
                .extracting(thrown -> ((BusinessException) thrown).getErrorCode())
                .isEqualTo(ErrorCode.MEDICINE_SCHEDULE_TIME_DUPLICATED);
        assertThat(existing.getEffectiveTo()).isNull();
        assertThat(existing.getAlarmTime()).isEqualTo(OPEN_ALARM);
        then(medicineScheduleRepository).should(never()).save(any(MedicineSchedule.class));
        then(fcmService).shouldHaveNoInteractions();
        assertThat(targetMember.getMedicationAlarmRevision()).isZero();
    }

    @Test
    @DisplayName("같은 시각 알람이 이미 둘 있어도 시각을 그대로 두고 약만 수정하면 허용한다")
    void 같은_시각_알람이_이미_둘_있어도_시각을_그대로_두고_약만_수정하면_허용한다() {
        // given: 이 규칙 전에 저장된 같은 시각 알람이 하나 더 있다
        Long memberId = 1L;
        Long scheduleId = 100L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        MedicineSchedule existing = scheduleEffectiveFrom(scheduleId, targetMember, OPEN_ALARM, today().minusDays(5));
        given(medicineScheduleRepository.findByIdAndStatusWithDetails(scheduleId, Status.ACTIVE))
                .willReturn(Optional.of(existing));
        // 시각이 그대로면 중복을 조회하지 않는다. 조회하면 이 true 때문에 409가 나 테스트가 깨진다.
        lenient().when(medicineScheduleRepository.existsByMemberAndStatusAndAlarmTimeAndEffectiveToIsNull(
                targetMember, Status.ACTIVE, OPEN_ALARM)).thenReturn(true);
        given(medicineRepository.findByItemName("타이레놀")).willReturn(Optional.of(mock(Medicine.class)));
        givenProvedToday(existing, false);
        givenSavedScheduleId(101L);

        // when
        MedicineScheduleIdResponse response = medicineScheduleService.updateSchedule(
                scheduleId, updateRequest("23:59"), memberId);

        // then
        assertThat(response.medicineScheduleId()).isEqualTo(101L);
        assertThat(response.effectiveFromDate()).isEqualTo(today());
    }

    @Test
    @DisplayName("내일 시작하는 스케줄을 수정하면 같은 버전에만 반영하고 시작일을 유지한다")
    void 내일_시작하는_스케줄을_수정하면_같은_버전에만_반영하고_시작일을_유지한다() {
        // given
        Long memberId = 1L;
        Long scheduleId = 100L;
        Member targetMember = seniorWithId(memberId);
        MedicineSchedule pending = scheduleEffectiveFrom(
                scheduleId, targetMember, LocalTime.of(8, 0), today().plusDays(1));
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        given(medicineScheduleRepository.findByIdAndStatusWithDetails(scheduleId, Status.ACTIVE))
                .willReturn(Optional.of(pending));
        given(medicineRepository.findByItemName("타이레놀")).willReturn(Optional.of(mock(Medicine.class)));

        // when
        MedicineScheduleIdResponse response = medicineScheduleService.updateSchedule(
                scheduleId, updateRequest("09:00"), memberId);

        // then
        assertThat(pending.getEffectiveFrom()).isEqualTo(today().plusDays(1));
        assertThat(pending.getEffectiveTo()).isNull();
        assertThat(pending.getAlarmTime()).isEqualTo(LocalTime.of(9, 0));
        assertThat(response.medicineScheduleId()).isEqualTo(scheduleId);
        assertThat(response.scheduleRevision()).isEqualTo(targetMember.getMedicationAlarmRevision()).isEqualTo(1);
        assertThat(response.effectiveFromDate()).isEqualTo(today().plusDays(1));
        then(medicineScheduleRepository).should(never()).save(any(MedicineSchedule.class));
    }

    @Test
    @DisplayName("내일 시작하는 스케줄을 삭제하면 오늘과 내일 모두에 노출하지 않는다")
    void 내일_시작하는_스케줄을_삭제하면_오늘과_내일_모두에_노출하지_않는다() {
        // given
        Long memberId = 1L;
        Long scheduleId = 100L;
        Member targetMember = seniorWithId(memberId);
        MedicineSchedule pending = scheduleEffectiveFrom(
                scheduleId, targetMember, LocalTime.of(8, 0), today().plusDays(1));
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        given(medicineScheduleRepository.findById(scheduleId)).willReturn(Optional.of(pending));

        // when
        MedicineScheduleChangeResponse response = medicineScheduleService.deleteSchedule(scheduleId, memberId);

        // then
        assertThat(pending.getEffectiveTo()).isEqualTo(today().minusDays(1));
        assertThat(pending.isEffectiveOn(today())).isFalse();
        assertThat(pending.isEffectiveOn(today().plusDays(1))).isFalse();
        assertThat(response.scheduleRevision()).isEqualTo(targetMember.getMedicationAlarmRevision()).isEqualTo(1);
    }

    @Test
    @DisplayName("복약 홈을 조회하면 오늘 유효한 버전만 반환한다")
    void 복약_홈을_조회하면_오늘_유효한_버전만_반환한다() {
        // given
        Long memberId = 1L;
        Member targetMember = seniorWithId(memberId);
        MedicineSchedule todaySchedule = scheduleEffectiveFrom(
                100L, targetMember, LocalTime.of(8, 0), today().minusDays(3));
        todaySchedule.closeAsOf(today());
        given(memberRepository.findById(memberId)).willReturn(Optional.of(targetMember));
        given(medicineScheduleRepository.findEffectiveByMemberAndDateWithDetails(
                targetMember, Status.ACTIVE, today())).willReturn(List.of(todaySchedule));

        // when
        MedicineHomeResponse response = medicineScheduleService.getHomeSchedules(memberId);

        // then
        assertThat(response.medicineSchedules()).extracting(MedicineHomeResponse.ScheduleItem::medicineScheduleId)
                .containsExactly(100L);
    }

    @Test
    @DisplayName("다음 날 복용분을 이미 인증했으면 자정 전 스케줄 수정은 예외가 발생하고 버전을 바꾸지 않는다")
    void 다음_날_복용분을_인증했으면_자정_전_스케줄_수정은_예외가_발생한다() {
        // given: 23:50에 다음 날 00:10 알람을 미리 인증해 둔 상태(LLD-0101)
        Long memberId = 1L;
        Long scheduleId = 100L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        MedicineSchedule existing = scheduleEffectiveFrom(
                scheduleId, targetMember, LocalTime.of(0, 10), today().minusDays(5));
        given(medicineScheduleRepository.findByIdAndStatusWithDetails(scheduleId, Status.ACTIVE))
                .willReturn(Optional.of(existing));
        given(medicationProofRepository.existsByMemberAndVerifiedDateAfter(targetMember, today()))
                .willReturn(true);

        // when & then
        assertThatThrownBy(() -> medicineScheduleService.updateSchedule(scheduleId, updateRequest("09:00"), memberId))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("자정이 지난 뒤");
        assertThat(existing.isCurrent()).isTrue();
        then(medicineScheduleRepository).should(never()).save(any());
        then(fcmService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("다음 날 복용분을 이미 인증했으면 자정 전 스케줄 삭제는 예외가 발생하고 마감하지 않는다")
    void 다음_날_복용분을_인증했으면_자정_전_스케줄_삭제는_예외가_발생한다() {
        // given
        Long memberId = 1L;
        Long scheduleId = 100L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        MedicineSchedule existing = scheduleEffectiveFrom(
                scheduleId, targetMember, LocalTime.of(0, 10), today().minusDays(5));
        given(medicineScheduleRepository.findById(scheduleId)).willReturn(Optional.of(existing));
        given(medicationProofRepository.existsByMemberAndVerifiedDateAfter(targetMember, today()))
                .willReturn(true);

        // when & then
        assertThatThrownBy(() -> medicineScheduleService.deleteSchedule(scheduleId, memberId))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("자정이 지난 뒤");
        assertThat(existing.isCurrent()).isTrue();
        then(fcmService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("다음 날 복용분을 이미 인증했으면 자정 전 스케줄 등록은 예외가 발생하고 저장하지 않는다")
    void 다음_날_복용분을_인증했으면_자정_전_스케줄_등록은_예외가_발생한다() {
        // given: 다음 날 일정이 하나뿐일 때 미리 인증해 완주 보너스를 받은 상태. 일정을 더하면 보너스가 다시 나간다.
        Long memberId = 1L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        given(medicationProofRepository.existsByMemberAndVerifiedDateAfter(targetMember, today())).willReturn(true);

        // when & then
        assertThatThrownBy(() -> medicineScheduleService.createSchedule(createRequest("08:00"), memberId))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("자정이 지난 뒤");
        then(medicineScheduleRepository).should(never()).save(any());
        then(fcmService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("자정 뒤에 전날 분을 인증한 23시 50분 알람을 수정하면 막지 않고 오늘부터 새 버전을 적용한다")
    void 자정_뒤에_전날_분을_인증한_알람을_수정하면_오늘부터_새_버전을_적용한다() {
        // given: 00:15에 어제 23:50 알람을 인증해 둔 상태다(복용 기준일 = 어제). 오늘 23:50 알람은 아직 안 끝났다.
        fixClockAt(today().atTime(0, 15));
        Long memberId = 1L;
        Long scheduleId = 100L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        MedicineSchedule existing = scheduleEffectiveFrom(
                scheduleId, targetMember, LocalTime.of(23, 50), today().minusDays(5));
        given(medicineScheduleRepository.findByIdAndStatusWithDetails(scheduleId, Status.ACTIVE))
                .willReturn(Optional.of(existing));
        given(medicineRepository.findByItemName("타이레놀")).willReturn(Optional.of(mock(Medicine.class)));
        // 오늘 끝났는지는 오늘 날짜 인증으로만 본다. 어제 날짜로 조회하면 엄격한 스텁이 실패한다.
        givenProvedToday(existing, false);
        givenSavedScheduleId(101L);

        // when
        MedicineScheduleIdResponse response = medicineScheduleService.updateSchedule(
                scheduleId, updateRequest("09:00"), memberId);

        // then: 옛 버전은 어제까지 유효해 어제 인증이 그대로 남는다.
        assertThat(existing.getEffectiveTo()).isEqualTo(today().minusDays(1));
        assertThat(existing.isEffectiveOn(today().minusDays(1))).isTrue();
        assertThat(response.effectiveFromDate()).isEqualTo(today());
        then(medicationProofRepository).should().existsByMemberAndVerifiedDateAfter(targetMember, today());
    }

    @Test
    @DisplayName("전날 밤에 미리 인증한 0시 10분 알람을 자정 뒤에 수정하면 막지 않고 끝난 알람으로 보아 내일부터 적용한다")
    void 전날_밤에_미리_인증한_알람을_자정_뒤에_수정하면_내일부터_적용한다() {
        // given: 어제 23:50에 오늘 0시 10분 분을 인증했다(복용 기준일 = 오늘). 00:20은 아직 인증 가능 시간 안이다.
        fixClockAt(today().atTime(0, 20));
        Long memberId = 1L;
        Long scheduleId = 100L;
        Member targetMember = seniorWithId(memberId);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        MedicineSchedule existing = scheduleEffectiveFrom(
                scheduleId, targetMember, LocalTime.of(0, 10), today().minusDays(5));
        given(medicineScheduleRepository.findByIdAndStatusWithDetails(scheduleId, Status.ACTIVE))
                .willReturn(Optional.of(existing));
        given(medicineRepository.findByItemName("타이레놀")).willReturn(Optional.of(mock(Medicine.class)));
        givenProvedToday(existing, true);
        givenSavedScheduleId(101L);

        // when
        MedicineScheduleIdResponse response = medicineScheduleService.updateSchedule(
                scheduleId, updateRequest("09:00"), memberId);

        // then: 오늘 분 인증이 남은 옛 버전은 오늘까지 유효하다.
        assertThat(existing.getEffectiveTo()).isEqualTo(today());
        assertThat(existing.isEffectiveOn(today())).isTrue();
        assertThat(response.effectiveFromDate()).isEqualTo(today().plusDays(1));
    }

    @Test
    @DisplayName("이미 종료된 과거 버전을 수정하면 예외가 발생한다")
    void 종료된_과거_버전_수정_시_예외가_발생한다() {
        // given
        Long memberId = 1L;
        Long scheduleId = 100L;
        Member targetMember = mock(Member.class);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        given(targetMember.getId()).willReturn(memberId);

        MedicineSchedule closed = scheduleEffectiveFrom(
                scheduleId, targetMember, LocalTime.of(8, 0), today().minusDays(10));
        ReflectionTestUtils.setField(closed, "effectiveTo", today().minusDays(5));
        given(medicineScheduleRepository.findByIdAndStatusWithDetails(scheduleId, Status.ACTIVE))
                .willReturn(Optional.of(closed));

        // when & then
        assertThatThrownBy(() -> medicineScheduleService.updateSchedule(scheduleId, updateRequest("09:00"), memberId))
                .isInstanceOf(BusinessException.class);
        then(fcmService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("이미 종료된 과거 버전을 삭제하면 예외가 발생한다")
    void 종료된_과거_버전_삭제_시_예외가_발생한다() {
        // given
        Long memberId = 1L;
        Long scheduleId = 100L;
        Member targetMember = mock(Member.class);
        given(memberRepository.findByIdForUpdate(memberId)).willReturn(Optional.of(targetMember));
        given(targetMember.getId()).willReturn(memberId);

        MedicineSchedule closed = scheduleEffectiveFrom(
                scheduleId, targetMember, LocalTime.of(8, 0), today().minusDays(10));
        ReflectionTestUtils.setField(closed, "effectiveTo", today().minusDays(5));
        given(medicineScheduleRepository.findById(scheduleId)).willReturn(Optional.of(closed));

        // when & then
        assertThatThrownBy(() -> medicineScheduleService.deleteSchedule(scheduleId, memberId))
                .isInstanceOf(BusinessException.class);
        then(fcmService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("월별 달성률은 그날 유효했던 스케줄 수를 분모로 계산해 스케줄 시작 전 날짜는 0으로 나온다")
    void 월별_달성률은_날짜별_유효_스케줄_수를_분모로_계산한다() {
        // given: 31일인 지난달의 15일부터 유효한 스케줄 1개, 15일에 인증 1건
        Long memberId = 1L;
        YearMonth month = pastMonthWith31Days();
        Member targetMember = mock(Member.class);
        given(memberUtil.getCurrentMember()).willReturn(Member.createMember(MemberType.SENIOR, "시니어", "01012345678"));
        given(memberRepository.findById(memberId)).willReturn(Optional.of(targetMember));
        given(targetMember.getId()).willReturn(memberId);

        MedicineSchedule schedule = scheduleEffectiveFrom(1L, targetMember, LocalTime.of(8, 0), month.atDay(15));

        MedicationProof proof = mock(MedicationProof.class);
        given(proof.getMedicineSchedule()).willReturn(schedule);
        given(proof.getVerifiedDate()).willReturn(month.atDay(15));

        given(medicineScheduleRepository.findEffectiveByMemberAndDateRange(any(), any(), any(), any()))
                .willReturn(List.of(schedule));
        given(medicationProofRepository.findByMemberIdAndDateRange(anyLong(), any(), any()))
                .willReturn(List.of(proof));

        // when
        MedicineMonthlyResponse response = medicineScheduleService.getMonthlyStats(
                month.getYear(), month.getMonthValue(), memberId);

        // then
        List<Double> rates = response.monthlyGoalRates();
        assertThat(rates).hasSize(31);
        assertThat(rates.get(0)).isEqualTo(0.0);   // 1일: 스케줄 시작 전 → 분모 0 → 0.0
        assertThat(rates.get(14)).isEqualTo(1.0);  // 15일: 유효 1개 중 1개 인증 → 1.0
        assertThat(rates.get(15)).isEqualTo(0.0);  // 16일: 유효 1개, 인증 0 → 0.0
    }

    @Test
    @DisplayName("유효하지 않은 스케줄의 인증은 해당 날짜 달성률에 반영하지 않는다")
    void 유효하지_않은_스케줄의_인증은_달성률에서_제외한다() {
        // given
        Long memberId = 1L;
        YearMonth month = pastMonthWith31Days();
        Member targetMember = mock(Member.class);
        given(memberUtil.getCurrentMember()).willReturn(Member.createMember(MemberType.SENIOR, "시니어", "01012345678"));
        given(memberRepository.findById(memberId)).willReturn(Optional.of(targetMember));
        given(targetMember.getId()).willReturn(memberId);

        MedicineSchedule oldSchedule = scheduleEffectiveFrom(
                1L, targetMember, LocalTime.of(8, 0), month.atDay(1));
        ReflectionTestUtils.setField(oldSchedule, "effectiveTo", month.atDay(14));
        MedicineSchedule currentSchedule = scheduleEffectiveFrom(
                2L, targetMember, LocalTime.of(8, 0), month.atDay(15));

        MedicationProof proof = mock(MedicationProof.class);
        given(proof.getMedicineSchedule()).willReturn(oldSchedule);
        given(proof.getVerifiedDate()).willReturn(month.atDay(15));

        given(medicineScheduleRepository.findEffectiveByMemberAndDateRange(any(), any(), any(), any()))
                .willReturn(List.of(oldSchedule, currentSchedule));
        given(medicationProofRepository.findByMemberIdAndDateRange(anyLong(), any(), any()))
                .willReturn(List.of(proof));

        // when
        MedicineMonthlyResponse response = medicineScheduleService.getMonthlyStats(
                month.getYear(), month.getMonthValue(), memberId);

        // then
        assertThat(response.monthlyGoalRates().get(14)).isEqualTo(0.0);
    }

    @Test
    @DisplayName("보호자가 다음 달 약 복용 월간 현황을 조회하면 GOAL_FUTURE_MONTH_NOT_ALLOWED 예외가 발생한다")
    void 보호자가_다음_달_약_복용_월간을_조회하면_예외가_발생한다() {
        // given
        YearMonth nextMonth = YearMonth.now(ZoneId.of("Asia/Seoul")).plusMonths(1);
        given(memberUtil.getCurrentMember()).willReturn(Member.createMember(MemberType.GUARDIAN, "보호자", "01099998888"));

        // when & then
        assertThatThrownBy(() -> medicineScheduleService.getMonthlyStats(
                nextMonth.getYear(), nextMonth.getMonthValue(), 1L))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.GOAL_FUTURE_MONTH_NOT_ALLOWED);
        then(memberRepository).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("보호자가 이번 달 약 복용 월간 현황을 조회하면 달성률을 반환한다")
    void 보호자가_이번_달_약_복용_월간을_조회하면_달성률을_반환한다() {
        // given
        Long memberId = 1L;
        YearMonth thisMonth = YearMonth.now(ZoneId.of("Asia/Seoul"));
        Member targetMember = mock(Member.class);
        given(memberUtil.getCurrentMember()).willReturn(Member.createMember(MemberType.GUARDIAN, "보호자", "01099998888"));
        given(memberRepository.findById(memberId)).willReturn(Optional.of(targetMember));
        given(targetMember.getId()).willReturn(memberId);

        // when
        MedicineMonthlyResponse response = medicineScheduleService.getMonthlyStats(
                thisMonth.getYear(), thisMonth.getMonthValue(), memberId);

        // then
        assertThat(response.monthlyGoalRates()).hasSize(thisMonth.lengthOfMonth());
    }

    @Test
    @DisplayName("시니어가 다음 달 약 복용 월간 현황을 조회하면 달성률을 반환한다")
    void 시니어가_다음_달_약_복용_월간을_조회하면_달성률을_반환한다() {
        // given
        YearMonth nextMonth = YearMonth.now(ZoneId.of("Asia/Seoul")).plusMonths(1);
        Member senior = Member.createMember(MemberType.SENIOR, "시니어", "01012345678");
        ReflectionTestUtils.setField(senior, "id", 1L);
        given(memberUtil.getCurrentMember()).willReturn(senior);
        given(memberRepository.findById(1L)).willReturn(Optional.of(senior));

        // when
        MedicineMonthlyResponse response = medicineScheduleService.getMonthlyStats(
                nextMonth.getYear(), nextMonth.getMonthValue(), null);

        // then
        assertThat(response.monthlyGoalRates()).hasSize(nextMonth.lengthOfMonth());
    }

    /** 오늘이 속한 달보다 앞서고 31일까지 있는 가장 가까운 달(이번 달 기준 최대 2개월 전). */
    private YearMonth pastMonthWith31Days() {
        YearMonth month = YearMonth.now(ZoneId.of("Asia/Seoul")).minusMonths(1);
        while (month.lengthOfMonth() != 31) {
            month = month.minusMonths(1);
        }
        return month;
    }
}
