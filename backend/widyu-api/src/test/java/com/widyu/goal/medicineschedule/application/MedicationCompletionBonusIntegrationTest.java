package com.widyu.goal.medicineschedule.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.widyu.auth.repository.RefreshTokenRepository;
import com.widyu.auth.repository.TemporaryMemberRepository;
import com.widyu.fcm.application.FcmTransport;
import com.widyu.fcm.repository.FcmNotificationRepository;
import com.widyu.fcm.repository.FcmOutboxRepository;
import com.widyu.global.util.MemberUtil;
import com.widyu.goal.medicineschedule.dto.response.MedicationProofResponse;
import com.widyu.goal.medicineschedule.repository.MedicationProofRepository;
import com.widyu.goal.medicineschedule.repository.MedicineScheduleRepository;
import com.widyu.medicine.MedicationProof;
import com.widyu.medicine.MedicineSchedule;
import com.widyu.member.Family;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.PointHistory;
import com.widyu.member.SeniorProfile;
import com.widyu.member.application.SeniorProfileService;
import com.widyu.member.repository.FamilyRepository;
import com.widyu.member.repository.MemberRepository;
import com.widyu.member.repository.PointHistoryRepository;
import com.widyu.member.repository.SeniorProfileRepository;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * 완주 보너스 하루 1회(#940, LLD-0038 §11)를 실제 저장소와 포인트 서비스로 확인한다.
 * 첫 인증이 남긴 보너스 이력을 두 번째 판정이 실제로 읽는지는 단위 테스트로는 보이지 않는다.
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "firebase.config-path=/dev/null",
        "s3.credentials.access-key=test",
        "s3.credentials.secret-key=test",
        "s3.region.statics=ap-northeast-2",
        "s3.bucket-name=test-bucket",
        "coolsms.api-key=test",
        "coolsms.api-secret=test",
        "coolsms.api-url=https://api.coolsms.co.kr",
        "coolsms.from-phone-number=01000000000",
        "coolsms.verification-code-length=6",
        "coolsms.verification-code-ttl=300",
        "coolsms.message-template=인증번호: {code}"
})
class MedicationCompletionBonusIntegrationTest {

    @Autowired private MedicationProofTransactionService transactionService;
    @Autowired private MedicationProofRepository proofs;
    @Autowired private MedicineScheduleRepository schedules;
    @Autowired private MemberRepository members;
    @Autowired private FamilyRepository families;
    @Autowired private SeniorProfileRepository profiles;
    @Autowired private PointHistoryRepository histories;
    @Autowired private SeniorProfileService seniorProfileService;
    @Autowired private FcmNotificationRepository notifications;
    @Autowired private FcmOutboxRepository outbox;

    @MockBean private FcmTransport fcmTransport;
    @MockBean private MemberUtil memberUtil;
    @MockBean private TemporaryMemberRepository temporaryMemberRepository;
    @MockBean private RefreshTokenRepository refreshTokenRepository;
    @MockBean private S3Client s3Client;
    @MockBean private net.bramp.ffmpeg.FFmpeg ffmpeg;
    @MockBean private net.bramp.ffmpeg.FFprobe ffprobe;

    @AfterEach
    void 정리한다() {
        outbox.deleteAll();
        notifications.deleteAll();
        histories.deleteAll();
        proofs.deleteAll();
        schedules.deleteAll();
        profiles.deleteAll();
        families.deleteAll();
        members.deleteAll();
    }

    @Test
    @DisplayName("완주 보너스를 받은 날 일정을 추가해 다시 모두 인증하면 두 번째 인증은 10포인트만 적립한다")
    void 보너스를_받은_날_일정을_추가해_다시_채우면_10포인트만_적립한다() {
        // given: 알람 ±30분 창 안에서 인증해야 하므로 지금 시각의 일정을 쓴다. 두 인증 사이에 날짜가 바뀌면 안 된다.
        LocalTime now = LocalTime.now().truncatedTo(ChronoUnit.MINUTES);
        assumeTrue(now.isAfter(LocalTime.of(0, 31)) && now.isBefore(LocalTime.of(23, 29)));
        LocalDate today = LocalDate.now();
        Member senior = seniorWithProfile();
        long startingPoints = points(senior);
        MedicineSchedule first = schedules.save(MedicineSchedule.create(senior, now, today));

        // when: 오늘 하나뿐인 일정을 인증한다.
        MedicationProofResponse firstResponse =
                transactionService.verifyMedication(senior.getId(), first.getId(), List.of());

        // then: 인증 10P와 완주 보너스 20P를 받는다.
        assertThat(firstResponse.earnedPoints()).isEqualTo(30L);

        // when: 같은 날 일정을 하나 더 등록하고(당일 적용) 그 일정도 인증해 오늘 일정을 다시 모두 채운다.
        MedicineSchedule added = schedules.save(MedicineSchedule.create(senior, now.minusMinutes(1), today));
        MedicationProofResponse secondResponse =
                transactionService.verifyMedication(senior.getId(), added.getId(), List.of());

        // then: 보너스는 날짜별 한 번이라 10P만 더해져 하루 합계가 40P다.
        assertThat(secondResponse.earnedPoints()).isEqualTo(10L);
        assertThat(points(senior)).isEqualTo(startingPoints + 40L);
        assertThat(histories.findAll()).extracting(PointHistory::getAmount)
                .containsExactlyInAnyOrder(30L, 10L);
        assertThat(histories.findAll()).extracting(PointHistory::getOperationKey)
                .contains("MEDICATION_BONUS:" + senior.getId() + ":" + today);
    }

    @Test
    @DisplayName("날짜별 보너스 키 이전에 인증 키로 보너스를 받은 날 일정을 추가해 다시 채우면 10포인트만 적립한다")
    void 옛_인증_키로_보너스를_받은_날_일정을_추가해_다시_채우면_10포인트만_적립한다() {
        // given: 배포 전에는 보너스를 받은 인증 한 건이 MEDICATION_PROOF:{인증 ID} 키에 30P로 남았다.
        LocalTime now = LocalTime.now().truncatedTo(ChronoUnit.MINUTES);
        assumeTrue(now.isAfter(LocalTime.of(0, 31)) && now.isBefore(LocalTime.of(23, 29)));
        LocalDate today = LocalDate.now();
        Member senior = seniorWithProfile();
        MedicineSchedule first = schedules.save(MedicineSchedule.create(senior, now, today));
        MedicationProof legacyProof = proofs.save(
                MedicationProof.create(first, senior, List.of(), LocalDateTime.now(), today));
        seniorProfileService.addGoalRewardPoints(senior.getId(), 30L, "약 복용 인증",
                "MEDICATION_PROOF:" + legacyProof.getId());
        long pointsBefore = points(senior);

        // when: 같은 날 일정을 추가하고 그 일정을 인증해 오늘 일정을 다시 모두 채운다.
        MedicineSchedule added = schedules.save(MedicineSchedule.create(senior, now.minusMinutes(1), today));
        MedicationProofResponse response =
                transactionService.verifyMedication(senior.getId(), added.getId(), List.of());

        // then
        assertThat(response.earnedPoints()).isEqualTo(10L);
        assertThat(points(senior)).isEqualTo(pointsBefore + 10L);
    }

    private Member seniorWithProfile() {
        Family family = families.save(Family.createFamily("F94002"));
        Member senior = members.save(Member.createMember(MemberType.SENIOR, "시니어", "01094000002"));
        profiles.save(SeniorProfile.createSeniorProfile(senior, family,
                "서울시 강남구", "I940002", LocalDate.of(1950, 1, 1)));
        return senior;
    }

    private long points(Member senior) {
        return profiles.findByMemberId(senior.getId()).orElseThrow().getPoints();
    }
}
