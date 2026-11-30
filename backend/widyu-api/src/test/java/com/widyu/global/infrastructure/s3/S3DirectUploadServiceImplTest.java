package com.widyu.global.infrastructure.s3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;

import com.widyu.global.properties.S3Properties;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

@DisplayName("S3DirectUploadServiceImpl 조건부 덮어쓰기 단위 테스트")
class S3DirectUploadServiceImplTest {

    private static final S3Properties PROPERTIES = new S3Properties(
            null, null, new S3Properties.S3("bucket", "https://cdn"));
    private static final String KEY = "albums/photos/1/a.heic";

    @Test
    @DisplayName("덮어쓰면 검사한 ETag를 If-Match로 보내고 원래 Content-Type과 Cache-Control을 유지한다")
    void 덮어쓰면_If_Match와_메타데이터를_유지한다() {
        // given
        S3Client s3Client = Mockito.mock(S3Client.class);
        S3DirectUploadServiceImpl service = new S3DirectUploadServiceImpl(s3Client, null, PROPERTIES);
        given(s3Client.headObject(any(HeadObjectRequest.class))).willReturn(HeadObjectResponse.builder()
                .contentType("image/heic").cacheControl("max-age=31536000").metadata(Map.of("k", "v")).build());

        // when
        boolean written = service.overwriteIfUnchanged(KEY, "\"etag-a\"", new byte[] {1, 2, 3});

        // then
        ArgumentCaptor<PutObjectRequest> request = ArgumentCaptor.forClass(PutObjectRequest.class);
        then(s3Client).should().putObject(request.capture(), any(RequestBody.class));
        assertThat(written).isTrue();
        assertThat(request.getValue().contentType()).isEqualTo("image/heic");
        assertThat(request.getValue().cacheControl()).isEqualTo("max-age=31536000");
        assertThat(request.getValue().metadata()).containsEntry("k", "v");
        assertThat(request.getValue().overrideConfiguration().orElseThrow().headers())
                .containsEntry("If-Match", java.util.List.of("\"etag-a\""));
    }

    @Test
    @DisplayName("그 사이 바뀌어 S3가 412로 거절하면 false를 돌려준다")
    void 조건이_맞지_않으면_false를_돌려준다() {
        // given
        S3Client s3Client = Mockito.mock(S3Client.class);
        S3DirectUploadServiceImpl service = new S3DirectUploadServiceImpl(s3Client, null, PROPERTIES);
        given(s3Client.headObject(any(HeadObjectRequest.class)))
                .willReturn(HeadObjectResponse.builder().contentType("image/heic").build());
        willThrow(S3Exception.builder().statusCode(412).build())
                .given(s3Client).putObject(any(PutObjectRequest.class), any(RequestBody.class));

        // when
        boolean written = service.overwriteIfUnchanged(KEY, "\"etag-a\"", new byte[] {1, 2, 3});

        // then
        assertThat(written).isFalse();
    }

    @Test
    @DisplayName("그 사이 지워져 HEAD가 404면 쓰지 않고 false를 돌려준다")
    void 지워진_객체는_되살리지_않는다() {
        // given
        S3Client s3Client = Mockito.mock(S3Client.class);
        S3DirectUploadServiceImpl service = new S3DirectUploadServiceImpl(s3Client, null, PROPERTIES);
        willThrow(S3Exception.builder().statusCode(404).build())
                .given(s3Client).headObject(any(HeadObjectRequest.class));

        // when
        boolean written = service.overwriteIfUnchanged(KEY, "\"etag-a\"", new byte[] {1, 2, 3});

        // then
        assertThat(written).isFalse();
        then(s3Client).should(Mockito.never()).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }
}
