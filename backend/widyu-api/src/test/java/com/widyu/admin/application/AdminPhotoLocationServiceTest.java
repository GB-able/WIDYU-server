package com.widyu.admin.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;

import com.widyu.admin.AdminAction;
import com.widyu.admin.dto.response.AdminPhotoLocationStripResponse;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.infrastructure.s3.S3DirectUploadService;
import com.widyu.global.infrastructure.s3.S3DirectUploadService.ObjectPage;
import com.widyu.global.infrastructure.s3.S3DirectUploadService.StoredObject;
import com.widyu.global.util.PhotoFixture;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("AdminPhotoLocationService 단위 테스트")
class AdminPhotoLocationServiceTest {

    private static final String PREFIX = "albums/photos/";
    private static final StoredObject WITH_GPS = new StoredObject("albums/photos/1/a.heic", 1000L);
    private static final StoredObject WITHOUT_GPS = new StoredObject("albums/photos/1/b.jpg", 1000L);
    private static final StoredObject TOO_LARGE = new StoredObject("albums/photos/1/c.jpg", 11L * 1024 * 1024);

    private static final S3DirectUploadService.StoredHeaders HEADERS =
            new S3DirectUploadService.StoredHeaders("image/heic", null, null, null, null, Map.of());
    private static final S3DirectUploadService.DownloadedObject WITH_GPS_BODY = new S3DirectUploadService.DownloadedObject(
            PhotoFixture.jpeg(PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN), null), "\"etag-a\"", HEADERS);

    @Mock private S3DirectUploadService s3DirectUploadService;
    @Mock private AdminAuditLogService adminAuditLogService;

    @InjectMocks
    private AdminPhotoLocationService adminPhotoLocationService;

    @Test
    @DisplayName("apply 없이 부르면 촬영 위치가 있는 사진 수만 세고 덮어쓰지 않는다")
    void apply_없이_부르면_세기만_하고_덮어쓰지_않는다() {
        // given
        givenPage();

        // when
        AdminPhotoLocationStripResponse response = adminPhotoLocationService.stripLocations(PREFIX, null, 20, false);

        // then
        assertThat(response.applied()).isFalse();
        assertThat(response.scanned()).isEqualTo(3);
        assertThat(response.skippedTooLarge()).isEqualTo(1);
        assertThat(response.withLocation()).isEqualTo(1);
        assertThat(response.overwritten()).isZero();
        assertThat(response.nextStartAfter()).isEqualTo("albums/photos/1/c.jpg");
        then(s3DirectUploadService).should(never()).overwriteIfUnchanged(anyString(), any(), any());
        then(adminAuditLogService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("apply=true면 촬영 위치가 있는 사진만 검사한 본문의 ETag 조건으로 덮어쓰고 감사 로그를 남긴다")
    void apply면_위치가_있는_사진만_덮어쓰고_감사_로그를_남긴다() {
        // given
        givenPage();
        given(s3DirectUploadService.overwriteIfUnchanged(eq(WITH_GPS.key()), eq(WITH_GPS_BODY), any()))
                .willReturn(true);

        // when
        AdminPhotoLocationStripResponse response = adminPhotoLocationService.stripLocations(PREFIX, null, 20, true);

        // then
        ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
        then(s3DirectUploadService).should().overwriteIfUnchanged(eq(WITH_GPS.key()), eq(WITH_GPS_BODY), body.capture());
        then(s3DirectUploadService).should(never()).overwriteIfUnchanged(eq(WITHOUT_GPS.key()), any(), any());
        assertThat(PhotoFixture.ifd0(body.getValue(), PhotoFixture.jpegTiffStart())).doesNotContainKey(0x8825);
        assertThat(response.overwritten()).isEqualTo(1);
        assertThat(response.failed()).isZero();
        assertThat(response.auditLogged()).isTrue();
        then(adminAuditLogService).should().log(eq(AdminAction.PHOTO_LOCATION_STRIP), eq("S3_PREFIX"), isNull(),
                anyString());
    }

    @Test
    @DisplayName("처리 중 객체가 바뀌어 덮어쓰지 못하면 실패로 센다")
    void 처리_중_바뀐_객체는_실패로_센다() {
        // given
        givenPage();
        given(s3DirectUploadService.overwriteIfUnchanged(eq(WITH_GPS.key()), eq(WITH_GPS_BODY), any()))
                .willReturn(false);

        // when
        AdminPhotoLocationStripResponse response = adminPhotoLocationService.stripLocations(PREFIX, null, 20, true);

        // then
        assertThat(response.overwritten()).isZero();
        assertThat(response.failed()).isEqualTo(1);
    }

    @Test
    @DisplayName("사진 경로가 아닌 prefix로 부르면 BAD_REQUEST 예외가 발생한다")
    void 허용하지_않는_prefix면_예외가_발생한다() {
        // when & then
        assertThatThrownBy(() -> adminPhotoLocationService.stripLocations("albums/videos/", null, 20, true))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.BAD_REQUEST);
        then(s3DirectUploadService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("S3 키가 길어도 이어 읽을 수 있고 감사 로그 상세는 500자를 넘지 않는다")
    void 긴_키도_이어_읽고_감사_로그는_500자_안에_남긴다() {
        // given
        String startAfter = PREFIX + "x".repeat(900);
        given(s3DirectUploadService.listObjects(PREFIX, startAfter, 20)).willReturn(new ObjectPage(List.of(), null));

        // when
        AdminPhotoLocationStripResponse response =
                adminPhotoLocationService.stripLocations(PREFIX, startAfter, 20, true);

        // then
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        then(adminAuditLogService).should().log(eq(AdminAction.PHOTO_LOCATION_STRIP), eq("S3_PREFIX"), isNull(),
                detail.capture());
        assertThat(response.scanned()).isZero();
        assertThat(detail.getValue().length()).isLessThanOrEqualTo(500);
    }

    @Test
    @DisplayName("덮어쓴 뒤 감사 로그 저장이 실패해도 결과를 돌려주고 auditLogged=false로 알린다")
    void 감사_로그_저장이_실패해도_결과를_돌려준다() {
        // given
        givenPage();
        given(s3DirectUploadService.overwriteIfUnchanged(eq(WITH_GPS.key()), eq(WITH_GPS_BODY), any()))
                .willReturn(true);
        willThrow(new IllegalStateException("db down")).given(adminAuditLogService)
                .log(eq(AdminAction.PHOTO_LOCATION_STRIP), anyString(), isNull(), anyString());

        // when
        AdminPhotoLocationStripResponse response = adminPhotoLocationService.stripLocations(PREFIX, null, 20, true);

        // then
        assertThat(response.overwritten()).isEqualTo(1);
        assertThat(response.auditLogged()).isFalse();
    }

    private void givenPage() {
        given(s3DirectUploadService.listObjects(PREFIX, null, 20))
                .willReturn(new ObjectPage(List.of(WITH_GPS, WITHOUT_GPS, TOO_LARGE), TOO_LARGE.key()));
        given(s3DirectUploadService.getObject(WITH_GPS.key())).willReturn(WITH_GPS_BODY);
        given(s3DirectUploadService.getObject(WITHOUT_GPS.key())).willReturn(new S3DirectUploadService.DownloadedObject(
                PhotoFixture.jpeg(PhotoFixture.tiff(false, ByteOrder.BIG_ENDIAN), null), "\"etag-b\"", HEADERS));
    }
}
