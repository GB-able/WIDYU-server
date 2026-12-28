package com.widyu.global.config;

import com.widyu.admin.validator.AdminAccessValidator;
import com.widyu.global.filter.JwtAuthenticationFilter;
import com.widyu.global.security.ActiveMemberValidator;
import com.widyu.global.security.JwtTokenProvider;
import jakarta.servlet.DispatcherType;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.header.writers.DelegatingRequestMatcherHeaderWriter;
import org.springframework.security.web.header.writers.frameoptions.XFrameOptionsHeaderWriter;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.security.web.util.matcher.NegatedRequestMatcher;
import org.springframework.web.servlet.HandlerExceptionResolver;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, JwtAuthenticationFilter jwtAuthenticationFilter)
            throws Exception {
        // CSRF 비활성화, 기본 인증 및 폼 로그인 비활성화, 세션 STATELESS 설정
        http.httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(
                        session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS));

        // SockJS iframe fallback 경로에만 SAMEORIGIN, 그 외 전체 DENY
        AntPathRequestMatcher sockJsIframe = new AntPathRequestMatcher("/ws/location/iframe.html");
        http.headers(headers -> headers
                .frameOptions(frame -> frame.disable())
                .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(
                        sockJsIframe,
                        new XFrameOptionsHeaderWriter(XFrameOptionsHeaderWriter.XFrameOptionsMode.SAMEORIGIN)
                ))
                .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(
                        new NegatedRequestMatcher(sockJsIframe),
                        new XFrameOptionsHeaderWriter(XFrameOptionsHeaderWriter.XFrameOptionsMode.DENY)
                ))
        );

        // 요청 경로에 대한 인가 설정
        http.authorizeHttpRequests(
                        authorize ->
                                authorize
                                        // 이미 실패한 요청의 오류 응답이다. 막으면 500, 400이 본문 없는 401로 바뀐다 (LLD-0060)
                                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                                        // SockJS 핸드쉐이크 및 통신 경로 허용
                                        .requestMatchers("/ws/location/**").permitAll()
                                        // 인증/인가 관련 API 경로 허용
                                        .requestMatchers("/api/v1/auth/**").permitAll()
                                        // Swagger UI 및 API 문서 경로 허용
                                        .requestMatchers(
                                                "/swagger-ui/**",
                                                "/v3/api-docs/**",
                                                "/swagger-resources/**"
                                        ).permitAll()
                                        // Actuator 엔드포인트 허용 (Prometheus 메트릭 수집)
                                        .requestMatchers("/actuator/**").permitAll()
                                        // 관리자 API
                                        .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                                        // 그 외 모든 요청은 인증 필요
                                        .anyRequest()
                                        .authenticated())
                .exceptionHandling(
                        exception ->
                                exception.authenticationEntryPoint(
                                        (request, response, authException) ->
                                                response.setStatus(401)));

        // JWT 인증 필터 추가
        http.addFilterBefore(
                jwtAuthenticationFilter,
                UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public JwtAuthenticationFilter jwtAuthenticationFilter(
            JwtTokenProvider jwtTokenProvider,
            AdminAccessValidator adminAccessValidator,
            ActiveMemberValidator activeMemberValidator,
            @Qualifier("handlerExceptionResolver") HandlerExceptionResolver exceptionResolver) {
        return new JwtAuthenticationFilter(
                jwtTokenProvider, adminAccessValidator, activeMemberValidator, exceptionResolver);
    }
}
