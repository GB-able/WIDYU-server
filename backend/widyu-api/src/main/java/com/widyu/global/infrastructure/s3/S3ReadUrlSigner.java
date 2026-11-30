package com.widyu.global.infrastructure.s3;

import com.widyu.global.properties.S3Properties;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * DB에 저장한 버킷 공개 주소를 앱이 열 수 있는 주소로 바꾼다(LLD-0194).
 * 버킷 정책이 익명 읽기를 허용하는 경로는 그대로 두고, 나머지 경로는 짧게 유효한 서명 주소를 만든다.
 *
 * <p>앱은 주소 전체를 이미지 캐시 키로 쓴다. 매번 새로 서명하면 같은 사진을 다시 받으므로, 객체 키별 서명 주소를
 * 유효 시간의 절반 동안 재사용한다. 그래서 앱이 받는 주소는 항상 유효 시간의 절반 이상 남아 있다.
 * 단일 인스턴스 전제: 인스턴스 메모리 캐시라 서버가 여러 대면 인스턴스마다 주소가 다르다(앱이 다시 받을 뿐
 * 틀린 주소는 아니다). 여러 대로 늘리고 캐시 적중이 중요해지면 Redis로 옮긴다.
 */
@Component
public class S3ReadUrlSigner {

    /** 버킷 정책이 익명 읽기를 허용하는 경로. 정책 JSON(LLD-0194 7절)과 함께 바꾼다. */
    static final List<String> PUBLIC_READ_PREFIXES = List.of("profile/", "albums/");
    /** 이보다 많아지면 만료 항목을 지우고, 그래도 넘치면 비운다. */
    static final int MAX_CACHED_URLS = 10_000;
    /** IAM 사용자 자격증명 서명 주소의 상한(SigV4). */
    private static final Duration MAX_TTL = Duration.ofDays(7);

    private final S3DirectUploadService s3DirectUploadService;
    private final S3Properties s3Properties;
    private final Clock clock;
    private final Duration ttl;
    private final long reuseMillis;
    private final Map<String, SignedUrl> signedUrls = new ConcurrentHashMap<>();

    @Autowired
    public S3ReadUrlSigner(S3DirectUploadService s3DirectUploadService, S3Properties s3Properties) {
        this(s3DirectUploadService, s3Properties, Clock.systemUTC());
    }

    S3ReadUrlSigner(S3DirectUploadService s3DirectUploadService, S3Properties s3Properties, Clock clock) {
        Duration configuredTtl = s3Properties.s3().privateReadUrlTtl();
        // X-Amz-Expires는 초 단위라 초 미만 값은 서명 때 잘려 재사용 기한 계산이 어긋난다.
        if (configuredTtl == null || configuredTtl.toSeconds() < 2 || configuredTtl.compareTo(MAX_TTL) > 0
                || configuredTtl.getNano() != 0) {
            throw new IllegalStateException(
                    "cloud.aws.s3.private-read-url-ttl은 초 단위로 2초 이상 7일 이하여야 합니다: " + configuredTtl);
        }
        this.s3DirectUploadService = s3DirectUploadService;
        this.s3Properties = s3Properties;
        this.clock = clock;
        this.ttl = configuredTtl;
        this.reuseMillis = configuredTtl.toMillis() / 2;
    }

    /** 빈 값과 이 버킷 밖 주소(외부 이미지 등)는 서명할 수 없으므로 그대로 돌려준다. */
    public String readableUrl(String storedUrl) {
        String bucketUrlPrefix = s3Properties.s3().baseUrl() + "/";
        if (storedUrl == null || !storedUrl.startsWith(bucketUrlPrefix)) {
            return storedUrl;
        }
        String objectKey = storedUrl.substring(bucketUrlPrefix.length());
        if (PUBLIC_READ_PREFIXES.stream().anyMatch(objectKey::startsWith)) {
            return storedUrl;
        }
        return signedUrl(objectKey);
    }

    private String signedUrl(String objectKey) {
        // 시각은 compute 잠금을 얻은 뒤에 읽는다. 잠금을 기다리는 동안 재사용 기한이 지날 수 있다.
        SignedUrl signed = signedUrls.compute(objectKey, (key, cached) -> {
            long now = clock.millis();
            if (cached != null && now < cached.reuseUntilMillis()) {
                return cached;
            }
            // 서명 시각(X-Amz-Date)은 초 단위로 내림한 값이고 만료는 그 시각 + 유효 시간이다. 재사용 기한도 내림한
            // 시각에서 재야 남은 유효 시간이 절반 아래로 내려가지 않는다(서명이 이 시각 뒤에 일어나므로 서명 시각 >= 내림 값).
            long signedAtFloor = now - Math.floorMod(now, 1000L);
            return new SignedUrl(s3DirectUploadService.presignGet(key, ttl), signedAtFloor + reuseMillis);
        });
        if (signedUrls.size() > MAX_CACHED_URLS) {
            long now = clock.millis();
            signedUrls.values().removeIf(entry -> now >= entry.reuseUntilMillis());
            if (signedUrls.size() > MAX_CACHED_URLS) {
                signedUrls.clear();
            }
        }
        return signed.url();
    }

    int cachedUrlCount() {
        return signedUrls.size();
    }

    private record SignedUrl(String url, long reuseUntilMillis) {
    }
}
