package com.widyu.global.util;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * 촬영 위치 제거 테스트용 합성 사진. 실제 사용자 사진을 쓰지 않는다.
 * TIFF 블록은 IFD0(Model, Orientation=6, GPS 포인터, 0xA401) 뒤에 GPS IFD(위도·경도 RATIONAL 3개씩)를 둔다.
 */
public final class PhotoFixture {

    static final int ORIENTATION = 6;
    /** GPS IFD와 그 값이 차지하는 TIFF 안 구간 [GPS_START, GPS_END). */
    static final int GPS_START = 68;
    static final int GPS_END = 170;
    static final byte[] IMAGE_DATA = "pretend-compressed-image-bytes-0123456789".getBytes(StandardCharsets.US_ASCII);

    private PhotoFixture() {
    }

    public static byte[] tiff(boolean withGps, ByteOrder order) {
        int size = 8 + 2 + 36 + 4 + 6;
        int entries = 3;
        if (withGps) {
            size = GPS_END;
            entries = 4;
        }
        ByteBuffer b = ByteBuffer.allocate(size).order(order);
        if (order == ByteOrder.BIG_ENDIAN) {
            b.put("MM".getBytes(StandardCharsets.US_ASCII));
        } else {
            b.put("II".getBytes(StandardCharsets.US_ASCII));
        }
        b.putShort((short) 42).putInt(8);

        int modelOffset = 8 + 2 + 12 * entries + 4;
        b.putShort((short) entries);
        entry(b, 0x0110, 2, 6, modelOffset);
        b.putShort((short) 0x0112).putShort((short) 3).putInt(1).putShort((short) ORIENTATION).putShort((short) 0);
        if (withGps) {
            entry(b, 0x8825, 4, 1, GPS_START);
        }
        b.putShort((short) 0xA401).putShort((short) 3).putInt(1).putShort((short) 1).putShort((short) 0);
        b.putInt(0);
        b.put("WIDYU\0".getBytes(StandardCharsets.US_ASCII));
        if (!withGps) {
            return b.array();
        }

        b.putShort((short) 4);
        b.putShort((short) 0x0001).putShort((short) 2).putInt(2).put(new byte[] {'N', 0, 0, 0});
        entry(b, 0x0002, 5, 3, 122);
        b.putShort((short) 0x0003).putShort((short) 2).putInt(2).put(new byte[] {'E', 0, 0, 0});
        entry(b, 0x0004, 5, 3, 146);
        b.putInt(0);
        b.putInt(37).putInt(1).putInt(33).putInt(1).putInt(1234).putInt(100);
        b.putInt(126).putInt(1).putInt(58).putInt(1).putInt(5678).putInt(100);
        return b.array();
    }

    /**
     * IFD0(Exif IFD 포인터, GPS 포인터) → Exif IFD(DateTimeOriginal 20바이트, 56~76) → GPS IFD(76, 위도 RATIONAL 3개).
     * gpsValueOffset에 위도 값 위치를 정한다. 94면 정상, 56이면 촬영 시각 문자열을 가리키는 손상 파일이다.
     */
    public static byte[] tiffWithExifIfd(int gpsValueOffset) {
        ByteBuffer b = ByteBuffer.allocate(118);
        b.put("MM".getBytes(StandardCharsets.US_ASCII)).putShort((short) 42).putInt(8);
        b.putShort((short) 2);
        entry(b, 0x8769, 4, 1, 38);
        entry(b, 0x8825, 4, 1, 76);
        b.putInt(0);
        b.putShort((short) 1);
        entry(b, 0x9003, 2, 20, 56);
        b.putInt(0);
        b.put("2026:11:30 10:00:00\0".getBytes(StandardCharsets.US_ASCII));
        b.putShort((short) 1);
        entry(b, 0x0002, 5, 3, gpsValueOffset);
        b.putInt(0);
        b.putInt(37).putInt(1).putInt(33).putInt(1).putInt(1234).putInt(100);
        return b.array();
    }

    /**
     * IFD0(GPS 포인터, Exif IFD 포인터) 뒤에 Exif IFD 포인터 하나씩만 가진 IFD를 links개 이어 붙인 TIFF.
     * 마지막 IFD는 포인터가 없다. GPS IFD는 맨 끝에 둔다.
     */
    public static byte[] tiffWithSubIfdChain(int links) {
        int chainStart = 8 + 2 + 24 + 4;
        int linkSize = 2 + 12 + 4;
        int gpsIfd = chainStart + links * linkSize;
        ByteBuffer b = ByteBuffer.allocate(gpsIfd + 2 + 12 + 4);
        b.put("MM".getBytes(StandardCharsets.US_ASCII)).putShort((short) 42).putInt(8);
        b.putShort((short) 2);
        entry(b, 0x8769, 4, 1, chainStart);
        entry(b, 0x8825, 4, 1, gpsIfd);
        b.putInt(0);
        for (int i = 0; i < links; i++) {
            int next = chainStart + (i + 1) * linkSize;
            b.putShort((short) 1);
            if (i == links - 1) {
                entry(b, 0xA401, 3, 1, 0);
            } else {
                entry(b, 0x8769, 4, 1, next);
            }
            b.putInt(0);
        }
        b.putShort((short) 1);
        b.putShort((short) 0x0001).putShort((short) 2).putInt(2).put(new byte[] {'N', 0, 0, 0});
        b.putInt(0);
        return b.array();
    }

    /**
     * Exif IFD에 바깥 값(8바이트)을 가진 항목 n개, GPS IFD에 RATIONAL 항목 n개를 두어 겹침 검사 구간이 각각 n개쯤 되는 TIFF.
     * 모든 구간은 서로 겹치지 않는다.
     */
    public static byte[] tiffWithManyRanges(int n) {
        int exifIfd = 38;
        int gpsIfd = exifIfd + 2 + 12 * n + 4;
        int exifData = gpsIfd + 2 + 12 * n + 4;
        int gpsData = exifData + 8 * n;
        ByteBuffer b = ByteBuffer.allocate(gpsData + 8 * n);
        b.put("MM".getBytes(StandardCharsets.US_ASCII)).putShort((short) 42).putInt(8);
        b.putShort((short) 2);
        entry(b, 0x8769, 4, 1, exifIfd);
        entry(b, 0x8825, 4, 1, gpsIfd);
        b.putInt(0);
        b.putShort((short) n);
        for (int i = 0; i < n; i++) {
            entry(b, 0x927C, 7, 8, exifData + 8 * i);
        }
        b.putInt(0);
        b.putShort((short) n);
        for (int i = 0; i < n; i++) {
            entry(b, 0x0002, 5, 1, gpsData + 8 * i);
        }
        b.putInt(0);
        return b.array();
    }

    /**
     * Exif 항목을 mdat이 아니라 meta 안 idat에 두는(iloc 구성 방식 1) HEIC. iloc는 기준 오프셋 8바이트를 쓴다.
     * 정상은 baseOffset=0, extentOffset=0, extentLength=Exif 항목 길이다.
     */
    public static byte[] heicWithIdatExif(byte[] tiff, long baseOffset, int extentOffset, int extentLength) {
        byte[] exifItem = exifItem(tiff, 6);
        byte[] ftyp = ftyp();
        int metaLength = idatMeta(0, 0L, 0, 0, exifItem).length;
        int imageStart = ftyp.length + metaLength + 8;
        byte[] meta = idatMeta(imageStart, baseOffset, extentOffset, extentLength, exifItem);
        return concat(ftyp, meta, box("mdat", IMAGE_DATA));
    }

    /** idat Exif 항목의 정상 길이. */
    public static int idatExifLength(byte[] tiff) {
        return exifItem(tiff, 6).length;
    }

    private static byte[] idatMeta(int imageStart, long baseOffset, int extentOffset, int extentLength, byte[] exifItem) {
        byte[] infe1 = fullBox("infe", 2, concat(shortBytes(1), shortBytes(0), "hvc1".getBytes(StandardCharsets.US_ASCII), new byte[1]));
        byte[] infe2 = fullBox("infe", 2, concat(shortBytes(2), shortBytes(0), "Exif".getBytes(StandardCharsets.US_ASCII), new byte[1]));
        byte[] iinf = fullBox("iinf", 0, concat(shortBytes(2), infe1, infe2));
        ByteBuffer loc = ByteBuffer.allocate(4 + 24 * 2);
        loc.put((byte) 0x44).put((byte) 0x80).putShort((short) 2);
        loc.putShort((short) 1).putShort((short) 0).putShort((short) 0).putLong(0).putShort((short) 1)
                .putInt(imageStart).putInt(IMAGE_DATA.length);
        loc.putShort((short) 2).putShort((short) 1).putShort((short) 0).putLong(baseOffset).putShort((short) 1)
                .putInt(extentOffset).putInt(extentLength);
        byte[] iloc = fullBox("iloc", 1, loc.array());
        return fullBox("meta", 0, concat(iinf, iloc, box("idat", exifItem)));
    }

    private static void entry(ByteBuffer b, int tag, int type, int count, int value) {
        b.putShort((short) tag).putShort((short) type).putInt(count).putInt(value);
    }

    // ── 컨테이너 ─────────────────────────────────────────────────────────

    public static byte[] jpeg(byte[] tiff, String xmp) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xD8});
        if (tiff != null) {
            jpegSegment(out, 0xE1, concat("Exif\0\0".getBytes(StandardCharsets.ISO_8859_1), tiff));
        }
        if (xmp != null) {
            jpegSegment(out, 0xE1, concat("http://ns.adobe.com/xap/1.0/\0".getBytes(StandardCharsets.ISO_8859_1),
                    xmp.getBytes(StandardCharsets.UTF_8)));
        }
        jpegSegment(out, 0xDB, new byte[] {0, 1, 2, 3});
        jpegSegment(out, 0xDA, new byte[] {1, 1, 0, 0, 0x3F, 0});
        out.writeBytes(IMAGE_DATA);
        out.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xD9});
        return out.toByteArray();
    }

    /** TIFF 블록이 JPEG 안에서 시작하는 위치(SOI 2 + 마커 2 + 길이 2 + Exif 헤더 6). */
    public static int jpegTiffStart() {
        return 12;
    }

    private static void jpegSegment(ByteArrayOutputStream out, int marker, byte[] payload) {
        out.write(0xFF);
        out.write(marker);
        int length = payload.length + 2;
        out.write(length >> 8);
        out.write(length);
        out.writeBytes(payload);
    }

    static byte[] png(byte[] tiff) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
        pngChunk(out, "IHDR", new byte[13]);
        pngChunk(out, "eXIf", tiff);
        pngChunk(out, "IDAT", IMAGE_DATA);
        pngChunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    /** eXIf 없이 압축된(flag 1) XMP iTXt를 copies개 가진 PNG. */
    public static byte[] pngWithCompressedXmp(String xmp, int copies) {
        Deflater deflater = new Deflater();
        deflater.setInput(xmp.getBytes(StandardCharsets.UTF_8));
        deflater.finish();
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        while (!deflater.finished()) {
            compressed.write(buffer, 0, deflater.deflate(buffer));
        }
        deflater.end();
        byte[] header = concat("XML:com.adobe.xmp\0".getBytes(StandardCharsets.ISO_8859_1), new byte[] {1, 0, 0, 0});

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
        pngChunk(out, "IHDR", new byte[13]);
        for (int i = 0; i < copies; i++) {
            pngChunk(out, "iTXt", concat(header, compressed.toByteArray()));
        }
        pngChunk(out, "IDAT", IMAGE_DATA);
        pngChunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void pngChunk(ByteArrayOutputStream out, String type, byte[] data) {
        out.writeBytes(ByteBuffer.allocate(4).putInt(data.length).array());
        byte[] typeAndData = concat(type.getBytes(StandardCharsets.US_ASCII), data);
        out.writeBytes(typeAndData);
        CRC32 crc = new CRC32();
        crc.update(typeAndData);
        out.writeBytes(ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
    }

    /** 청크 종류별 [데이터 시작, 데이터 끝, 저장된 CRC]. */
    static Map<String, long[]> pngChunks(byte[] png) {
        Map<String, long[]> chunks = new HashMap<>();
        ByteBuffer b = ByteBuffer.wrap(png);
        int i = 8;
        while (i + 12 <= png.length) {
            int length = b.getInt(i);
            String type = new String(png, i + 4, 4, StandardCharsets.US_ASCII);
            chunks.put(type, new long[] {i + 8, i + 8 + length, b.getInt(i + 8 + length) & 0xFFFFFFFFL});
            i += 12 + length;
        }
        return chunks;
    }

    static long crcOf(byte[] png, long[] chunk) {
        CRC32 crc = new CRC32();
        crc.update(png, (int) chunk[0] - 4, (int) (chunk[1] - chunk[0]) + 4);
        return crc.getValue();
    }

    static byte[] webp(byte[] tiff) {
        ByteArrayOutputStream chunks = new ByteArrayOutputStream();
        riffChunk(chunks, "VP8 ", IMAGE_DATA);
        riffChunk(chunks, "EXIF", tiff);
        byte[] body = chunks.toByteArray();
        ByteBuffer b = ByteBuffer.allocate(12 + body.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(4 + body.length).put("WEBP".getBytes(StandardCharsets.US_ASCII));
        b.put(body);
        return b.array();
    }

    private static void riffChunk(ByteArrayOutputStream out, String type, byte[] data) {
        out.writeBytes(type.getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(data.length).array());
        out.writeBytes(data);
        if (data.length % 2 == 1) {
            out.write(0);
        }
    }

    /**
     * ftyp, meta(iinf·iloc), mdat 순서의 최소 HEIC. mdat에는 이미지 데이터(항목 1)와 Exif 항목(항목 2)을 둔다.
     * exifHeaderOffset이 6이면 Exif 항목이 `Exif\0\0`로 시작하고, 0이면 TIFF 헤더로 바로 시작한다.
     */
    public static byte[] heic(byte[] tiff, int exifHeaderOffset) {
        byte[] exifItem = exifItem(tiff, exifHeaderOffset);
        byte[] ftyp = ftyp();
        int imageStart = ftyp.length + meta(0, 0, List.of(new int[2])).length + 8;
        int exifStart = imageStart + IMAGE_DATA.length;
        byte[] meta = meta(imageStart, IMAGE_DATA.length, List.of(new int[] {exifStart, exifItem.length}));
        return concat(ftyp, meta, box("mdat", concat(IMAGE_DATA, exifItem)));
    }

    /** Exif 항목을 두 구간으로 나눠 뒤쪽 조각을 이미지 데이터 앞에 둔다. iloc 순서는 앞 조각, 뒤 조각이다. */
    public static byte[] heicWithSplitExif(byte[] tiff) {
        byte[] exifItem = exifItem(tiff, 6);
        int cut = exifItem.length / 2;
        byte[] head = Arrays.copyOfRange(exifItem, 0, cut);
        byte[] tail = Arrays.copyOfRange(exifItem, cut, exifItem.length);
        byte[] ftyp = ftyp();
        int mdatData = ftyp.length + meta(0, 0, List.of(new int[2], new int[2])).length + 8;
        int imageStart = mdatData + tail.length;
        int headStart = imageStart + IMAGE_DATA.length;
        byte[] meta = meta(imageStart, IMAGE_DATA.length,
                List.of(new int[] {headStart, head.length}, new int[] {mdatData, tail.length}));
        return concat(ftyp, meta, box("mdat", concat(tail, IMAGE_DATA, head)));
    }

    /** 같은 Exif 구간을 iloc에 repeat번 적어, 이어 붙인 크기가 파일보다 커지게 한다. */
    public static byte[] heicWithRepeatedExifExtent(byte[] tiff, int repeat) {
        byte[] exifItem = exifItem(tiff, 6);
        byte[] ftyp = ftyp();
        List<int[]> placeholder = new java.util.ArrayList<>();
        for (int i = 0; i < repeat; i++) {
            placeholder.add(new int[2]);
        }
        int imageStart = ftyp.length + meta(0, 0, placeholder).length + 8;
        int exifStart = imageStart + IMAGE_DATA.length;
        List<int[]> extents = new java.util.ArrayList<>();
        for (int i = 0; i < repeat; i++) {
            extents.add(new int[] {exifStart, exifItem.length});
        }
        byte[] meta = meta(imageStart, IMAGE_DATA.length, extents);
        return concat(ftyp, meta, box("mdat", concat(IMAGE_DATA, exifItem)));
    }

    /** heic()가 만든 파일에서 Exif 항목이 시작하는 위치. */
    static int heicExifItemStart(byte[] heic) {
        return indexOf(heic, "mdat") + 4 + IMAGE_DATA.length;
    }

    private static byte[] exifItem(byte[] tiff, int exifHeaderOffset) {
        if (exifHeaderOffset == 6) {
            return concat(ByteBuffer.allocate(4).putInt(6).array(), "Exif\0\0".getBytes(StandardCharsets.ISO_8859_1), tiff);
        }
        return concat(ByteBuffer.allocate(4).putInt(0).array(), tiff);
    }

    private static byte[] ftyp() {
        return box("ftyp", concat("heic".getBytes(StandardCharsets.US_ASCII), new byte[4],
                "mif1heic".getBytes(StandardCharsets.US_ASCII)));
    }

    private static byte[] meta(int imageOffset, int imageLength, List<int[]> exifExtents) {
        byte[] infe1 = fullBox("infe", 2, concat(shortBytes(1), shortBytes(0), "hvc1".getBytes(StandardCharsets.US_ASCII), new byte[1]));
        byte[] infe2 = fullBox("infe", 2, concat(shortBytes(2), shortBytes(0), "Exif".getBytes(StandardCharsets.US_ASCII), new byte[1]));
        byte[] iinf = fullBox("iinf", 0, concat(shortBytes(2), infe1, infe2));

        ByteBuffer loc = ByteBuffer.allocate(2 + 2 + 16 + 8 + 8 * exifExtents.size());
        loc.put((byte) 0x44).put((byte) 0x00).putShort((short) 2);
        loc.putShort((short) 1).putShort((short) 0).putShort((short) 0).putShort((short) 1).putInt(imageOffset).putInt(imageLength);
        loc.putShort((short) 2).putShort((short) 0).putShort((short) 0).putShort((short) exifExtents.size());
        for (int[] extent : exifExtents) {
            loc.putInt(extent[0]).putInt(extent[1]);
        }
        byte[] iloc = fullBox("iloc", 1, loc.array());
        return fullBox("meta", 0, concat(iinf, iloc));
    }

    private static byte[] fullBox(String type, int version, byte[] payload) {
        return box(type, concat(new byte[] {(byte) version, 0, 0, 0}, payload));
    }

    private static byte[] box(String type, byte[] payload) {
        return concat(ByteBuffer.allocate(4).putInt(payload.length + 8).array(),
                type.getBytes(StandardCharsets.US_ASCII), payload);
    }

    private static byte[] shortBytes(int value) {
        return ByteBuffer.allocate(2).putShort((short) value).array();
    }

    static int indexOf(byte[] data, String ascii) {
        byte[] target = ascii.getBytes(StandardCharsets.ISO_8859_1);
        for (int i = 0; i + target.length <= data.length; i++) {
            boolean match = true;
            for (int k = 0; k < target.length && match; k++) {
                match = data[i + k] == target[k];
            }
            if (match) {
                return i;
            }
        }
        return -1;
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    // ── 검증용 TIFF 읽기 ──────────────────────────────────────────────────

    /** IFD0의 태그별 값(값 칸 4바이트를 그 파일의 바이트 순서로 읽은 값, SHORT는 앞 2바이트). */
    public static Map<Integer, Long> ifd0(byte[] data, int tiffStart) {
        ByteOrder order = ByteOrder.LITTLE_ENDIAN;
        if (data[tiffStart] == 'M') {
            order = ByteOrder.BIG_ENDIAN;
        }
        ByteBuffer b = ByteBuffer.wrap(data).order(order);
        int ifd = tiffStart + b.getInt(tiffStart + 4);
        int count = b.getShort(ifd) & 0xFFFF;
        Map<Integer, Long> tags = new HashMap<>();
        for (int k = 0; k < count; k++) {
            int entry = ifd + 2 + 12 * k;
            int tag = b.getShort(entry) & 0xFFFF;
            int type = b.getShort(entry + 2) & 0xFFFF;
            if (type == 3) {
                tags.put(tag, (long) (b.getShort(entry + 8) & 0xFFFF));
            } else {
                tags.put(tag, b.getInt(entry + 8) & 0xFFFFFFFFL);
            }
        }
        return tags;
    }
}
