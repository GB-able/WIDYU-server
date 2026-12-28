package com.widyu.global.filter;

import static com.widyu.global.constant.SecurityConstant.TOKEN_PREFIX;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.admin.validator.AdminAccessValidator;
import com.widyu.auth.dto.AccessTokenDto;
import com.widyu.global.error.BusinessException;
import com.widyu.global.security.ActiveMemberValidator;
import com.widyu.global.security.JwtTokenProvider;
import com.widyu.global.security.PrincipalDetails;
import com.widyu.member.MemberRole;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

@Slf4j
@RequiredArgsConstructor
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final Set<String> TEMPORARY_TOKEN_PATHS = Set.of(
            "/api/v1/auth/guardians/sign-up/local",
            "/api/v1/auth/guardians/password",
            "/api/v1/auth/guardians/email",
            "/api/v1/auth/guardians/profile/temporary",
            "/api/v1/auth/guardians/social/integration"
    );

    private final JwtTokenProvider jwtTokenProvider;
    private final AdminAccessValidator adminAccessValidator;
    private final ActiveMemberValidator activeMemberValidator;
    private final HandlerExceptionResolver exceptionResolver;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    protected boolean shouldNotFilter(@NonNull HttpServletRequest request) {
        return TEMPORARY_TOKEN_PATHS.contains(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain)
            throws ServletException, IOException {

        String accessTokenHeaderValue = extractAccessTokenFromHeader(request);

        if (accessTokenHeaderValue != null) {
            try {
                AccessTokenDto accessTokenDto = jwtTokenProvider.retrieveAccessToken(accessTokenHeaderValue);
                if (accessTokenDto.memberRole() == MemberRole.ADMIN) {
                    adminAccessValidator.validateMemberId(accessTokenDto.memberId());
                }
                if (accessTokenDto.memberRole() == MemberRole.USER) {
                    activeMemberValidator.validate(accessTokenDto.memberId());
                }
                setAuthenticationToContext(accessTokenDto.memberId(), accessTokenDto.memberRole());
            } catch (BusinessException e) {
                SecurityContextHolder.clearContext();
                writeErrorResponse(response, e);
                return;
            } catch (RuntimeException e) {
                // DB 연결 실패 같은 서버 오류다. 필터 밖으로 던지면 인증 정보 없이 /error로 넘어가 401이 되므로,
                // 컨트롤러 예외와 같은 처리기(GlobalExceptionHandler)로 응답한다 (LLD-0060)
                SecurityContextHolder.clearContext();
                if (exceptionResolver.resolveException(request, response, null, e) == null) {
                    throw e; // 응답을 만들지 못했다. 빈 200이 나가지 않게 컨테이너의 500 처리로 넘긴다
                }
                return;
            }
        }

        filterChain.doFilter(request, response);
    }

    private void writeErrorResponse(HttpServletResponse response, BusinessException e) throws IOException {
        response.setStatus(e.getErrorCode().getHttpStatus().value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getWriter(), Map.of(
                "code", e.getErrorCode().getCode(),
                "message", e.getErrorCode().getMessage()
        ));
    }

    private void setAuthenticationToContext(final Long memberId, final MemberRole memberRole) {
        UserDetails userDetails = new PrincipalDetails(memberId, memberRole);
        Authentication authentication =
                new UsernamePasswordAuthenticationToken(userDetails, null, userDetails.getAuthorities());
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private static String extractAccessTokenFromHeader(HttpServletRequest request) {
        return Optional.ofNullable(request.getHeader(HttpHeaders.AUTHORIZATION))
                .filter(header -> header.startsWith(TOKEN_PREFIX))
                .map(header -> header.replace(TOKEN_PREFIX, ""))
                .orElse(null);
    }
}
