package com.widyu.global.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

import com.widyu.auth.application.SmsService;
import com.widyu.fcm.application.FcmTransport;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.security.JwtTokenProvider;
import com.widyu.global.websocket.WsTokenService;
import com.widyu.member.MemberRole;
import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * 인증 단계의 서버 오류가 401로 바뀌지 않는지 실제 톰캣에서 확인한다(#1298, LLD-0060).
 * 오류 디스패치({@code /error})는 MockMvc로 재현되지 않는다. 커넥션이 하나인 풀을 테스트가 쥐어 풀 고갈을 만든다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:auth_server_error",
        "spring.datasource.hikari.maximum-pool-size=1",
        "spring.datasource.hikari.connection-timeout=500",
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
@DisplayName("인증 단계 서버 오류 응답 통합 테스트")
class AuthenticationServerErrorIntegrationTest {

    @MockBean private FcmTransport fcmTransport;
    @MockBean private com.widyu.auth.repository.TemporaryMemberRepository temporaryMemberRepository;
    @MockBean private com.widyu.auth.repository.RefreshTokenRepository refreshTokenRepository;
    @MockBean private com.widyu.auth.infrastructure.AuthLimitStore authLimitStore;
    @MockBean private com.widyu.auth.infrastructure.ClientIpResolver clientIpResolver;
    @MockBean private S3Client s3Client;
    @MockBean private SmsService smsService;
    @MockBean private net.bramp.ffmpeg.FFmpeg ffmpeg;
    @MockBean private net.bramp.ffmpeg.FFprobe ffprobe;
    @MockBean private WsTokenService wsTokenService;

    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private DataSource dataSource;
    @Autowired private TestRestTemplate rest;
    @LocalServerPort private int port;

    @ParameterizedTest
    @CsvSource({"USER, /api/v1/mypage", "ADMIN, /api/v1/admin/members"})
    @DisplayName("DB 커넥션이 모두 쓰이는 중에 유효한 토큰으로 요청하면 401이 아니라 503과 SRV_5032를 반환한다")
    void 커넥션이_고갈되면_유효한_토큰_요청에_503을_반환한다(MemberRole role, String path) throws SQLException {
        // given
        String token = accessToken(role);

        // when
        ResponseEntity<String> response;
        try (Connection held = holdOnlyConnection()) {
            response = get(path, token);
        }

        // then
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody()).contains(ErrorCode.DEPENDENCY_UNAVAILABLE.getCode());
        assertThat(response.getHeaders().getFirst("X-Trace-Id")).isNotBlank();
    }

    @Test
    @DisplayName("DB 커넥션을 쓸 수 있으면 없는 회원의 토큰은 기존처럼 401 AUTH_4020을 반환한다")
    void 활성_회원이_아니면_기존처럼_401을_반환한다() {
        // when
        ResponseEntity<String> response = get("/api/v1/mypage", accessToken(MemberRole.USER));

        // then
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.getBody()).contains(ErrorCode.INACTIVE_MEMBER.getCode());
    }

    @Test
    @DisplayName("DB 커넥션이 모두 쓰이는 중에 WebSocket을 연결하면 401이 아니라 500으로 거부한다")
    void 커넥션이_고갈되면_WebSocket_연결을_500으로_거부한다() throws SQLException {
        // given
        given(wsTokenService.validateAndConsume("ws-token")).willReturn(1L);
        URI uri = URI.create("ws://localhost:" + port + "/ws/location/websocket?token=ws-token");

        // when & then
        try (Connection held = holdOnlyConnection()) {
            assertThatThrownBy(() -> new StandardWebSocketClient()
                    .execute(new TextWebSocketHandler(), null, uri).get())
                    .hasStackTraceContaining("[500]");
        }
    }

    @Test
    @DisplayName("보안 필터가 거절한 잘못된 주소는 401이 아니라 400을 반환한다")
    void 잘못된_주소는_400을_반환한다() {
        // when
        ResponseEntity<String> response = get("/api//v1/mypage", null);

        // then
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @ParameterizedTest
    @CsvSource({"/api/v1/mypage", "/error"})
    @DisplayName("토큰 없이 보호된 주소나 오류 주소를 직접 부르면 기존처럼 401을 반환한다")
    void 토큰이_없으면_기존처럼_401을_반환한다(String path) {
        // when
        ResponseEntity<String> response = get(path, null);

        // then
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    private String accessToken(MemberRole role) {
        return jwtTokenProvider.generateTokenPair(999L, role, "local").accessToken();
    }

    private ResponseEntity<String> get(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return rest.exchange(URI.create("http://localhost:" + port + path), HttpMethod.GET,
                new HttpEntity<>(headers), String.class);
    }

    // 예약 작업이 잠깐 쓰는 중이면 다시 시도한다
    private Connection holdOnlyConnection() throws SQLException {
        for (int attempt = 0; attempt < 10; attempt++) {
            try {
                return dataSource.getConnection();
            } catch (SQLException e) {
                assertThat(attempt).as("커넥션을 쥐지 못함: %s", e.getMessage()).isLessThan(9);
            }
        }
        throw new IllegalStateException("커넥션을 쥐지 못함");
    }
}
