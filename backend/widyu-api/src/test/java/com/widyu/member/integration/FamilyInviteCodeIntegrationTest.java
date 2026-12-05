package com.widyu.member.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

import com.widyu.auth.infrastructure.AuthLimitStore;
import com.widyu.auth.infrastructure.ClientIpResolver;
import com.widyu.auth.repository.RefreshTokenRepository;
import com.widyu.auth.repository.TemporaryMemberRepository;
import com.widyu.fcm.application.FcmTransport;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.util.MemberUtil;
import com.widyu.member.Family;
import com.widyu.member.FamilyMembership;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.SeniorProfile;
import com.widyu.member.application.FamilyConnectionService;
import com.widyu.member.dto.request.FamilyJoinRequest;
import com.widyu.member.repository.FamilyMembershipRepository;
import com.widyu.member.repository.FamilyRepository;
import com.widyu.member.repository.MemberRepository;
import com.widyu.member.repository.SeniorProfileRepository;
import com.widyu.mypage.application.GuardianMyPageCommandService;
import com.widyu.mypage.application.GuardianMyPageQueryService;
import com.widyu.mypage.dto.response.SeniorProfileForGuardianResponse;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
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
 * 시니어 초대 코드는 방장에게만 보이고, 방장이 보호자를 내보내면 가족 코드가 바뀌는지(#1253) 실제 서비스와 H2로 확인한다.
 * 각 테스트는 테스트 트랜잭션 안에서 돌고 끝나면 되돌린다.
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
@DisplayName("시니어 초대 코드와 가족 코드 통합 테스트")
class FamilyInviteCodeIntegrationTest {

    @MockBean private FcmTransport fcmTransport;
    @MockBean private MemberUtil memberUtil;
    @MockBean private TemporaryMemberRepository temporaryMemberRepository;
    @MockBean private RefreshTokenRepository refreshTokenRepository;
    @MockBean private S3Client s3Client;
    @MockBean private AuthLimitStore authLimitStore;
    @MockBean private ClientIpResolver clientIpResolver;
    @MockBean private net.bramp.ffmpeg.FFmpeg ffmpeg;
    @MockBean private net.bramp.ffmpeg.FFprobe ffprobe;

    @Autowired private GuardianMyPageQueryService guardianMyPageQueryService;
    @Autowired private GuardianMyPageCommandService guardianMyPageCommandService;
    @Autowired private FamilyConnectionService familyConnectionService;
    @Autowired private MemberRepository memberRepository;
    @Autowired private FamilyRepository familyRepository;
    @Autowired private SeniorProfileRepository seniorProfileRepository;
    @Autowired private FamilyMembershipRepository familyMembershipRepository;
    @Autowired private EntityManager entityManager;

    @Test
    @DisplayName("시니어 상세 조회에서 초대 코드는 방장에게만 주고 방장이 아닌 보호자에게는 비운다")
    void 초대_코드는_방장에게만_준다() {
        // given
        Family family = familyRepository.save(Family.createFamily("IC0001"));
        Member senior = saveSenior(family, "01730000001", "ICI0001");
        Member leader = saveGuardian(family, "01740000001", true);
        Member member = saveGuardian(family, "01740000002", false);
        flushAndClear();

        // when
        given(memberUtil.getCurrentMember()).willReturn(leader);
        SeniorProfileForGuardianResponse leaderView = guardianMyPageQueryService.getSeniorProfile(senior.getId());
        given(memberUtil.getCurrentMember()).willReturn(member);
        SeniorProfileForGuardianResponse memberView = guardianMyPageQueryService.getSeniorProfile(senior.getId());

        // then
        assertThat(leaderView.inviteCode()).isEqualTo("ICI0001");
        assertThat(memberView.inviteCode()).isEmpty();
        assertThat(memberView.phoneNumber()).isEqualTo("01730000001");
    }

    @Test
    @DisplayName("방장이 보호자를 내보내면 가족 코드가 바뀌어 이전 코드로는 들어올 수 없고 새 코드로는 들어온다")
    void 보호자를_내보내면_가족_코드가_바뀐다() {
        // given
        Family family = familyRepository.save(Family.createFamily("IC0002"));
        saveSenior(family, "01730000011", "ICI0011");
        Member leader = saveGuardian(family, "01740000011", true);
        Member removed = saveGuardian(family, "01740000012", false);
        flushAndClear();
        given(memberUtil.getCurrentMember()).willReturn(leader);

        // when
        guardianMyPageCommandService.deleteFamilyMember(removed.getId());
        flushAndClear();

        // then
        String newCode = familyRepository.findById(family.getId()).orElseThrow().getFamilyCode();
        assertThat(newCode).isNotEqualTo("IC0002").matches("[A-Z0-9]{6}");

        given(memberUtil.getCurrentMember()).willReturn(removed);
        assertThatThrownBy(() -> familyConnectionService.joinFamily(new FamilyJoinRequest("IC0002")))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.INVITE_CODE_NOT_FOUND);

        familyConnectionService.joinFamily(new FamilyJoinRequest(newCode));
        assertThat(familyMembershipRepository.findByFamilyIdAndGuardianId(family.getId(), removed.getId()))
                .isPresent();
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

    private void flushAndClear() {
        entityManager.flush();
        entityManager.clear();
    }
}
