package com.widyu.global.infrastructure.s3;

import static com.widyu.global.infrastructure.s3.S3ReadUrlSignerFixture.BASE_URL;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class S3ReadUrlSignerTest {

    @Test
    @DisplayName("공개 읽기가 아닌 경로의 저장 주소를 주면 같은 객체의 서명 주소를 반환한다")
    void 복약_인증_사진_주소를_서명_주소로_바꾼다() {
        // given
        S3ReadUrlSigner signer = S3ReadUrlSignerFixture.signer();
        String storedUrl = BASE_URL + "/medication-proof/7/20261129_101500_ab12cd34.jpg";

        // when
        String readableUrl = signer.readableUrl(storedUrl);

        // then
        assertThat(readableUrl)
                .startsWith(storedUrl + "?")
                .contains("X-Amz-Algorithm=AWS4-HMAC-SHA256")
                .contains("X-Amz-Expires=600")
                .contains("X-Amz-Signature=");
    }

    @Test
    @DisplayName("서명 주소의 유효 시간은 설정값을 따른다")
    void 서명_주소_유효_시간은_설정값이다() {
        // given
        S3ReadUrlSigner signer = S3ReadUrlSignerFixture.signer(Duration.ofMinutes(3));

        // when
        String readableUrl = signer.readableUrl(BASE_URL + "/medication-proof/7/a.png");

        // then
        assertThat(readableUrl).contains("X-Amz-Expires=180");
    }

    @Test
    @DisplayName("프로필과 앨범 경로의 저장 주소를 주면 서명하지 않고 그대로 반환한다")
    void 공개_경로는_그대로_둔다() {
        // given
        S3ReadUrlSigner signer = S3ReadUrlSignerFixture.signer();
        String profileUrl = BASE_URL + "/profile/20261129_101500_ab12cd34.jpg";
        String albumUrl = BASE_URL + "/albums/photos/7/20261129_101500_ab12cd34.jpg";

        // when
        String readableProfileUrl = signer.readableUrl(profileUrl);
        String readableAlbumUrl = signer.readableUrl(albumUrl);

        // then
        assertThat(readableProfileUrl).isEqualTo(profileUrl);
        assertThat(readableAlbumUrl).isEqualTo(albumUrl);
    }

    @Test
    @DisplayName("이름만 공개 경로와 비슷한 경로를 주면 서명 주소를 반환한다")
    void 공개_경로와_접두어만_비슷한_경로는_서명한다() {
        // given
        S3ReadUrlSigner signer = S3ReadUrlSignerFixture.signer();
        String storedUrl = BASE_URL + "/profile-backup/a.jpg";

        // when
        String readableUrl = signer.readableUrl(storedUrl);

        // then
        assertThat(readableUrl).contains("X-Amz-Signature=");
    }

    @Test
    @DisplayName("값이 없거나 이 버킷 밖의 주소를 주면 그대로 반환한다")
    void 빈_값과_외부_주소는_그대로_둔다() {
        // given
        S3ReadUrlSigner signer = S3ReadUrlSignerFixture.signer();
        String externalUrl = "https://images.pexels.com/photos/1/pexels-photo-1.jpeg";
        String lookalikeHostUrl = BASE_URL + ".evil.example/medication-proof/7/a.jpg";

        // when
        String fromNull = signer.readableUrl(null);
        String fromExternal = signer.readableUrl(externalUrl);
        String fromLookalikeHost = signer.readableUrl(lookalikeHostUrl);

        // then
        assertThat(fromNull).isNull();
        assertThat(fromExternal).isEqualTo(externalUrl);
        assertThat(fromLookalikeHost).isEqualTo(lookalikeHostUrl);
    }
}
