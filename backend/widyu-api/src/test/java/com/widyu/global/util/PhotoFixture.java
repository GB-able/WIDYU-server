package com.widyu.global.util;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.CRC32;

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
    static byte[] heic(byte[] tiff, int exifHeaderOffset) {
        byte[] exifItem;
        if (exifHeaderOffset == 6) {
            exifItem = concat(ByteBuffer.allocate(4).putInt(6).array(), "Exif\0\0".getBytes(StandardCharsets.ISO_8859_1), tiff);
        } else {
            exifItem = concat(ByteBuffer.allocate(4).putInt(0).array(), tiff);
        }
        byte[] ftyp = box("ftyp", concat("heic".getBytes(StandardCharsets.US_ASCII), new byte[4],
                "mif1heic".getBytes(StandardCharsets.US_ASCII)));
        int metaLength = meta(0, 0, 0, 0).length;
        int imageStart = ftyp.length + metaLength + 8;
        int exifStart = imageStart + IMAGE_DATA.length;
        byte[] meta = meta(imageStart, IMAGE_DATA.length, exifStart, exifItem.length);
        return concat(ftyp, meta, box("mdat", concat(IMAGE_DATA, exifItem)));
    }

    /** heic()가 만든 파일에서 Exif 항목이 시작하는 위치. */
    static int heicExifItemStart(byte[] heic) {
        return indexOf(heic, "mdat") + 4 + IMAGE_DATA.length;
    }

    private static byte[] meta(int imageOffset, int imageLength, int exifOffset, int exifLength) {
        byte[] infe1 = fullBox("infe", 2, concat(shortBytes(1), shortBytes(0), "hvc1".getBytes(StandardCharsets.US_ASCII), new byte[1]));
        byte[] infe2 = fullBox("infe", 2, concat(shortBytes(2), shortBytes(0), "Exif".getBytes(StandardCharsets.US_ASCII), new byte[1]));
        byte[] iinf = fullBox("iinf", 0, concat(shortBytes(2), infe1, infe2));

        ByteBuffer loc = ByteBuffer.allocate(2 + 2 + 2 * 16);
        loc.put((byte) 0x44).put((byte) 0x00).putShort((short) 2);
        loc.putShort((short) 1).putShort((short) 0).putShort((short) 0).putShort((short) 1).putInt(imageOffset).putInt(imageLength);
        loc.putShort((short) 2).putShort((short) 0).putShort((short) 0).putShort((short) 1).putInt(exifOffset).putInt(exifLength);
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
