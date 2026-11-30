package com.widyu.global.infrastructure.s3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.then;

import com.widyu.global.properties.S3Properties;
import com.widyu.global.util.PhotoFixture;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteOrder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.mock.web.MockMultipartFile;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

@DisplayName("S3ServiceImpl 사진 업로드 단위 테스트")
class S3ServiceImplTest {

    private static final S3Properties PROPERTIES = new S3Properties(
            null, null, new S3Properties.S3("bucket", "https://cdn", null));

    @Test
    @DisplayName("사진을 올리면 촬영 위치를 지운 바이트로 저장한다")
    void 사진을_올리면_촬영_위치를_지운_바이트로_저장한다() throws IOException {
        // given
        S3Client s3Client = Mockito.mock(S3Client.class);
        S3ServiceImpl s3Service = new S3ServiceImpl(s3Client, PROPERTIES);
        byte[] withGps = PhotoFixture.jpeg(PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN), null);
        MockMultipartFile image = new MockMultipartFile("image", "proof.jpg", "image/jpeg", withGps);

        // when
        String url = s3Service.uploadFile(image, "medication-proof/1/a.jpg", "image/jpeg");

        // then
        byte[] stored = storedBody(s3Client);
        assertThat(url).isEqualTo("https://cdn/medication-proof/1/a.jpg");
        assertThat(stored).hasSameSizeAs(withGps);
        assertThat(PhotoFixture.ifd0(stored, PhotoFixture.jpegTiffStart())).doesNotContainKey(0x8825);
    }

    @Test
    @DisplayName("사진이 아닌 파일은 받은 바이트 그대로 저장한다")
    void 사진이_아닌_파일은_그대로_저장한다() throws IOException {
        // given
        S3Client s3Client = Mockito.mock(S3Client.class);
        S3ServiceImpl s3Service = new S3ServiceImpl(s3Client, PROPERTIES);
        byte[] bytes = PhotoFixture.jpeg(PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN), null);
        MockMultipartFile video = new MockMultipartFile("file", "a.mp4", "video/mp4", bytes);

        // when
        s3Service.uploadFile(video, "albums/videos/1/a.mp4");

        // then
        assertThat(storedBody(s3Client)).isEqualTo(bytes);
    }

    private byte[] storedBody(S3Client s3Client) throws IOException {
        ArgumentCaptor<RequestBody> body = ArgumentCaptor.forClass(RequestBody.class);
        then(s3Client).should().putObject(any(PutObjectRequest.class), body.capture());
        try (InputStream in = body.getValue().contentStreamProvider().newStream()) {
            return in.readAllBytes();
        }
    }
}
