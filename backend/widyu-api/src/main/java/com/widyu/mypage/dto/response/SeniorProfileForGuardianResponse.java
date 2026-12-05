package com.widyu.mypage.dto.response;

import com.widyu.member.Member;
import com.widyu.member.SeniorProfile;
import com.widyu.parentlocation.ParentLocation;
import java.time.LocalDate;
import java.util.Optional;

public record SeniorProfileForGuardianResponse(
        Long memberId,
        String profileImage,
        String name,
        LocalDate birthDate,
        String phoneNumber,
        String address,
        String inviteCode,
        Double latitude,
        Double longitude
) {
    // 좌표는 집(HOME) 안심구역에서 가져온다. 집 위치가 없으면 null이다.
    // 초대 코드는 방장에게만 채운다. 방장이 아니면 빈 문자열이다. 보호자 앱이 이 필드를 null 불가 문자열로 읽어
    // null이면 화면이 열리지 않는다(#1253).
    public static SeniorProfileForGuardianResponse of(Member seniorMember, SeniorProfile seniorProfile,
                                                      Optional<ParentLocation> homeLocation, boolean leader) {
        String inviteCode = "";
        if (leader) {
            inviteCode = seniorProfile.getInviteCode();
        }
        return new SeniorProfileForGuardianResponse(
                seniorMember.getId(),
                seniorMember.getProfileImage(),
                seniorMember.getName(),
                seniorProfile.getBirthDate(),
                seniorMember.getPhoneNumber(),
                seniorProfile.getAddress(),
                inviteCode,
                homeLocation.map(ParentLocation::getLatitude).orElse(null),
                homeLocation.map(ParentLocation::getLongitude).orElse(null)
        );
    }
}
