package com.widyu.admin.application;

import com.widyu.admin.AdminAction;
import com.widyu.admin.dto.response.AdminMemberDetailFullResponse;
import com.widyu.admin.dto.response.AdminMemberDetailFullResponse.FamilyInfo;
import com.widyu.admin.dto.response.AdminMemberDetailFullResponse.RecentAlbum;
import com.widyu.admin.dto.response.AdminMemberDetailFullResponse.RecentPayment;
import com.widyu.album.repository.AlbumRepository;
import com.widyu.auth.application.guardian.MemberWithdrawService;
import com.widyu.fcm.repository.MemberFcmTokenRepository;
import com.widyu.global.entity.Status;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.heart.repository.HeartRateEmergencyRepository;
import com.widyu.member.FamilyMembership;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.SeniorProfile;
import com.widyu.member.repository.FamilyMembershipRepository;
import com.widyu.member.repository.MemberRepository;
import com.widyu.member.repository.SeniorProfileRepository;
import com.widyu.pay.Payment;
import com.widyu.pay.repository.PaymentRepository;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AdminMemberService {

    private final MemberRepository memberRepository;
    private final SeniorProfileRepository seniorProfileRepository;
    private final FamilyMembershipRepository familyMembershipRepository;
    private final MemberFcmTokenRepository memberFcmTokenRepository;
    private final AlbumRepository albumRepository;
    private final PaymentRepository paymentRepository;
    private final HeartRateEmergencyRepository heartRateEmergencyRepository;
    private final AdminAuditLogService adminAuditLogService;
    private final MemberWithdrawService memberWithdrawService;

    @Transactional(readOnly = true)
    public AdminMemberDetailFullResponse getMemberDetail(Long memberId) {
        Member member = memberRepository.findById(memberId)
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_NOT_FOUND));

        FamilyInfo familyInfo = buildFamilyInfo(member);
        long activeFcmTokens = memberFcmTokenRepository.countByMemberIdAndActiveTrue(memberId);

        List<RecentAlbum> recentAlbums = albumRepository
                .findTop3ByMemberIdAndStatusNotOrderByIdDesc(memberId, Status.DELETED)
                .stream()
                .map(RecentAlbum::from)
                .toList();

        List<RecentPayment> recentPayments = paymentRepository
                .findTop3ByMemberIdOrderByIdDesc(memberId)
                .stream()
                .map(p -> new RecentPayment(p.getId(), p.getOrderName(), p.getAmount(), p.getStatus(), p.getApprovedAt()))
                .toList();

        long emergencyCount = heartRateEmergencyRepository.countByMemberId(memberId);

        return AdminMemberDetailFullResponse.of(
                member.getId(),
                member.getName(),
                member.getPhoneNumber(),
                member.getType(),
                member.getRole(),
                member.getStatus(),
                member.getCreatedAt(),
                familyInfo,
                activeFcmTokens,
                recentAlbums,
                recentPayments,
                emergencyCount
        );
    }

    @Transactional
    public Status changeStatus(Long memberId, Status newStatus) {
        // 어르신 탈퇴와 같은 회원 행 잠금으로 줄 세워, 탈퇴 직전에 읽은 상태로 탈퇴를 덮어쓰지 않는다(LLD-0186).
        Member member = memberRepository.findByIdForUpdate(memberId)
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_NOT_FOUND));
        // 탈퇴한 어르신은 가족 연결과 위치 기록이 지워져 되살릴 수 없다(기획 결정: 복구 없음, LLD-0186).
        if (newStatus == Status.ACTIVE && member.getType() == MemberType.SENIOR && member.getWithdrawnAt() != null) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "탈퇴한 어르신은 되살릴 수 없습니다.");
        }
        Status before = member.getStatus();
        if (newStatus == Status.ACTIVE) {
            member.reactivate();
        } else if (newStatus == Status.INACTIVE) {
            member.withdraw();
        } else {
            throw new BusinessException(ErrorCode.FORBIDDEN, "ACTIVE 또는 INACTIVE만 허용됩니다.");
        }
        // 대상은 ID로만 남긴다. 감사 로그는 탈퇴 30일 뒤에도 남는 기록이다(ADR-0043 결정 7, LLD-0187).
        adminAuditLogService.log(
                AdminAction.MEMBER_STATUS_CHANGE, "MEMBER", memberId, before + " → " + member.getStatus()
        );
        return member.getStatus();
    }

    /**
     * 앱을 못 쓰는 어르신이 메일로 탈퇴를 요청하면 운영자가 본인 확인 뒤 부른다. 본인 탈퇴와 같은 처리를 실행하고
     * 같은 트랜잭션에 감사 로그를 남긴다. 탈퇴가 롤백되면 기록도 남지 않는다. 이미 탈퇴했으면 기록 없이 {@code false}.
     */
    @Transactional
    public boolean withdrawSenior(Long memberId) {
        boolean withdrawn = memberWithdrawService.withdrawSenior(memberId);
        if (withdrawn) {
            adminAuditLogService.logInCurrentTransaction(
                    AdminAction.SENIOR_WITHDRAWN_BY_ADMIN, "MEMBER", memberId, "memberId=" + memberId);
        }
        return withdrawn;
    }

    /** 탈퇴했거나 방장 보호자 탈퇴로 가족이 해체된 어르신은 가족이 없다(LLD-0186). */
    private static String familyCode(SeniorProfile profile) {
        if (profile.getFamily() == null) {
            return null;
        }
        return profile.getFamily().getFamilyCode();
    }

    private FamilyInfo buildFamilyInfo(Member member) {
        if (member.getType() == MemberType.SENIOR) {
            return seniorProfileRepository.findByMemberId(member.getId())
                    .map(sp -> new FamilyInfo(
                            familyCode(sp),
                            sp.getInviteCode(),
                            sp.getAddress(),
                            sp.getPoints(),
                            null, null, null, null
                    ))
                    .orElse(null);
        } else {
            return familyMembershipRepository.findByGuardianId(member.getId())
                    .map(fm -> new FamilyInfo(
                            fm.getFamily().getFamilyCode(),
                            null, null, null,
                            fm.isLeader(),
                            fm.isRepresentative(),
                            fm.getNickname(),
                            fm.getConnectedAt()
                    ))
                    .orElse(null);
        }
    }
}
