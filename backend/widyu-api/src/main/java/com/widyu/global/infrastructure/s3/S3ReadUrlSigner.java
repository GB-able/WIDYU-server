package com.widyu.global.infrastructure.s3;

import com.widyu.global.properties.S3Properties;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * DB에 저장한 버킷 공개 주소를 앱이 열 수 있는 주소로 바꾼다(LLD-0194).
 * 버킷 정책이 익명 읽기를 허용하는 경로는 그대로 두고, 나머지 경로는 짧게 유효한 서명 주소를 만든다.
 */
@Component
@RequiredArgsConstructor
public class S3ReadUrlSigner {

    /** 버킷 정책이 익명 읽기를 허용하는 경로. 정책 JSON(LLD-0194 7절)과 함께 바꾼다. */
    static final List<String> PUBLIC_READ_PREFIXES = List.of("profile/", "albums/");

    private final S3DirectUploadService s3DirectUploadService;
    private final S3Properties s3Properties;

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
        return s3DirectUploadService.presignGet(objectKey, s3Properties.s3().privateReadUrlTtl());
    }
}
