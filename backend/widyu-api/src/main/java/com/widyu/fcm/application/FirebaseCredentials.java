package com.widyu.fcm.application;

import com.google.auth.Retryable;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.auth.oauth2.ServiceAccountCredentials;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 서비스 계정 키 파일을 읽고 FCM 액세스 토큰을 받는다. 전송 쪽은 모든 예외를 재시도로 바꾸므로
 * 자격 증명 실패는 여기서 지표와 로그로 남긴다(LLD-0036 6절).
 */
@Slf4j
@Component
@RequiredArgsConstructor
class FirebaseCredentials {
    /** 키 파일이 없거나, 읽을 수 없거나, 형식이 틀리다. 사람이 고쳐야 한다. */
    static final String KEY_FILE = "key_file";
    /** Google이 키를 거부했다(폐기된 키, 틀린 서명 등). 사람이 고쳐야 한다. */
    static final String TOKEN_REJECTED = "token_rejected";
    /** 토큰 서버에 닿지 못했거나 일시적인 서버 오류다. 재시도로 풀릴 수 있다. */
    static final String TOKEN_UNAVAILABLE = "token_unavailable";

    private static final String SCOPE = "https://www.googleapis.com/auth/firebase.messaging";
    private static final long LOG_INTERVAL_NANOS = Duration.ofMinutes(10).toNanos();

    private final ResourceLoader loader;
    private final FirebaseProperties properties;
    private final MeterRegistry meterRegistry;
    private final Map<String, Long> loggedAt = new ConcurrentHashMap<>();

    /** 키 파일을 읽고 형식을 확인한다. Google에는 요청하지 않는다. */
    GoogleCredentials load() throws IOException {
        try (var stream = loader.getResource(properties.configPath()).getInputStream()) {
            // GoogleCredentials.fromStream은 개인 계정 형식(authorized_user)도 받으므로 서비스 계정만 받는 쪽을 쓴다.
            return ServiceAccountCredentials.fromStream(stream, BoundedGoogleHttpTransport::new)
                    .createScoped(List.of(SCOPE));
        } catch (IOException | RuntimeException exception) {
            report(KEY_FILE, exception);
            throw exception;
        }
    }

    String accessToken() throws IOException {
        GoogleCredentials google = load();
        try {
            google.refreshIfExpired();
            return google.getAccessToken().getTokenValue();
        } catch (IOException | RuntimeException exception) {
            if (exception instanceof Retryable retryable && !retryable.isRetryable()) {
                report(TOKEN_REJECTED, exception);
            } else {
                report(TOKEN_UNAVAILABLE, exception);
            }
            throw exception;
        }
    }

    /** 지표는 매번 세고 로그는 이유마다 10분에 한 번만 남긴다. 발송과 상태 확인이 계속 실패해도 로그가 쏟아지지 않는다. */
    private void report(String reason, Exception exception) {
        meterRegistry.counter("fcm.credentials.failure", "reason", reason).increment();
        long now = System.nanoTime();
        Long logged = loggedAt.compute(reason, (key, last) -> {
            if (last == null || now - last >= LOG_INTERVAL_NANOS) {
                return now;
            }
            return last;
        });
        if (logged != now) {
            return;
        }
        if (TOKEN_UNAVAILABLE.equals(reason)) {
            log.warn("[FCM_CREDENTIALS] Reason={} Cause={}", reason, cause(exception));
            return;
        }
        log.error("[FCM_CREDENTIALS] Reason={} Path={} Cause={}", reason, properties.configPath(), cause(exception));
    }

    /** 파일을 열지 못한 이유(없음, 권한)만 문구를 남긴다. 다른 예외 문구에는 계정 주소나 응답 본문이 섞일 수 있다. */
    private static String cause(Exception exception) {
        if (exception instanceof FileNotFoundException) {
            return exception.toString();
        }
        return exception.getClass().getName();
    }
}
