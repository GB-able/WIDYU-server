package com.widyu.auth.application.guardian.local;

import com.widyu.auth.TemporaryMember;
import com.widyu.auth.infrastructure.AuthLimitStore;
import com.widyu.auth.infrastructure.ClientIpResolver;
import com.widyu.auth.dto.request.ChangePasswordRequest;
import com.widyu.auth.dto.request.EmailCheckRequest;
import com.widyu.auth.dto.request.LocalGuardianSignInRequest;
import com.widyu.auth.dto.request.SmsVerificationRequest;
import com.widyu.auth.dto.response.LocalSignupResponse;
import com.widyu.auth.dto.response.MemberInfoResponse;
import com.widyu.auth.dto.response.SignUpUserInfo;
import com.widyu.auth.dto.response.TokenPairResponse;
import com.widyu.auth.dto.response.UserProfile;
import com.widyu.auth.repository.RefreshTokenRepository;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.security.JwtTokenProvider;
import com.widyu.global.util.TemporaryMemberUtil;
import com.widyu.member.LocalAccount;
import com.widyu.member.Member;
import com.widyu.member.MemberRole;
import com.widyu.member.MemberType;
import com.widyu.member.SocialAccount;
import com.widyu.member.repository.LocalAccountRepository;
import com.widyu.member.repository.MemberRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class LocalLoginService {

    private final PasswordEncoder passwordEncoder;
    private final MemberRepository memberRepository;
    private final LocalAccountRepository localAccountRepository;
    private final JwtTokenProvider jwtTokenProvider;
    private final TemporaryMemberUtil temporaryMemberUtil;
    private final AuthLimitStore authLimitStore;
    private final ClientIpResolver clientIpResolver;
    private final RefreshTokenRepository refreshTokenRepository;
    private final EntityManager entityManager;

    // Valid BCrypt hash used only to equalize the password work for unknown accounts.
    private static final String DUMMY_PASSWORD = "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy";

    @Transactional
    public LocalSignupResponse signupGuardianWithLocal(TemporaryMember temp, String email, String rawPassword) {
        if (localAccountRepository.existsByEmail(email)) {
            throw new BusinessException(ErrorCode.ALREADY_REGISTERED_EMAIL);
        }

        // 번호(와 이름)가 같다는 것만으로 기존 회원 본인이라고 볼 수 없다. 기존 회원에는 로그인 수단을 붙이지 않는다 (LLD-0115)
        if (memberRepository.existsByPhoneNumber(temp.getPhoneNumber())) {
            throw new BusinessException(ErrorCode.ALREADY_REGISTERED_PHONE_NUMBER);
        }

        Member member = memberRepository.save(Member.createMember(
                MemberType.GUARDIAN,
                temp.getName(),
                temp.getPhoneNumber()
        ));

        // 로컬 계정 생성 및 멤버와 연결
        LocalAccount local = LocalAccount.createLocalAccount(
                member,
                email,
                passwordEncoder.encode(rawPassword)
        );

        localAccountRepository.save(local);

        // 토큰 생성
        TokenPairResponse tokenPair = jwtTokenProvider.generateTokenPair(member.getId(), member.getRole(), "local");
        
        // 사용자 프로필 생성
        SignUpUserInfo profile = SignUpUserInfo.of(member.getName(), member.getPhoneNumber(), email);

        return LocalSignupResponse.ofTokenPair(tokenPair, profile);
    }

    @Transactional(readOnly = true)
    public boolean isEmailRegistered(EmailCheckRequest request) {
        return !localAccountRepository.existsByEmail(request.email());
    }

    @Transactional
    public TokenPairResponse signIn(LocalGuardianSignInRequest request) {
        if (request.email() == null || request.email().isBlank() || request.email().length() > 254
                || request.password() == null || request.password().isBlank() || request.password().length() > 256) {
            throw new BusinessException(ErrorCode.INVALID_PASSWORD);
        }
        String clientIp = clientIpResolver.resolve();
        LocalAccount localAccount = localAccountRepository.findByEmail(request.email()).orElse(null);
        String accountKey = "unknown:" + request.email();
        if (localAccount != null) {
            // Use the persisted identity, so DB collation aliases share the same limit.
            accountKey = "id:" + localAccount.getId();
        }
        AuthLimitStore.LoginAttempt attempt = authLimitStore.reserveLogin(accountKey, clientIp);
        String encodedPassword = DUMMY_PASSWORD;
        if (localAccount != null) {
            encodedPassword = localAccount.getPassword();
        }
        boolean matches = passwordEncoder.matches(request.password(), encodedPassword);
        // 보호자 로그인은 일반 회원만 받는다. 관리자 계정은 관리자 로그인 경로로만 들어온다
        boolean authenticated = localAccount != null && matches
                && localAccount.getMember().getRole() == MemberRole.USER
                && isPasswordUnchangedAfterLock(localAccount, encodedPassword);
        authLimitStore.completeLogin(attempt, authenticated);
        if (!authenticated) {
            throw new BusinessException(ErrorCode.INVALID_PASSWORD);
        }

        Member member = localAccount.getMember();
        return jwtTokenProvider.generateTokenPair(member.getId(), member.getRole(), "local");
    }

    // 비밀번호 재설정이 토큰을 지운 뒤에 옛 비밀번호로 새 토큰을 저장하지 않게, 계정 행을 잠그고 그 사이 바뀌었는지 본다
    private boolean isPasswordUnchangedAfterLock(LocalAccount localAccount, String checkedPassword) {
        entityManager.refresh(localAccount, LockModeType.PESSIMISTIC_WRITE);
        return checkedPassword.equals(localAccount.getPassword());
    }

    // SMS로 본인 확인한 이름·전화번호의 회원만 조회한다. 요청 본문만으로는 다른 회원의 이메일을 볼 수 없다
    public MemberInfoResponse findMemberByPhoneNumberAndName(SmsVerificationRequest request,
                                                             HttpServletRequest httpServletRequest) {
        TemporaryMember temporaryMember = temporaryMemberUtil.getTemporaryMemberFromRequest(httpServletRequest);
        if (!request.phoneNumber().equals(temporaryMember.getPhoneNumber())
                || !request.name().equals(temporaryMember.getName())) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }

        Member member = findOnlyMemberByPhoneNumberAndName(temporaryMember.getPhoneNumber(), temporaryMember.getName());
        if (member.getLocalAccount() == null) {
            throw new BusinessException(ErrorCode.MEMBER_NOT_FOUND);
        }

        return MemberInfoResponse.from(member);
    }

    @Transactional
    public boolean changePassword(ChangePasswordRequest request, HttpServletRequest httpServletRequest) {
        TemporaryMember temporaryMember = temporaryMemberUtil.getTemporaryMemberFromRequest(httpServletRequest);

        String phoneNumber = temporaryMember.getPhoneNumber();
        String name = temporaryMember.getName();

        Member member = findOnlyMemberByPhoneNumberAndName(phoneNumber, name);

        LocalAccount localAccount = member.getLocalAccount();
        // 소셜 로그인만 쓰는 회원은 바꿀 비밀번호가 없다. 로그인을 끊기 전에 거부한다
        if (localAccount == null) {
            throw new BusinessException(ErrorCode.MEMBER_NOT_FOUND);
        }

        String encodedPw = passwordEncoder.encode(request.password());
        // 계정을 뺏긴 사람이 비밀번호를 바꾸면 이미 로그인된 다른 기기도 끊는다. 지우지 못하면 비밀번호도 바꾸지 않는다.
        // 로그인과 토큰 재발급도 같은 행을 잠그므로, 삭제와 커밋 사이에 새 토큰이 저장되지 않는다
        entityManager.refresh(localAccount, LockModeType.PESSIMISTIC_WRITE);
        refreshTokenRepository.deleteById(member.getId());
        localAccount.changePassword(encodedPw);

        temporaryMemberUtil.deleteTemporaryMember(temporaryMember.getId());

        return true;
    }

    @Transactional(readOnly = true)
    public UserProfile getUserProfileByTemporaryToken(HttpServletRequest httpServletRequest) {
        TemporaryMember temporaryMember = temporaryMemberUtil.getTemporaryMemberFromRequest(httpServletRequest);
        Member member = findOnlyMemberByPhoneNumberAndName(temporaryMember.getPhoneNumber(), temporaryMember.getName());

        String email = member.getSocialAccounts().stream()
                .map(SocialAccount::getEmail)
                .filter(e -> e != null && !e.isBlank())
                .findFirst()
                .orElse(null);

        List<String> providers = member.getSocialAccounts().stream()
                .map(SocialAccount::getProvider)
                .toList();


        return UserProfile.of(member.getName(), member.getPhoneNumber(), email, providers);
    }

    // 같은 이름과 번호의 회원이 여럿이면 누구의 계정인지 알 수 없어 임의로 고르지 않는다 (LLD-0116)
    private Member findOnlyMemberByPhoneNumberAndName(String phoneNumber, String name) {
        List<Member> members = memberRepository.findTop2ByPhoneNumberAndName(phoneNumber, name);
        if (members.isEmpty()) {
            throw new BusinessException(ErrorCode.MEMBER_NOT_FOUND);
        }
        if (members.size() > 1) {
            throw new BusinessException(ErrorCode.PHONE_NUMBER_SHARED_BY_MEMBERS);
        }
        Member member = members.get(0);
        // 보호자 계정 찾기·재설정은 일반 회원만 다룬다. 관리자 계정은 없는 회원과 같게 응답한다
        if (member.getRole() != MemberRole.USER) {
            throw new BusinessException(ErrorCode.MEMBER_NOT_FOUND);
        }
        return member;
    }
}
