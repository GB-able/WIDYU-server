package com.widyu.global.util;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import lombok.extern.slf4j.Slf4j;

/**
 * 사진 바이트에서 촬영 위치(EXIF GPS IFD, XMP의 GPS 속성)만 제자리에서 지운다(LLD-0196).
 *
 * <p>재인코딩하지 않으므로 화질, 회전(Orientation), 다른 메타데이터와 파일 길이가 그대로다.
 * 지원 형식은 JPEG(APP1), HEIC/HEIF(Exif 항목, XMP 항목), PNG(eXIf, iTXt XMP), WebP(EXIF, XMP 청크)다.
 * 위치 정보가 없거나 형식을 모르거나 구조가 손상되었으면 원본 배열을 그대로 돌려준다.
 */
@Slf4j
public final class PhotoLocationStripper {

    public enum Outcome { STRIPPED, NO_LOCATION, UNSUPPORTED, MALFORMED }

    /** {@code bytes}는 지웠으면 새 배열, 아니면 입력 배열 그대로다. */
    public record Result(byte[] bytes, Outcome outcome, String format) {
        public boolean stripped() {
            return outcome == Outcome.STRIPPED;
        }
    }

    private static final int GPS_IFD_POINTER_TAG = 0x8825;
    /** TIFF 자료형 번호(1~13)별 값 하나의 바이트 수. 0은 모르는 형식이다. */
    private static final int[] TIFF_TYPE_SIZES = {0, 1, 1, 2, 4, 8, 1, 1, 2, 4, 8, 4, 8, 4};
    private static final byte[] EXIF_HEADER = "Exif\0\0".getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] JPEG_XMP_HEADER = "http://ns.adobe.com/xap/1.0/\0".getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] PNG_XMP_KEYWORD = "XML:com.adobe.xmp\0".getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
    private static final Pattern XMP_GPS_ATTRIBUTE = Pattern.compile(
            "\\s[A-Za-z][\\w.-]*:(?i:gps)\\w*\\s*=\\s*(\"[^\"]*\"|'[^']*')");
    private static final Pattern XMP_GPS_ELEMENT = Pattern.compile(
            "<([A-Za-z][\\w.-]*:(?i:gps)\\w*)\\b[^>]*?(/>|>.*?</\\1\\s*>)", Pattern.DOTALL);

    private PhotoLocationStripper() {
    }

    /** objectKey는 해석 실패 로그에만 쓴다. 좌표나 파일 내용은 로그에 남기지 않는다. */
    public static Result strip(byte[] original, String objectKey) {
        String format = detectFormat(original);
        if (format == null) {
            return new Result(original, Outcome.UNSUPPORTED, "unknown");
        }

        byte[] work = original.clone();
        try {
            boolean changed = switch (format) {
                case "jpeg" -> stripJpeg(work);
                case "png" -> stripPng(work);
                case "webp" -> stripWebp(work);
                default -> stripHeif(work);
            };
            if (changed) {
                return new Result(work, Outcome.STRIPPED, format);
            }
            return new Result(original, Outcome.NO_LOCATION, format);
        } catch (RuntimeException e) {
            log.warn("사진 구조를 해석하지 못해 위치 정보 제거를 건너뜀: key={}, format={}", objectKey, format);
            return new Result(original, Outcome.MALFORMED, format);
        }
    }

    private static String detectFormat(byte[] d) {
        if (d == null || d.length < 12) {
            return null;
        }
        if (u8(d, 0) == 0xFF && u8(d, 1) == 0xD8 && u8(d, 2) == 0xFF) {
            return "jpeg";
        }
        if (startsWith(d, 0, d.length, PNG_SIGNATURE)) {
            return "png";
        }
        if (ascii(d, 0, 4).equals("RIFF") && ascii(d, 8, 4).equals("WEBP")) {
            return "webp";
        }
        if (ascii(d, 4, 4).equals("ftyp")) {
            return "heif";
        }
        return null;
    }

    // ── JPEG: SOS 전까지 세그먼트를 돈다 ─────────────────────────────────────

    private static boolean stripJpeg(byte[] d) {
        boolean changed = false;
        int i = 2;
        while (true) {
            require(i + 2 <= d.length);
            require(u8(d, i) == 0xFF);
            int marker = u8(d, i + 1);
            if (marker == 0xFF) {
                i++;
                continue;
            }
            if (marker == 0xDA || marker == 0xD9) {
                return changed;
            }
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                i += 2;
                continue;
            }
            require(i + 4 <= d.length);
            int length = u16be(d, i + 2);
            int payload = i + 4;
            int end = i + 2 + length;
            require(length >= 2 && end <= d.length);
            if (marker == 0xE1 && startsWith(d, payload, end, EXIF_HEADER)) {
                changed |= stripTiff(d, payload + EXIF_HEADER.length, end);
            } else if (marker == 0xE1 && startsWith(d, payload, end, JPEG_XMP_HEADER)) {
                changed |= blankXmpGps(d, payload, end);
            }
            i = end;
        }
    }

    // ── PNG: 청크를 돌고 바뀐 청크의 CRC를 다시 계산한다 ─────────────────────

    private static boolean stripPng(byte[] d) {
        boolean changed = false;
        int i = PNG_SIGNATURE.length;
        while (i + 12 <= d.length) {
            long length = u32be(d, i);
            int typeStart = i + 4;
            int data = i + 8;
            require(data + length + 4 <= d.length);
            int end = (int) (data + length);
            String type = ascii(d, typeStart, 4);

            boolean chunkChanged = false;
            if (type.equals("eXIf")) {
                chunkChanged = stripTiff(d, skipExifHeader(d, data, end), end);
            } else if (type.equals("iTXt") && startsWith(d, data, end, PNG_XMP_KEYWORD)) {
                chunkChanged = blankXmpGps(d, data, end);
            }
            if (chunkChanged) {
                CRC32 crc = new CRC32();
                crc.update(d, typeStart, end - typeStart);
                writeU32be(d, end, crc.getValue());
                changed = true;
            }
            if (type.equals("IEND")) {
                break;
            }
            i = end + 4;
        }
        return changed;
    }

    // ── WebP: RIFF 청크(리틀 엔디언 길이, 짝수 정렬) ────────────────────────

    private static boolean stripWebp(byte[] d) {
        boolean changed = false;
        int i = 12;
        while (i + 8 <= d.length) {
            String type = ascii(d, i, 4);
            long length = u32le(d, i + 4);
            int data = i + 8;
            require(data + length <= d.length);
            int end = (int) (data + length);
            if (type.equals("EXIF")) {
                changed |= stripTiff(d, skipExifHeader(d, data, end), end);
            } else if (type.equals("XMP ")) {
                changed |= blankXmpGps(d, data, end);
            }
            i = end + (int) (length & 1);
        }
        return changed;
    }

    // ── HEIC/HEIF: meta 상자의 iinf로 Exif·XMP 항목을 찾고 iloc로 위치를 구한다 ──

    private static boolean stripHeif(byte[] d) {
        int[] meta = findBox(d, 0, d.length, "meta");
        if (meta == null) {
            return false;
        }
        int childrenStart = meta[1] + 4;
        int[] iinf = findBox(d, childrenStart, meta[2], "iinf");
        int[] iloc = findBox(d, childrenStart, meta[2], "iloc");
        if (iinf == null || iloc == null) {
            return false;
        }
        Set<Long> exifItems = new HashSet<>();
        Set<Long> xmpItems = new HashSet<>();
        readItemInfos(d, iinf, exifItems, xmpItems);
        if (exifItems.isEmpty() && xmpItems.isEmpty()) {
            return false;
        }

        int[] idat = findBox(d, childrenStart, meta[2], "idat");
        Map<Long, long[]> ranges = readItemRanges(d, iloc, idat);
        boolean changed = false;
        for (Long itemId : exifItems) {
            long[] range = ranges.get(itemId);
            require(range != null);
            changed |= stripHeifExifItem(d, (int) range[0], (int) range[1]);
        }
        for (Long itemId : xmpItems) {
            long[] range = ranges.get(itemId);
            if (range != null) {
                changed |= blankXmpGps(d, (int) range[0], (int) range[1]);
            }
        }
        return changed;
    }

    /**
     * Exif 항목은 앞 4바이트가 TIFF 헤더까지의 거리다. 보통 6(`Exif\0\0`)이지만 0으로 적고 TIFF 헤더로 바로 시작하는 파일도 있어
     * 적힌 거리, 바로 뒤, `Exif\0\0` 뒤 순서로 TIFF 헤더를 찾는다.
     */
    private static boolean stripHeifExifItem(byte[] d, int start, int end) {
        require(start + 4 <= end);
        long declared = u32be(d, start);
        int body = start + 4;
        if (body + declared <= end && isTiffHeader(d, (int) (body + declared), end)) {
            return stripTiff(d, (int) (body + declared), end);
        }
        if (isTiffHeader(d, body, end)) {
            return stripTiff(d, body, end);
        }
        return stripTiff(d, skipExifHeader(d, body, end), end);
    }

    private static void readItemInfos(byte[] d, int[] iinf, Set<Long> exifItems, Set<Long> xmpItems) {
        int version = u8(d, iinf[1]);
        int entries = iinf[1] + 4;
        if (version == 0) {
            entries += 2;
        } else {
            entries += 4;
        }
        int i = entries;
        while (i + 8 <= iinf[2]) {
            int[] box = readBox(d, i, iinf[2]);
            if (ascii(d, i + 4, 4).equals("infe") && u8(d, box[1]) >= 2) {
                readItemInfo(d, box, exifItems, xmpItems);
            }
            i = box[2];
        }
    }

    private static void readItemInfo(byte[] d, int[] infe, Set<Long> exifItems, Set<Long> xmpItems) {
        int version = u8(d, infe[1]);
        int p = infe[1] + 4;
        long itemId;
        if (version == 2) {
            itemId = u16be(d, p);
            p += 2;
        } else {
            itemId = u32be(d, p);
            p += 4;
        }
        p += 2; // item_protection_index
        require(p + 4 <= infe[2]);
        String itemType = ascii(d, p, 4);
        p += 4;
        if (itemType.equals("Exif")) {
            exifItems.add(itemId);
            return;
        }
        if (!itemType.equals("mime")) {
            return;
        }
        int nameEnd = indexOfZero(d, p, infe[2]);
        int typeEnd = indexOfZero(d, nameEnd + 1, infe[2]);
        String contentType = new String(d, nameEnd + 1, typeEnd - nameEnd - 1, StandardCharsets.ISO_8859_1);
        if (contentType.equals("application/rdf+xml")) {
            xmpItems.add(itemId);
        }
    }

    /** 항목 번호별 [시작, 끝) 절대 위치. 한 구간(extent)으로 저장된 항목만 담는다. */
    private static Map<Long, long[]> readItemRanges(byte[] d, int[] iloc, int[] idat) {
        int version = u8(d, iloc[1]);
        int p = iloc[1] + 4;
        int offsetSize = u8(d, p) >> 4;
        int lengthSize = u8(d, p) & 0x0F;
        int baseOffsetSize = u8(d, p + 1) >> 4;
        int indexSize = 0;
        if (version == 1 || version == 2) {
            indexSize = u8(d, p + 1) & 0x0F;
        }
        p += 2;
        long itemCount;
        if (version < 2) {
            itemCount = u16be(d, p);
            p += 2;
        } else {
            itemCount = u32be(d, p);
            p += 4;
        }

        Map<Long, long[]> ranges = new HashMap<>();
        for (long n = 0; n < itemCount; n++) {
            long itemId;
            if (version < 2) {
                itemId = u16be(d, p);
                p += 2;
            } else {
                itemId = u32be(d, p);
                p += 4;
            }
            int constructionMethod = 0;
            if (version == 1 || version == 2) {
                constructionMethod = u16be(d, p) & 0x0F;
                p += 2;
            }
            p += 2; // data_reference_index
            long baseOffset = readSized(d, p, baseOffsetSize);
            p += baseOffsetSize;
            int extentCount = u16be(d, p);
            p += 2;
            long extentOffset = 0;
            long extentLength = 0;
            for (int e = 0; e < extentCount; e++) {
                p += indexSize;
                extentOffset = readSized(d, p, offsetSize);
                p += offsetSize;
                extentLength = readSized(d, p, lengthSize);
                p += lengthSize;
            }
            require(p <= iloc[2]);
            if (extentCount != 1 || extentLength <= 0 || constructionMethod > 1) {
                continue;
            }
            long start = baseOffset + extentOffset;
            if (constructionMethod == 1) {
                require(idat != null);
                start += idat[1];
            }
            require(start >= 0 && start + extentLength <= d.length);
            ranges.put(itemId, new long[] {start, start + extentLength});
        }
        return ranges;
    }

    // ── TIFF(EXIF) 공통: IFD0의 GPS 포인터를 따라가 GPS IFD를 지운다 ─────────────

    private static boolean isTiffHeader(byte[] d, int start, int end) {
        if (start < 0 || start + 8 > end) {
            return false;
        }
        String order = ascii(d, start, 2);
        if (order.equals("MM")) {
            return u16be(d, start + 2) == 42;
        }
        if (order.equals("II")) {
            return u16le(d, start + 2) == 42;
        }
        return false;
    }

    /**
     * GPS IFD의 바깥 데이터, 항목, 다음 IFD 포인터를 0으로 채우고 IFD0에서 GPS 포인터(0x8825) 항목을 뺀다.
     * 포인터를 0으로 바꾸면 TIFF 헤더를 IFD로 읽는 해석기가 생기므로 항목 자체를 지우고 뒤 항목을 당긴다.
     */
    private static boolean stripTiff(byte[] d, int start, int end) {
        require(isTiffHeader(d, start, end));
        Tiff tiff = new Tiff(d, start, end - start, ascii(d, start, 2).equals("II"));
        long ifd0 = tiff.u32(4);
        tiff.require(ifd0, 2);
        int entryCount = tiff.u16(ifd0);
        tiff.require(ifd0 + 2, 12L * entryCount + 4);

        for (int k = 0; k < entryCount; k++) {
            long entry = ifd0 + 2 + 12L * k;
            if (tiff.u16(entry) != GPS_IFD_POINTER_TAG) {
                continue;
            }
            clearGpsIfd(tiff, tiff.u32(entry + 8));
            tiff.removeEntry(ifd0, entryCount, k);
            return true;
        }
        return false;
    }

    private static void clearGpsIfd(Tiff tiff, long gpsIfd) {
        tiff.require(gpsIfd, 2);
        int count = tiff.u16(gpsIfd);
        tiff.require(gpsIfd + 2, 12L * count);
        for (int k = 0; k < count; k++) {
            long entry = gpsIfd + 2 + 12L * k;
            int type = tiff.u16(entry + 2);
            long valueCount = tiff.u32(entry + 4);
            if (type <= 0 || type >= TIFF_TYPE_SIZES.length) {
                continue;
            }
            long size = TIFF_TYPE_SIZES[type] * valueCount;
            long valueOffset = tiff.u32(entry + 8);
            if (size > 4 && tiff.contains(valueOffset, size)) {
                tiff.zero(valueOffset, size);
            }
        }
        long clearLength = 2 + 12L * count;
        if (tiff.contains(gpsIfd, clearLength + 4)) {
            clearLength += 4; // 다음 IFD 포인터
        }
        tiff.zero(gpsIfd, clearLength);
    }

    private static final class Tiff {
        private final byte[] d;
        private final int base;
        private final int length;
        private final boolean littleEndian;

        private Tiff(byte[] d, int base, int length, boolean littleEndian) {
            this.d = d;
            this.base = base;
            this.length = length;
            this.littleEndian = littleEndian;
        }

        boolean contains(long offset, long size) {
            return offset >= 0 && size >= 0 && offset + size <= length;
        }

        void require(long offset, long size) {
            PhotoLocationStripper.require(contains(offset, size));
        }

        int u16(long offset) {
            require(offset, 2);
            if (littleEndian) {
                return u16le(d, base + (int) offset);
            }
            return u16be(d, base + (int) offset);
        }

        long u32(long offset) {
            require(offset, 4);
            if (littleEndian) {
                return u32le(d, base + (int) offset);
            }
            return u32be(d, base + (int) offset);
        }

        void writeU16(long offset, int value) {
            int at = base + (int) offset;
            if (littleEndian) {
                d[at] = (byte) value;
                d[at + 1] = (byte) (value >> 8);
                return;
            }
            d[at] = (byte) (value >> 8);
            d[at + 1] = (byte) value;
        }

        void zero(long offset, long size) {
            int from = base + (int) offset;
            Arrays.fill(d, from, from + (int) size, (byte) 0);
        }

        /** k번째 항목을 빼고 뒤 항목과 다음 IFD 포인터를 12바이트 당긴 뒤, 남는 끝 12바이트를 0으로 채운다. */
        void removeEntry(long ifd, int entryCount, int k) {
            int entries = base + (int) ifd + 2;
            int tail = 12 * (entryCount - 1 - k) + 4;
            System.arraycopy(d, entries + 12 * (k + 1), d, entries + 12 * k, tail);
            Arrays.fill(d, entries + 12 * (entryCount - 1) + 4, entries + 12 * entryCount + 4, (byte) 0);
            writeU16(ifd, entryCount - 1);
        }
    }

    // ── XMP: GPS 속성과 요소를 같은 길이의 공백으로 덮는다 ─────────────────────

    private static boolean blankXmpGps(byte[] d, int start, int end) {
        // ISO-8859-1은 바이트와 문자가 1:1이라 찾은 위치가 그대로 바이트 위치다
        String text = new String(d, start, end - start, StandardCharsets.ISO_8859_1);
        boolean changed = blank(d, start, XMP_GPS_ELEMENT.matcher(text));
        changed |= blank(d, start, XMP_GPS_ATTRIBUTE.matcher(text));
        return changed;
    }

    private static boolean blank(byte[] d, int start, Matcher matcher) {
        boolean changed = false;
        while (matcher.find()) {
            Arrays.fill(d, start + matcher.start(), start + matcher.end(), (byte) ' ');
            changed = true;
        }
        return changed;
    }

    // ── 바이트 도우미 ─────────────────────────────────────────────────────

    private static int[] findBox(byte[] d, int start, int end, String type) {
        int i = start;
        while (i + 8 <= end) {
            int[] box = readBox(d, i, end);
            if (ascii(d, i + 4, 4).equals(type)) {
                return box;
            }
            i = box[2];
        }
        return null;
    }

    /** [상자 시작, 본문 시작, 상자 끝]. */
    private static int[] readBox(byte[] d, int start, int end) {
        long size = u32be(d, start);
        int header = 8;
        if (size == 1) {
            require(start + 16 <= end);
            size = (u32be(d, start + 8) << 32) | u32be(d, start + 12);
            header = 16;
        } else if (size == 0) {
            size = end - start;
        }
        require(size >= header && start + size <= end);
        return new int[] {start, start + header, (int) (start + size)};
    }

    private static int skipExifHeader(byte[] d, int start, int end) {
        if (startsWith(d, start, end, EXIF_HEADER)) {
            return start + EXIF_HEADER.length;
        }
        return start;
    }

    private static long readSized(byte[] d, int p, int size) {
        if (size == 0) {
            return 0;
        }
        if (size == 4) {
            return u32be(d, p);
        }
        require(size == 8);
        long value = (u32be(d, p) << 32) | u32be(d, p + 4);
        require(value >= 0);
        return value;
    }

    private static int indexOfZero(byte[] d, int start, int end) {
        for (int i = start; i < end; i++) {
            if (d[i] == 0) {
                return i;
            }
        }
        throw new MalformedPhotoException();
    }

    private static boolean startsWith(byte[] d, int start, int end, byte[] prefix) {
        if (start < 0 || start + prefix.length > end || end > d.length) {
            return false;
        }
        return Arrays.equals(d, start, start + prefix.length, prefix, 0, prefix.length);
    }

    private static String ascii(byte[] d, int start, int length) {
        require(start >= 0 && start + length <= d.length);
        return new String(d, start, length, StandardCharsets.ISO_8859_1);
    }

    private static int u8(byte[] d, int i) {
        return d[i] & 0xFF;
    }

    private static int u16be(byte[] d, int i) {
        return (u8(d, i) << 8) | u8(d, i + 1);
    }

    private static int u16le(byte[] d, int i) {
        return u8(d, i) | (u8(d, i + 1) << 8);
    }

    private static long u32be(byte[] d, int i) {
        return ((long) u8(d, i) << 24) | (u8(d, i + 1) << 16) | (u8(d, i + 2) << 8) | u8(d, i + 3);
    }

    private static long u32le(byte[] d, int i) {
        return u8(d, i) | (u8(d, i + 1) << 8) | (u8(d, i + 2) << 16) | ((long) u8(d, i + 3) << 24);
    }

    private static void writeU32be(byte[] d, int i, long value) {
        d[i] = (byte) (value >> 24);
        d[i + 1] = (byte) (value >> 16);
        d[i + 2] = (byte) (value >> 8);
        d[i + 3] = (byte) value;
    }

    private static void require(boolean condition) {
        if (!condition) {
            throw new MalformedPhotoException();
        }
    }

    private static final class MalformedPhotoException extends RuntimeException {
        private MalformedPhotoException() {
            super(null, null, false, false);
        }
    }
}
