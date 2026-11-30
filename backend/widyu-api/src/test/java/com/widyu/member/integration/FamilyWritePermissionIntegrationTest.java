package com.widyu.member.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

import com.widyu.auth.dto.request.SeniorSignUpRequest;
import com.widyu.auth.repository.RefreshTokenRepository;
import com.widyu.auth.repository.TemporaryMemberRepository;
import com.widyu.fcm.application.FcmTransport;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.util.MemberUtil;
import com.widyu.goal.medicineschedule.controller.MedicineScheduleController;
import com.widyu.goal.medicineschedule.dto.request.CreateMedicineScheduleRequest;
import com.widyu.goal.medicineschedule.dto.request.UpdateMedicineScheduleRequest;
import com.widyu.goal.medicineschedule.dto.response.MedicineScheduleIdResponse;
import com.widyu.location.parentlocation.application.ParentLocationService;
import com.widyu.location.parentlocation.dto.request.ParentLocationCreateRequest;
import com.widyu.location.parentlocation.dto.request.ParentLocationUpdateRequest;
import com.widyu.location.parentlocation.repository.ParentLocationRepository;
import com.widyu.member.Family;
import com.widyu.member.FamilyMembership;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.SeniorProfile;
import com.widyu.member.repository.FamilyMembershipRepository;
import com.widyu.member.repository.FamilyRepository;
import com.widyu.member.repository.MemberRepository;
import com.widyu.member.repository.SeniorProfileRepository;
import com.widyu.mypage.application.GuardianMyPageCommandService;
import com.widyu.parentlocation.LocationType;
import com.widyu.parentlocation.ParentLocation;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * 가족 보호자 쓰기 권한(LLD-0197)을 실제 서비스와 H2로 확인한다. 부모님 추가, 안심구역 쓰기는 방장만,
 * 약 복용 쓰기는 가족 보호자 모두다. 각 테스트는 테스트 트랜잭션 안에서 돌고 끝나면 되돌린다.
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
@Transactional
@DisplayName("가족 보호자 쓰기 권한 통합 테스트")
class FamilyWritePermissionIntegrationTest {

    @MockBean private FcmTransport fcmTransport;
    @MockBean private MemberUtil memberUtil;
    @MockBean private TemporaryMemberRepository temporaryMemberRepository;
    @MockBean private RefreshTokenRepository refreshTokenRepository;
    @MockBean private S3Client s3Client;
    @MockBean private net.bramp.ffmpeg.FFmpeg ffmpeg;
    @MockBean private net.bramp.ffmpeg.FFprobe ffprobe;

    @Autowired private GuardianMyPageCommandService guardianMyPageCommandService;
    @Autowired private ParentLocationService parentLocationService;
    @Autowired private MedicineScheduleController medicineScheduleController;
    @Autowired private MemberRepository memberRepository;
    @Autowired private FamilyRepository familyRepository;
    @Autowired private SeniorProfileRepository seniorProfileRepository;
    @Autowired private FamilyMembershipRepository familyMembershipRepository;
    @Autowired private ParentLocationRepository parentLocationRepository;
    @Autowired private EntityManager entityManager;

    @Test
    @DisplayName("방장이 아닌 보호자가 부모님 추가와 안심구역 추가, 편집, 삭제를 하면 403 예외가 발생한다")
    void 방장이_아닌_보호자는_부모님_추가와_안심구역을_바꿀_수_없다() {
        // given
        Family family = familyRepository.save(Family.createFamily("PW0001"));
        Member senior = saveSenior(family, "01710000001", "PWI0001");
        saveGuardian(family, "01720000001", true);
        Member member = saveGuardian(family, "01720000002", false);
        ParentLocation place = parentLocationRepository.save(otherPlace(senior));
        flushAndClear();
        given(memberUtil.getCurrentMember()).willReturn(member);

        // when / then
        assertForbidden(() -> guardianMyPageCommandService.addSenior(newSenior("01710000002", "PWI0002")));
        assertForbidden(() -> parentLocationService.create(createPlace(senior.getId(), "서울 종로구 2")));
        assertForbidden(() -> parentLocationService.update(place.getId(), updatePlace(senior.getId())));
        assertForbidden(() -> parentLocationService.delete(senior.getId(), place.getId()));
    }

    @Test
    @DisplayName("방장이 부모님 추가와 안심구역 추가, 편집, 삭제를 하면 반영된다")
    void 방장은_부모님_추가와_안심구역을_바꾼다() {
        // given
        Family family = familyRepository.save(Family.createFamily("PW0002"));
        Member senior = saveSenior(family, "01710000011", "PWI0011");
        Member leader = saveGuardian(family, "01720000011", true);
        ParentLocation place = parentLocationRepository.save(otherPlace(senior));
        flushAndClear();
        given(memberUtil.getCurrentMember()).willReturn(leader);

        // when
        guardianMyPageCommandService.addSenior(newSenior("01710000012", "PWI0012"));
        parentLocationService.create(createPlace(senior.getId(), "서울 종로구 2"));
        parentLocationService.update(place.getId(), updatePlace(senior.getId()));
        parentLocationService.delete(senior.getId(), place.getId());

        // then
        assertThat(seniorProfileRepository.findAllByFamilyIdWithMember(family.getId())).hasSize(2);
        assertThat(parentLocationRepository.findAllByMember(memberRepository.findById(senior.getId()).orElseThrow()))
                .extracting(ParentLocation::getPlaceAddress)
                .containsExactly("서울 종로구 2");
    }

    @Test
    @DisplayName("방장이 아닌 가족 보호자가 약 일정을 추가, 수정, 삭제하면 반영된다")
    void 방장이_아닌_보호자도_약_일정을_바꾼다() {
        // given
        Family family = familyRepository.save(Family.createFamily("PW0003"));
        Member senior = saveSenior(family, "01710000021", "PWI0021");
        saveGuardian(family, "01720000021", true);
        Member member = saveGuardian(family, "01720000022", false);
        flushAndClear();
        given(memberUtil.getCurrentMember()).willReturn(member);

        // when
        MedicineScheduleIdResponse created = medicineScheduleController
                .createSchedule(createSchedule("08:00"), senior.getId()).getData();
        MedicineScheduleIdResponse updated = medicineScheduleController
                .updateSchedule(created.medicineScheduleId(), updateSchedule("09:00"), senior.getId()).getData();

        // then
        assertThat(updated.medicineScheduleId()).isNotNull();
        assertThatCode(() -> medicineScheduleController.deleteSchedule(updated.medicineScheduleId(), senior.getId()))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("가족이 아닌 보호자가 약 일정을 추가, 수정, 삭제하면 403 예외가 발생한다")
    void 가족이_아닌_보호자는_약_일정을_바꿀_수_없다() {
        // given
        Family family = familyRepository.save(Family.createFamily("PW0004"));
        Member senior = saveSenior(family, "01710000031", "PWI0031");
        Member leader = saveGuardian(family, "01720000031", true);
        Family otherFamily = familyRepository.save(Family.createFamily("PW0005"));
        saveSenior(otherFamily, "01710000032", "PWI0032");
        Member outsider = saveGuardian(otherFamily, "01720000032", true);
        flushAndClear();
        given(memberUtil.getCurrentMember()).willReturn(leader);
        Long scheduleId = medicineScheduleController.createSchedule(createSchedule("08:00"), senior.getId())
                .getData().medicineScheduleId();
        given(memberUtil.getCurrentMember()).willReturn(outsider);

        // when / then
        assertForbidden(() -> medicineScheduleController.createSchedule(createSchedule("10:00"), senior.getId()));
        assertForbidden(() -> medicineScheduleController.updateSchedule(scheduleId, updateSchedule("11:00"),
                senior.getId()));
        assertForbidden(() -> medicineScheduleController.deleteSchedule(scheduleId, senior.getId()));
    }

    @Test
    @DisplayName("방장을 바꾸면 새 방장만 안심구역을 추가할 수 있다")
    void 방장을_바꾸면_새_방장_기준으로_안심구역_권한이_바뀐다() {
        // given
        Family family = familyRepository.save(Family.createFamily("PW0006"));
        Member senior = saveSenior(family, "01710000041", "PWI0041");
        Member oldLeader = saveGuardian(family, "01720000041", true);
        Member newLeader = saveGuardian(family, "01720000042", false);
        flushAndClear();
        given(memberUtil.getCurrentMember()).willReturn(oldLeader);
        guardianMyPageCommandService.changeLeader(newLeader.getId());
        flushAndClear();

        // when / then
        assertForbidden(() -> parentLocationService.create(createPlace(senior.getId(), "서울 종로구 3")));
        given(memberUtil.getCurrentMember()).willReturn(newLeader);
        assertThatCode(() -> parentLocationService.create(createPlace(senior.getId(), "서울 종로구 3")))
                .doesNotThrowAnyException();
    }

    private Member saveSenior(Family family, String phoneNumber, String inviteCode) {
        Member senior = memberRepository.save(Member.createMember(MemberType.SENIOR, "시니어", phoneNumber));
        seniorProfileRepository.save(SeniorProfile.createSeniorProfile(
                senior, family, "서울 종로구 1", inviteCode, LocalDate.of(1950, 1, 1)));
        return senior;
    }

    private Member saveGuardian(Family family, String phoneNumber, boolean leader) {
        Member guardian = memberRepository.save(Member.createMember(MemberType.GUARDIAN, "보호자", phoneNumber));
        FamilyMembership membership = FamilyMembership.createMembership(family, guardian);
        membership.setLeader(leader);
        familyMembershipRepository.save(membership);
        return guardian;
    }

    private ParentLocation otherPlace(Member senior) {
        return createPlace(senior.getId(), "서울 종로구 9").toEntity(senior);
    }

    private ParentLocationCreateRequest createPlace(Long seniorId, String address) {
        return new ParentLocationCreateRequest(seniorId, LocationType.OTHER, address, 37.57, 126.98, "복지관");
    }

    private ParentLocationUpdateRequest updatePlace(Long seniorId) {
        return new ParentLocationUpdateRequest(seniorId, LocationType.OTHER, "서울 종로구 8", 37.58, 126.99, "경로당");
    }

    private SeniorSignUpRequest newSenior(String phoneNumber, String inviteCode) {
        return new SeniorSignUpRequest("새 시니어", LocalDate.of(1952, 2, 2), phoneNumber,
                "서울 종로구 5", inviteCode, 37.57, 126.98);
    }

    private CreateMedicineScheduleRequest createSchedule(String alarmTime) {
        return new CreateMedicineScheduleRequest(alarmTime,
                List.of(new CreateMedicineScheduleRequest.CategoryItem("아침 약", List.of())));
    }

    private UpdateMedicineScheduleRequest updateSchedule(String alarmTime) {
        return new UpdateMedicineScheduleRequest(alarmTime,
                List.of(new UpdateMedicineScheduleRequest.CategoryItem("아침 약", List.of())));
    }

    private void assertForbidden(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.FORBIDDEN);
    }

    private void flushAndClear() {
        entityManager.flush();
        entityManager.clear();
    }
}
