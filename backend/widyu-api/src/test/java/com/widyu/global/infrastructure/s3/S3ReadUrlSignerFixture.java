package com.widyu.global.infrastructure.s3;

import com.widyu.global.properties.S3Properties;
import java.time.Duration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/**
 * 실제 SDK 서명기로 만든 {@link S3ReadUrlSigner}. 서명은 로컬 계산이라 네트워크와 실제 자격증명이 필요 없다.
 * 이 버킷 주소({@link #BASE_URL}) 밖의 주소는 그대로 돌려주므로 기존 테스트의 예시 주소는 바뀌지 않는다.
 */
public final class S3ReadUrlSignerFixture {

    public static final String BASE_URL = "https://test-bucket.s3.ap-northeast-2.amazonaws.com";

    private S3ReadUrlSignerFixture() {
    }

    public static S3ReadUrlSigner signer() {
        return signer(Duration.ofMinutes(10));
    }

    public static S3Properties properties(Duration privateReadUrlTtl) {
        return new S3Properties(
                new S3Properties.Credentials("test-access-key", "test-secret-key"),
                new S3Properties.Region("ap-northeast-2"),
                new S3Properties.S3("test-bucket", BASE_URL, privateReadUrlTtl));
    }

    public static S3ReadUrlSigner signer(Duration privateReadUrlTtl) {
        S3Properties properties = properties(privateReadUrlTtl);
        S3Presigner presigner = S3Presigner.builder()
                .region(Region.AP_NORTHEAST_2)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("test-access-key", "test-secret-key")))
                .build();
        // 서명 주소 만들기는 S3Client를 쓰지 않는다.
        return new S3ReadUrlSigner(new S3DirectUploadServiceImpl(null, presigner, properties), properties);
    }
}
