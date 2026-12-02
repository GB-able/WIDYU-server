package com.widyu.admin.application;

import com.widyu.admin.dto.response.AdminPageResponse;
import com.widyu.admin.dto.response.AdminSeniorLiveStatusResponse;
import com.widyu.admin.dto.response.AdminSeniorResponse;
import com.widyu.global.entity.Status;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.heart.application.HeartRateService;
import com.widyu.heart.dto.response.HeartRateStatusResponse;
import com.widyu.location.realtime.application.LocationQueryService;
import com.widyu.location.realtime.dto.LocationUpdateResponse;
import com.widyu.member.MemberType;
import com.widyu.member.repository.MemberRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

/**
 * 센터 목업 중계 서버가 관리자 계정으로 어르신 목록과 지금 상태를 읽는다(LLD-0214).
 *
 * <p>보호자 API에 관리자 예외를 넣지 않고 따로 둔다. 보호자 위치 조회는 열람마다 어르신에게 통보 푸시를 보내므로
 * 중계 서버가 몇 초마다 부르면 푸시가 쏟아진다. 관리자 요청은 접속기록(admin_access_log)에만 남는다.
 */
@Service
@RequiredArgsConstructor
public class AdminSeniorFacade {

    private final MemberRepository memberRepository;
    private final LocationQueryService locationQueryService;
    private final HeartRateService heartRateService;

    /** 활성이고 탈퇴하지 않은 어르신만, 최근 가입순. */
    public AdminPageResponse<AdminSeniorResponse> getSeniors(int page, int size) {
        return AdminPageResponse.from(memberRepository
                .findByTypeAndStatusAndWithdrawnAtIsNullOrderByIdDesc(
                        MemberType.SENIOR, Status.ACTIVE, PageRequest.of(page, size))
                .map(AdminSeniorResponse::from));
    }

    /**
     * 위치가 없어도 200이다. 심박은 지연 재생 없이 최신값(보호자용 10초 지연은 앱 화면용이다).
     * 목록과 같은 조건(활성, 미탈퇴 어르신)이 아니면 404다. 탈퇴해도 어르신 프로필은 남아 받아 둔 ID로 계속 읽을 수 있다.
     */
    public AdminSeniorLiveStatusResponse getLiveStatus(Long memberId) {
        boolean listed = memberRepository.findById(memberId)
                .filter(member -> member.getType() == MemberType.SENIOR)
                .filter(member -> member.getStatus() == Status.ACTIVE)
                .filter(member -> member.getWithdrawnAt() == null)
                .isPresent();
        if (!listed) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "존재하지 않는 시니어입니다.");
        }
        LocationUpdateResponse location = locationQueryService.findLastLocationForAdmin(memberId).orElse(null);
        HeartRateStatusResponse heartRate = heartRateService.getHeartRateStatus(memberId);
        return AdminSeniorLiveStatusResponse.of(memberId, location, heartRate);
    }
}
