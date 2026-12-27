package com.widyu.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.widyu.auth.application.SmsService;
import com.widyu.fcm.application.FcmTransport;
import java.util.Collection;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.autoconfigure.metrics.MetricsProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * 상한이 찬 뒤 처음 호출된 경로는 {@code http_server_requests} 지표에 남지 않아 5xx와 응답 시간 알림에서 빠진다.
 * 실패하면 {@code application-actuator.yml}의 {@code management.metrics.web.server.max-uri-tags}를 올린다.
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
@DisplayName("HTTP 지표 경로 상한 테스트")
class HttpMetricsUriLimitTest {

    /** 컨트롤러 경로가 아닌 값({@code /**}, {@code NOT_FOUND}, {@code UNKNOWN}, WebSocket 연결 주소 등)의 몫. */
    private static final int NON_CONTROLLER_URIS = 20;

    @MockBean private FcmTransport fcmTransport;
    @MockBean private com.widyu.auth.repository.TemporaryMemberRepository temporaryMemberRepository;
    @MockBean private com.widyu.auth.repository.RefreshTokenRepository refreshTokenRepository;
    @MockBean private com.widyu.auth.infrastructure.AuthLimitStore authLimitStore;
    @MockBean private com.widyu.auth.infrastructure.ClientIpResolver clientIpResolver;
    @MockBean private S3Client s3Client;
    @MockBean private SmsService smsService;
    @MockBean private net.bramp.ffmpeg.FFmpeg ffmpeg;
    @MockBean private net.bramp.ffmpeg.FFprobe ffprobe;

    @Autowired private Collection<RequestMappingInfoHandlerMapping> handlerMappings;
    @Autowired private MetricsProperties metricsProperties;

    @Test
    @DisplayName("등록된 요청 경로를 모두 호출해도 지표의 경로 상한을 넘지 않는다")
    void 등록된_요청_경로를_모두_호출해도_지표의_경로_상한을_넘지_않는다() {
        // given
        int maxUriTags = metricsProperties.getWeb().getServer().getMaxUriTags();

        // when
        Set<String> uris = handlerMappings.stream()
                .flatMap(mapping -> mapping.getHandlerMethods().keySet().stream())
                .flatMap(info -> info.getPatternValues().stream())
                .collect(Collectors.toSet());

        // then
        assertThat(uris).hasSizeLessThanOrEqualTo(maxUriTags - NON_CONTROLLER_URIS);
    }
}
