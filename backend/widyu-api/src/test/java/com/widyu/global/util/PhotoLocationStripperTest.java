package com.widyu.global.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.widyu.global.util.PhotoLocationStripper.Outcome;
import com.widyu.global.util.PhotoLocationStripper.Result;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("PhotoLocationStripper 단위 테스트")
class PhotoLocationStripperTest {

    private static final int GPS_POINTER = 0x8825;
    private static final int ORIENTATION = 0x0112;

    @Test
    @DisplayName("JPEG의 EXIF GPS를 지우면 GPS 포인터가 없고 Orientation, 다른 태그, 파일 길이, 이미지 데이터가 그대로다")
    void JPEG의_EXIF_GPS를_지운다() {
        // given
        byte[] original = PhotoFixture.jpeg(PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN), null);
        int tiffStart = PhotoFixture.jpegTiffStart();

        // when
        Result result = PhotoLocationStripper.strip(original, "albums/photos/1/a.jpg");

        // then
        byte[] stripped = result.bytes();
        assertThat(result.outcome()).isEqualTo(Outcome.STRIPPED);
        assertThat(stripped).hasSameSizeAs(original);
        Map<Integer, Long> tags = PhotoFixture.ifd0(stripped, tiffStart);
        assertThat(tags).doesNotContainKey(GPS_POINTER);
        assertThat(tags).containsEntry(ORIENTATION, (long) PhotoFixture.ORIENTATION);
        Map<Integer, Long> before = PhotoFixture.ifd0(original, tiffStart);
        before.remove(GPS_POINTER);
        assertThat(tags).isEqualTo(before);
        int model = tiffStart + tags.get(0x0110).intValue();
        assertThat(Arrays.copyOfRange(stripped, model, model + 6))
                .isEqualTo(Arrays.copyOfRange(original, model, model + 6))
                .isEqualTo("WIDYU\0".getBytes(StandardCharsets.US_ASCII));
        assertThat(Arrays.copyOfRange(stripped, tiffStart + PhotoFixture.GPS_START, tiffStart + PhotoFixture.GPS_END))
                .containsOnly(0);
        int tiffEnd = tiffStart + PhotoFixture.GPS_END;
        assertThat(Arrays.copyOfRange(stripped, tiffEnd, stripped.length))
                .isEqualTo(Arrays.copyOfRange(original, tiffEnd, original.length));
        assertThat(Arrays.copyOfRange(stripped, 0, tiffStart)).isEqualTo(Arrays.copyOfRange(original, 0, tiffStart));
    }

    @Test
    @DisplayName("리틀 엔디언 TIFF도 GPS를 지우고 Orientation을 유지한다")
    void 리틀_엔디언_TIFF의_GPS를_지운다() {
        // given
        byte[] original = PhotoFixture.jpeg(PhotoFixture.tiff(true, ByteOrder.LITTLE_ENDIAN), null);

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        Map<Integer, Long> tags = PhotoFixture.ifd0(result.bytes(), PhotoFixture.jpegTiffStart());
        assertThat(result.stripped()).isTrue();
        assertThat(tags).doesNotContainKey(GPS_POINTER);
        assertThat(tags).containsEntry(ORIENTATION, (long) PhotoFixture.ORIENTATION);
    }

    @Test
    @DisplayName("HEIC의 Exif 항목이 Exif 표시로 시작하면 GPS를 지우고 Exif 항목 밖 바이트는 바꾸지 않는다")
    void HEIC_Exif_항목의_GPS를_지운다() {
        // given
        byte[] original = PhotoFixture.heic(PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN), 6);
        int itemStart = PhotoFixture.heicExifItemStart(original);
        int tiffStart = itemStart + 4 + 6;

        // when
        Result result = PhotoLocationStripper.strip(original, "albums/photos/1/a.heic");

        // then
        byte[] stripped = result.bytes();
        assertThat(result.outcome()).isEqualTo(Outcome.STRIPPED);
        assertThat(result.format()).isEqualTo("heif");
        assertThat(stripped).hasSameSizeAs(original);
        Map<Integer, Long> tags = PhotoFixture.ifd0(stripped, tiffStart);
        assertThat(tags).doesNotContainKey(GPS_POINTER);
        assertThat(tags).containsEntry(ORIENTATION, (long) PhotoFixture.ORIENTATION);
        assertThat(Arrays.copyOfRange(stripped, 0, tiffStart)).isEqualTo(Arrays.copyOfRange(original, 0, tiffStart));
    }

    @Test
    @DisplayName("HEIC Exif 항목의 4바이트 오프셋이 0이고 TIFF 헤더가 바로 이어져도 GPS를 지우고 그 앞 바이트는 그대로 둔다")
    void HEIC_Exif_4바이트_오프셋이_0이고_TIFF_헤더가_바로_이어져도_GPS를_지운다() {
        // given
        byte[] original = PhotoFixture.heic(PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN), 0);
        int tiffStart = PhotoFixture.heicExifItemStart(original) + 4;

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        Map<Integer, Long> tags = PhotoFixture.ifd0(result.bytes(), tiffStart);
        assertThat(result.stripped()).isTrue();
        assertThat(Arrays.copyOfRange(result.bytes(), 0, tiffStart)).isEqualTo(Arrays.copyOfRange(original, 0, tiffStart));
        assertThat(tags).doesNotContainKey(GPS_POINTER);
        assertThat(tags).containsEntry(ORIENTATION, (long) PhotoFixture.ORIENTATION);
    }

    @Test
    @DisplayName("PNG eXIf의 GPS를 지우면 그 청크의 CRC를 다시 계산하고 다른 청크는 그대로 둔다")
    void PNG_eXIf의_GPS를_지우고_CRC를_다시_계산한다() {
        // given
        byte[] original = PhotoFixture.png(PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN));

        // when
        Result result = PhotoLocationStripper.strip(original, "profile/a.png");

        // then
        byte[] stripped = result.bytes();
        Map<String, long[]> chunks = PhotoFixture.pngChunks(stripped);
        long[] exif = chunks.get("eXIf");
        long[] idat = chunks.get("IDAT");
        assertThat(result.stripped()).isTrue();
        assertThat(stripped).hasSameSizeAs(original);
        assertThat(PhotoFixture.ifd0(stripped, (int) exif[0])).doesNotContainKey(GPS_POINTER);
        assertThat(PhotoFixture.crcOf(stripped, exif)).isEqualTo(exif[2]);
        assertThat(PhotoFixture.crcOf(stripped, exif)).isNotEqualTo(PhotoFixture.pngChunks(original).get("eXIf")[2]);
        assertThat(Arrays.copyOfRange(stripped, (int) idat[0], stripped.length))
                .isEqualTo(Arrays.copyOfRange(original, (int) idat[0], original.length));
    }

    @Test
    @DisplayName("WebP EXIF 청크의 GPS를 지운다")
    void WebP_EXIF_청크의_GPS를_지운다() {
        // given
        byte[] original = PhotoFixture.webp(PhotoFixture.tiff(true, ByteOrder.LITTLE_ENDIAN));
        int tiffStart = PhotoFixture.indexOf(original, "EXIF") + 8;

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        assertThat(result.stripped()).isTrue();
        assertThat(PhotoFixture.ifd0(result.bytes(), tiffStart)).doesNotContainKey(GPS_POINTER);
        assertThat(result.bytes()).hasSameSizeAs(original);
    }

    @Test
    @DisplayName("XMP의 GPS 속성과 요소를 같은 길이의 공백으로 덮고 다른 XMP 값은 남긴다")
    void XMP의_GPS_값을_공백으로_덮는다() {
        // given
        String xmp = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF><rdf:Description"
                + " exif:GPSLatitude=\"37,33.12N\" exif:GPSLongitude='126,58.56E' tiff:Orientation=\"6\">"
                + "<exif:GPSAltitude>12/1</exif:GPSAltitude></rdf:Description></rdf:RDF></x:xmpmeta>";
        byte[] original = PhotoFixture.jpeg(null, xmp);

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        String text = new String(result.bytes(), StandardCharsets.ISO_8859_1);
        assertThat(result.stripped()).isTrue();
        assertThat(result.bytes()).hasSameSizeAs(original);
        assertThat(text).doesNotContain("GPS").doesNotContain("37,33").doesNotContain("126,58");
        assertThat(text).contains("tiff:Orientation=\"6\"").contains("</rdf:Description>");
    }

    @Test
    @DisplayName("HEIC Exif 항목이 여러 구간에 나뉘어 있어도 이어 붙여 GPS를 지우고 각 구간에 되돌려 쓴다")
    void 여러_구간에_나뉜_HEIC_Exif의_GPS를_지운다() {
        // given
        byte[] original = PhotoFixture.heicWithSplitExif(PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN));
        int imageStart = PhotoFixture.indexOf(original, "pretend-compressed");

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        byte[] stripped = result.bytes();
        assertThat(result.stripped()).isTrue();
        assertThat(stripped).hasSameSizeAs(original);
        assertThat(PhotoLocationStripper.strip(stripped, "key").outcome()).isEqualTo(Outcome.NO_LOCATION);
        assertThat(PhotoFixture.indexOf(stripped, "pretend-compressed")).isEqualTo(imageStart);
    }

    @Test
    @DisplayName("PNG의 압축된 XMP에 GPS가 있으면 그 청크만 압축 없이 다시 쓰고 CRC와 이미지 데이터를 유지한다")
    void PNG_압축_XMP의_GPS를_지운다() {
        // given
        String xmp = "<x:xmpmeta><rdf:Description exif:GPSLatitude=\"37,33.12N\" tiff:Orientation=\"6\"/></x:xmpmeta>";
        byte[] original = PhotoFixture.pngWithCompressedXmp(xmp, 1);

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        byte[] stripped = result.bytes();
        Map<String, long[]> chunks = PhotoFixture.pngChunks(stripped);
        long[] itxt = chunks.get("iTXt");
        String text = new String(stripped, (int) itxt[0], (int) (itxt[1] - itxt[0]), StandardCharsets.ISO_8859_1);
        assertThat(result.stripped()).isTrue();
        assertThat(stripped[(int) itxt[0] + "XML:com.adobe.xmp".length() + 1]).isZero();
        assertThat(text).doesNotContain("GPS").doesNotContain("37,33").contains("tiff:Orientation=\"6\"");
        assertThat(PhotoFixture.crcOf(stripped, itxt)).isEqualTo(itxt[2]);
        long[] idat = chunks.get("IDAT");
        assertThat(Arrays.copyOfRange(stripped, (int) idat[0], (int) idat[1])).isEqualTo(PhotoFixture.IMAGE_DATA);
    }

    @Test
    @DisplayName("XMP의 네임스페이스 선언은 이름에 gps가 있어도 지우지 않는다")
    void XMP_네임스페이스_선언은_남긴다() {
        // given
        String xmp = "<x:xmpmeta><rdf:Description xmlns:gps=\"http://example.com/gps/\""
                + " exif:GPSLatitude=\"37,33.12N\" gps:ExposureTime=\"1/60\"/></x:xmpmeta>";
        byte[] original = PhotoFixture.jpeg(null, xmp);

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        String text = new String(result.bytes(), StandardCharsets.ISO_8859_1);
        assertThat(result.stripped()).isTrue();
        assertThat(text).contains("xmlns:gps=\"http://example.com/gps/\"").contains("gps:ExposureTime=\"1/60\"");
        assertThat(text).doesNotContain("GPSLatitude");
    }

    @Test
    @DisplayName("GPS 값 위치가 TIFF 블록 밖이면 손상으로 보고 원본을 그대로 돌려준다")
    void GPS_값_위치가_범위를_벗어나면_원본을_그대로_돌려준다() {
        // given
        byte[] tiff = PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN);
        tiff[PhotoFixture.GPS_START + 2 + 12 + 8] = 0x7F; // 위도 값 오프셋을 블록 밖으로
        byte[] original = PhotoFixture.jpeg(tiff, null);

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        assertThat(result.outcome()).isEqualTo(Outcome.MALFORMED);
        assertThat(result.bytes()).isSameAs(original);
    }

    @Test
    @DisplayName("EXIF를 기본 네임스페이스로 선언해 접두사 없는 GPS 요소도 지운다")
    void 접두사_없는_XMP_GPS_요소도_지운다() {
        // given
        String xmp = "<x:xmpmeta><rdf:Description><exif xmlns=\"http://ns.adobe.com/exif/1.0/\">"
                + "<GPSLatitude>37,33.12N</GPSLatitude><GPSLongitude>126,58.56E</GPSLongitude>"
                + "<gps:ExposureTime xmlns:gps=\"http://example.com/gps/\"/></exif></rdf:Description></x:xmpmeta>";
        byte[] original = PhotoFixture.jpeg(null, xmp);

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        String text = new String(result.bytes(), StandardCharsets.ISO_8859_1);
        assertThat(result.stripped()).isTrue();
        assertThat(text).doesNotContain("GPSLatitude").doesNotContain("37,33").doesNotContain("126,58");
        assertThat(text).contains("<gps:ExposureTime xmlns:gps=\"http://example.com/gps/\"/>");
    }

    @Test
    @DisplayName("GPS 포인터가 IFD0를 가리키는 손상 파일은 IFD0를 지우지 않고 원본을 그대로 돌려준다")
    void GPS_포인터가_IFD0를_가리키면_원본을_그대로_돌려준다() {
        // given
        byte[] tiff = PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN);
        int gpsEntryValue = 8 + 2 + 12 * 2 + 8;
        tiff[gpsEntryValue] = 0;
        tiff[gpsEntryValue + 1] = 0;
        tiff[gpsEntryValue + 2] = 0;
        tiff[gpsEntryValue + 3] = 8; // GPS IFD 위치를 IFD0로
        byte[] original = PhotoFixture.jpeg(tiff, null);

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        assertThat(result.outcome()).isEqualTo(Outcome.MALFORMED);
        assertThat(result.bytes()).isSameAs(original);
    }

    @Test
    @DisplayName("HEIC 구간이 겹쳐 이어 붙인 크기가 파일보다 커지면 할당하지 않고 원본을 그대로 돌려준다")
    void 겹친_HEIC_구간으로_커지는_항목은_거절한다() {
        // given
        byte[] original = PhotoFixture.heicWithRepeatedExifExtent(PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN), 8);

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        assertThat(result.outcome()).isEqualTo(Outcome.MALFORMED);
        assertThat(result.bytes()).isSameAs(original);
    }

    @Test
    @DisplayName("PNG 압축 XMP를 푼 크기의 합이 상한(4MB)을 넘으면 원본을 그대로 돌려준다")
    void PNG_압축_해제량_합계가_상한을_넘으면_원본을_그대로_돌려준다() {
        // given
        String xmp = "<x:xmpmeta exif:GPSLatitude=\"37,33.12N\">" + " ".repeat(3 * 1024 * 1024) + "</x:xmpmeta>";
        byte[] original = PhotoFixture.pngWithCompressedXmp(xmp, 2);

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        assertThat(result.outcome()).isEqualTo(Outcome.MALFORMED);
        assertThat(result.bytes()).isSameAs(original);
    }

    @Test
    @DisplayName("밑줄로 시작하는 XML 접두사를 쓴 GPS 속성과 요소도 지운다")
    void 밑줄_접두사의_XMP_GPS도_지운다() {
        // given
        String xmp = "<x:xmpmeta><rdf:Description xmlns:_exif=\"http://ns.adobe.com/exif/1.0/\" _exif:GPSLatitude=\"37,33.12N\">"
                + "<_exif:GPSLongitude>126,58.56E</_exif:GPSLongitude></rdf:Description></x:xmpmeta>";
        byte[] original = PhotoFixture.jpeg(null, xmp);

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        String text = new String(result.bytes(), StandardCharsets.ISO_8859_1);
        assertThat(result.stripped()).isTrue();
        assertThat(text).doesNotContain("37,33").doesNotContain("126,58").contains("xmlns:_exif=");
    }

    @Test
    @DisplayName("XMP 설명 본문과 CDATA 안의 GPS 글자는 태그가 아니므로 건드리지 않는다")
    void XMP_본문과_CDATA의_글자는_남긴다() {
        // given
        String xmp = "<x:xmpmeta><rdf:Description><dc:description>see GPSLatitude=\"1\" <![CDATA[<GPSLatitude>2</GPSLatitude>]]>"
                + "</dc:description></rdf:Description></x:xmpmeta>";
        byte[] original = PhotoFixture.jpeg(null, xmp);

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        assertThat(result.outcome()).isEqualTo(Outcome.NO_LOCATION);
        assertThat(result.bytes()).isSameAs(original);
    }

    @Test
    @DisplayName("GPS 값 위치가 Exif IFD의 촬영 시각 문자열을 가리키면 원본을 그대로 돌려주고, 정상 위치면 지운다")
    void GPS_값이_하위_IFD_값과_겹치면_원본을_그대로_돌려준다() {
        // given
        byte[] overlapping = PhotoFixture.jpeg(PhotoFixture.tiffWithExifIfd(56), null);
        byte[] valid = PhotoFixture.jpeg(PhotoFixture.tiffWithExifIfd(94), null);

        // when
        Result overlappingResult = PhotoLocationStripper.strip(overlapping, "key");
        Result validResult = PhotoLocationStripper.strip(valid, "key");

        // then
        assertThat(overlappingResult.outcome()).isEqualTo(Outcome.MALFORMED);
        assertThat(overlappingResult.bytes()).isSameAs(overlapping);
        assertThat(validResult.stripped()).isTrue();
        assertThat(new String(validResult.bytes(), StandardCharsets.US_ASCII)).contains("2026:11:30 10:00:00");
    }

    @Test
    @DisplayName("HEIC에 Exif 항목이 있는데 iloc가 없거나 구간 수가 iloc 크기를 넘으면 원본을 그대로 돌려준다")
    void HEIC_iloc가_없거나_구간_수가_손상되면_원본을_그대로_돌려준다() {
        // given
        byte[] withoutIloc = PhotoFixture.heic(PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN), 6);
        int ilocType = PhotoFixture.indexOf(withoutIloc, "iloc");
        withoutIloc[ilocType] = 'x';
        byte[] hugeExtentCount = PhotoFixture.heic(PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN), 6);
        int exifExtentCount = PhotoFixture.indexOf(hugeExtentCount, "iloc") + 4 + 4 + 4 + 16 + 6;
        hugeExtentCount[exifExtentCount] = (byte) 0xFF;
        hugeExtentCount[exifExtentCount + 1] = (byte) 0xFF;

        // when
        Result withoutIlocResult = PhotoLocationStripper.strip(withoutIloc, "key");
        Result hugeResult = PhotoLocationStripper.strip(hugeExtentCount, "key");

        // then
        assertThat(withoutIlocResult.outcome()).isEqualTo(Outcome.MALFORMED);
        assertThat(hugeResult.outcome()).isEqualTo(Outcome.MALFORMED);
        assertThat(hugeResult.bytes()).isSameAs(hugeExtentCount);
    }

    @Test
    @DisplayName("IFD0에 GPS 포인터가 둘이면 하나만 지우지 않고 원본을 그대로 돌려준다")
    void GPS_포인터가_둘이면_원본을_그대로_돌려준다() {
        // given
        byte[] tiff = PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN);
        int lastEntry = 8 + 2 + 12 * 3;
        tiff[lastEntry] = (byte) 0x88; // 0xA401 항목의 태그를 0x8825로
        tiff[lastEntry + 1] = 0x25;
        byte[] original = PhotoFixture.jpeg(tiff, null);

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        assertThat(result.outcome()).isEqualTo(Outcome.MALFORMED);
        assertThat(result.bytes()).isSameAs(original);
    }

    @Test
    @DisplayName("XMP의 여는 태그와 닫는 태그가 짝이 맞지 않으면 GPS를 지우지 않고 원본을 그대로 돌려준다")
    void 짝이_맞지_않는_XMP는_원본을_그대로_돌려준다() {
        // given
        String unclosed = "<x:xmpmeta><rdf:Description exif:GPSLatitude=\"37,33.12N\"></x:xmpmeta>";
        String mismatched = "<x:xmpmeta><rdf:Description exif:GPSLatitude=\"37,33.12N\"></rdf:Other></x:xmpmeta>";
        byte[] unclosedJpeg = PhotoFixture.jpeg(null, unclosed);
        byte[] mismatchedJpeg = PhotoFixture.jpeg(null, mismatched);

        // when
        Result unclosedResult = PhotoLocationStripper.strip(unclosedJpeg, "key");
        Result mismatchedResult = PhotoLocationStripper.strip(mismatchedJpeg, "key");

        // then
        assertThat(unclosedResult.outcome()).isEqualTo(Outcome.MALFORMED);
        assertThat(unclosedResult.bytes()).isSameAs(unclosedJpeg);
        assertThat(mismatchedResult.outcome()).isEqualTo(Outcome.MALFORMED);
    }

    @Test
    @DisplayName("HEIC 항목 구간끼리 겹치면 되돌려 쓰지 않고 원본을 그대로 돌려준다")
    void 겹치는_HEIC_구간은_원본을_그대로_돌려준다() {
        // given
        byte[] original = PhotoFixture.heicWithRepeatedExifExtent(PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN), 2);

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        assertThat(result.outcome()).isEqualTo(Outcome.MALFORMED);
        assertThat(result.bytes()).isSameAs(original);
    }

    @Test
    @DisplayName("Exif IFD 포인터가 IFD0를 다시 가리켜도 한 번만 보고 GPS를 지운다")
    void 순환하는_하위_IFD_포인터도_한_번만_본다() {
        // given
        byte[] tiff = PhotoFixture.tiffWithExifIfd(94);
        tiff[8 + 2 + 8 + 3] = 8; // Exif IFD 포인터(38)를 IFD0(8)로
        byte[] original = PhotoFixture.jpeg(tiff, null);

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        assertThat(result.stripped()).isTrue();
        assertThat(PhotoFixture.ifd0(result.bytes(), PhotoFixture.jpegTiffStart())).doesNotContainKey(GPS_POINTER);
    }

    @Test
    @DisplayName("하위 IFD가 상한보다 깊게 이어진 조작 파일은 재귀를 끊고 원본을 그대로 돌려주며, 정상 깊이는 지운다")
    void 하위_IFD_사슬이_너무_깊으면_원본을_그대로_돌려준다() {
        // given
        byte[] deep = PhotoFixture.jpeg(PhotoFixture.tiffWithSubIfdChain(3000), null);
        byte[] shallow = PhotoFixture.jpeg(PhotoFixture.tiffWithSubIfdChain(2), null);

        // when
        Result deepResult = PhotoLocationStripper.strip(deep, "key");
        Result shallowResult = PhotoLocationStripper.strip(shallow, "key");

        // then
        assertThat(deepResult.outcome()).isEqualTo(Outcome.MALFORMED);
        assertThat(deepResult.bytes()).isSameAs(deep);
        assertThat(shallowResult.stripped()).isTrue();
    }

    @Test
    @DisplayName("겹침 검사 구간이 상한을 넘는 조작 파일은 비교 전에 손상으로 보고, 상한 안의 많은 구간은 시간 안에 지운다")
    void 겹침_검사_구간이_많아도_시간_안에_끝난다() {
        // given
        // JPEG APP1은 64KB까지라 큰 TIFF는 길이 제한이 없는 PNG eXIf에 담는다
        byte[] tooMany = PhotoFixture.png(PhotoFixture.tiffWithManyRanges(60000));
        byte[] many = PhotoFixture.png(PhotoFixture.tiffWithManyRanges(3000));

        // when
        Result[] results = assertTimeoutPreemptively(Duration.ofSeconds(3), () -> new Result[] {
                PhotoLocationStripper.strip(tooMany, "key"), PhotoLocationStripper.strip(many, "key")});

        // then
        assertThat(results[0].outcome()).isEqualTo(Outcome.MALFORMED);
        assertThat(results[0].bytes()).isSameAs(tooMany);
        assertThat(results[1].stripped()).isTrue();
    }

    @Test
    @DisplayName("idat에 둔 HEIC Exif 항목(구성 방식 1)은 idat 안에서 GPS를 지우고, 오프셋 합이 넘치거나 idat을 벗어나면 원본을 그대로 돌려준다")
    void idat_Exif_항목은_idat_범위와_오프셋_넘침을_검사한다() {
        // given
        byte[] tiff = PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN);
        int length = PhotoFixture.idatExifLength(tiff);
        byte[] valid = PhotoFixture.heicWithIdatExif(tiff, 0, 0, length);
        byte[] overflow = PhotoFixture.heicWithIdatExif(tiff, Long.MAX_VALUE - 15, 32, length);
        byte[] beyondIdat = PhotoFixture.heicWithIdatExif(tiff, 0, 0, length + 8);

        // when
        Result validResult = PhotoLocationStripper.strip(valid, "key");
        Result overflowResult = PhotoLocationStripper.strip(overflow, "key");
        Result beyondIdatResult = PhotoLocationStripper.strip(beyondIdat, "key");

        // then
        assertThat(validResult.stripped()).isTrue();
        assertThat(PhotoLocationStripper.strip(validResult.bytes(), "key").outcome()).isEqualTo(Outcome.NO_LOCATION);
        assertThat(overflowResult.outcome()).isEqualTo(Outcome.MALFORMED);
        assertThat(overflowResult.bytes()).isSameAs(overflow);
        assertThat(beyondIdatResult.outcome()).isEqualTo(Outcome.MALFORMED);
        assertThat(beyondIdatResult.bytes()).isSameAs(beyondIdat);
    }

    @Test
    @DisplayName("GPS가 없는 사진은 원본 배열을 그대로 돌려준다")
    void GPS가_없으면_원본을_그대로_돌려준다() {
        // given
        byte[] original = PhotoFixture.jpeg(PhotoFixture.tiff(false, ByteOrder.BIG_ENDIAN), null);

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        assertThat(result.outcome()).isEqualTo(Outcome.NO_LOCATION);
        assertThat(result.bytes()).isSameAs(original);
    }

    @Test
    @DisplayName("TIFF의 IFD 위치가 범위를 벗어난 손상 파일은 원본을 그대로 돌려준다")
    void 손상된_EXIF는_원본을_그대로_돌려준다() {
        // given
        byte[] tiff = PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN);
        tiff[4] = 0x7F; // IFD0 오프셋을 TIFF 블록 밖으로
        byte[] original = PhotoFixture.jpeg(tiff, null);
        byte[] snapshot = original.clone();

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        assertThat(result.outcome()).isEqualTo(Outcome.MALFORMED);
        assertThat(result.bytes()).isSameAs(original);
        assertThat(original).isEqualTo(snapshot);
    }

    @Test
    @DisplayName("중간이 잘린 HEIC는 원본을 그대로 돌려준다")
    void 잘린_HEIC는_원본을_그대로_돌려준다() {
        // given
        byte[] full = PhotoFixture.heic(PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN), 6);
        byte[] original = Arrays.copyOf(full, PhotoFixture.heicExifItemStart(full) + 20);

        // when
        Result result = PhotoLocationStripper.strip(original, "key");

        // then
        assertThat(result.outcome()).isEqualTo(Outcome.MALFORMED);
        assertThat(result.bytes()).isSameAs(original);
    }

    @Test
    @DisplayName("지원하지 않는 형식(GIF)과 null은 그대로 돌려준다")
    void 지원하지_않는_형식은_그대로_돌려준다() {
        // given
        byte[] gif = "GIF89a-not-a-real-image".getBytes(StandardCharsets.US_ASCII);

        // when
        Result gifResult = PhotoLocationStripper.strip(gif, "key");
        Result nullResult = PhotoLocationStripper.strip(null, "key");

        // then
        assertThat(gifResult.outcome()).isEqualTo(Outcome.UNSUPPORTED);
        assertThat(gifResult.bytes()).isSameAs(gif);
        assertThat(nullResult.outcome()).isEqualTo(Outcome.UNSUPPORTED);
    }
}
