package com.widyu.global.properties;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "cloud.aws")
public record S3Properties(
        Credentials credentials,
        Region region,
        S3 s3
) {
    public record Credentials(
            String accessKey,
            String secretKey
    ) {}
    
    public record Region(
            String statics
    ) {}
    
    public record S3(
            String bucketName,
            String baseUrl,
            /** 공개 읽기가 아닌 경로에 내려주는 서명 주소의 유효 시간(LLD-0194). */
            Duration privateReadUrlTtl
    ) {}
}