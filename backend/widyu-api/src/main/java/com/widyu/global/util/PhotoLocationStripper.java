package com.widyu.global.util;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import lombok.extern.slf4j.Slf4j;

/**
 * 사진 바이트에서 촬영 위치(EXIF GPS IFD, XMP의 GPS 속성)만 제자리에서 지운다(LLD-0196).
 *
 * <p>재인코딩하지 않으므로 화질, 회전(Orientation), 다른 메타데이터와 파일 길이가 그대로다.
 * 지원 형식은 JPEG(APP1), HEIC/HEIF(Exif 항목, XMP 항목), PNG(eXIf, iTXt XMP), WebP(EXIF, XMP 청크)다.
 * 예외로 PNG의 압축된 XMP에 GPS가 있으면 그 청크만 압축 없이 다시 써서 길이가 달라진다.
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
    private static final int EXIF_IFD_POINTER_TAG = 0x8769;
    private static final int MAX_SUB_IFD_DEPTH = 4;
    /** TIFF 한 블록에서 겹침을 검사할 구간 수 상한. 정상 사진은 수십~수백 개다. */
    private static final int MAX_TIFF_RANGES = 4096;
    private static final int INTEROP_IFD_POINTER_TAG = 0xA005;
    private static final int THUMBNAIL_OFFSET_TAG = 0x0201;
    private static final int THUMBNAIL_LENGTH_TAG = 0x0202;
    /** 사진 한 장에서 풀어 볼 압축 XMP의 합계 상한. */
    private static final int MAX_INFLATED_XMP_BYTES = 4 * 1024 * 1024;
    /** TIFF 자료형 번호(1~13)별 값 하나의 바이트 수. 0은 모르는 형식이다. */
    private static final int[] TIFF_TYPE_SIZES = {0, 1, 1, 2, 4, 8, 1, 1, 2, 4, 8, 4, 8, 4};
    private static final byte[] EXIF_HEADER = "Exif\0\0".getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] JPEG_XMP_HEADER = "http://ns.adobe.com/xap/1.0/\0".getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] PNG_XMP_KEYWORD = "XML:com.adobe.xmp\0".getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};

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
            byte[] stripped = switch (format) {
                case "jpeg" -> changedOrNull(work, stripJpeg(work));
                case "png" -> stripPng(work);
                case "webp" -> changedOrNull(work, stripWebp(work));
                default -> changedOrNull(work, stripHeif(work));
            };
            if (stripped != null) {
                return new Result(stripped, Outcome.STRIPPED, format);
            }
            return new Result(original, Outcome.NO_LOCATION, format);
        } catch (RuntimeException e) {
            log.warn("사진 구조를 해석하지 못해 위치 정보 제거를 건너뜀: key={}, format={}", objectKey, format);
            return new Result(original, Outcome.MALFORMED, format);
        }
    }

    private static byte[] changedOrNull(byte[] work, boolean changed) {
        if (changed) {
            return work;
        }
        return null;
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

    /**
     * 바뀐 것이 없으면 null이다. 압축된 XMP(iTXt)에 GPS가 있으면 그 청크만 압축 없는 iTXt로 다시 써서 파일 길이가 달라진다.
     * PNG 청크는 절대 오프셋으로 서로를 가리키지 않아 청크 길이가 바뀌어도 다른 구조는 그대로다.
     */
    private static byte[] stripPng(byte[] d) {
        boolean changed = false;
        Map<Integer, byte[]> replacements = new TreeMap<>();
        int inflated = 0;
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
                int flag = data + PNG_XMP_KEYWORD.length;
                require(flag + 2 <= end);
                int text = indexOfZero(d, indexOfZero(d, flag + 2, end) + 1, end) + 1;
                if (d[flag] == 0) {
                    chunkChanged = blankXmpGps(d, text, end);
                } else {
                    // 압축 해제량은 사진 한 장 전체로 제한한다
                    require(u8(d, flag + 1) == 0); // 압축 방식 0(zlib)만 정의되어 있다
                    byte[] xmp = inflate(d, text, end, MAX_INFLATED_XMP_BYTES - inflated);
                    inflated += xmp.length;
                    byte[] replacement = uncompressedXmpWithoutGps(d, data, flag, text, xmp);
                    if (replacement != null) {
                        replacements.put(i, replacement);
                    }
                }
            }
            if (chunkChanged) {
                writeU32be(d, end, crcOf(d, typeStart, end));
                changed = true;
            }
            if (type.equals("IEND")) {
                break;
            }
            i = end + 4;
        }
        if (replacements.isEmpty()) {
            return changedOrNull(d, changed);
        }
        return rebuildPng(d, replacements);
    }

    /** 풀어 둔 iTXt 본문의 GPS를 덮는다. GPS가 없으면 null, 있으면 압축 플래그를 0으로 바꾼 새 청크 데이터다. */
    private static byte[] uncompressedXmpWithoutGps(byte[] d, int data, int flag, int text, byte[] xmp) {
        if (!blankXmpGps(xmp, 0, xmp.length)) {
            return null;
        }
        byte[] header = Arrays.copyOfRange(d, data, text);
        header[flag - data] = 0;
        return concat(header, xmp);
    }

    private static byte[] inflate(byte[] d, int start, int end, int limit) {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(d, start, end - start);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            while (!inflater.finished()) {
                int n = inflater.inflate(buffer);
                require(n > 0 || !(inflater.needsInput() || inflater.needsDictionary()));
                out.write(buffer, 0, n);
                require(out.size() <= limit);
            }
            return out.toByteArray();
        } catch (DataFormatException e) {
            throw new MalformedPhotoException();
        } finally {
            inflater.end();
        }
    }

    /** replacements: 청크 시작 위치 → 새 청크 데이터. 길이, 종류, 데이터, CRC를 다시 쓴다. */
    private static byte[] rebuildPng(byte[] d, Map<Integer, byte[]> replacements) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(d.length + 1024);
        int copied = 0;
        for (Map.Entry<Integer, byte[]> replacement : replacements.entrySet()) {
            int chunk = replacement.getKey();
            byte[] data = replacement.getValue();
            int chunkEnd = (int) (chunk + 12 + u32be(d, chunk));
            out.write(d, copied, chunk - copied);
            byte[] rewritten = new byte[12 + data.length];
            writeU32be(rewritten, 0, data.length);
            System.arraycopy(d, chunk + 4, rewritten, 4, 4);
            System.arraycopy(data, 0, rewritten, 8, data.length);
            writeU32be(rewritten, 8 + data.length, crcOf(rewritten, 4, 8 + data.length));
            out.writeBytes(rewritten);
            copied = chunkEnd;
        }
        out.write(d, copied, d.length - copied);
        return out.toByteArray();
    }

    private static long crcOf(byte[] d, int start, int end) {
        CRC32 crc = new CRC32();
        crc.update(d, start, end - start);
        return crc.getValue();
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
        if (iinf == null) {
            return false;
        }
        Set<Long> exifItems = new HashSet<>();
        Set<Long> xmpItems = new HashSet<>();
        readItemInfos(d, iinf, exifItems, xmpItems);
        if (exifItems.isEmpty() && xmpItems.isEmpty()) {
            return false;
        }
        // 위치 메타데이터 항목이 있는데 위치를 구할 수 없으면 검사하지 못한 것이다
        int[] iloc = findBox(d, childrenStart, meta[2], "iloc");
        require(iloc != null);

        int[] idat = findBox(d, childrenStart, meta[2], "idat");
        Set<Long> targets = new HashSet<>(exifItems);
        targets.addAll(xmpItems);
        Map<Long, List<long[]>> extents = readItemExtents(d, iloc, idat, targets);
        // 구간이 겹치면 이어 붙인 크기가 입력보다 커질 수 있어, 모든 항목을 합쳐 입력 크기를 넘지 않게 막는다
        long gathered = 0;
        for (Long itemId : exifItems) {
            gathered += totalLength(extents.get(itemId));
        }
        for (Long itemId : xmpItems) {
            gathered += totalLength(extents.get(itemId));
        }
        require(gathered <= d.length);
        requireDisjoint(extents);
        boolean changed = false;
        for (Long itemId : exifItems) {
            byte[] item = gather(d, extents.get(itemId));
            if (stripHeifExifItem(item, 0, item.length)) {
                scatter(item, d, extents.get(itemId));
                changed = true;
            }
        }
        for (Long itemId : xmpItems) {
            byte[] item = gather(d, extents.get(itemId));
            if (blankXmpGps(item, 0, item.length)) {
                scatter(item, d, extents.get(itemId));
                changed = true;
            }
        }
        return changed;
    }

    /** 구간이 겹치면 되돌려 쓸 때 앞서 지운 바이트를 원본으로 덮을 수 있어 손상으로 본다. */
    private static void requireDisjoint(Map<Long, List<long[]>> extents) {
        List<long[]> all = new ArrayList<>();
        for (List<long[]> itemExtents : extents.values()) {
            all.addAll(itemExtents);
        }
        all.sort((a, b) -> Long.compare(a[0], b[0]));
        for (int i = 1; i < all.size(); i++) {
            require(all.get(i)[0] >= all.get(i - 1)[1]);
        }
    }

    private static long totalLength(List<long[]> extents) {
        require(extents != null);
        long total = 0;
        for (long[] extent : extents) {
            total += extent[1] - extent[0];
        }
        return total;
    }

    /** 항목이 여러 구간(extent)에 나뉘어 있으면 iloc 순서대로 이어 붙인다. 위치를 구하지 못한 항목은 해석 실패다. */
    private static byte[] gather(byte[] d, List<long[]> extents) {
        require(extents != null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (long[] extent : extents) {
            out.write(d, (int) extent[0], (int) (extent[1] - extent[0]));
        }
        return out.toByteArray();
    }

    private static void scatter(byte[] item, byte[] d, List<long[]> extents) {
        int offset = 0;
        for (long[] extent : extents) {
            int length = (int) (extent[1] - extent[0]);
            System.arraycopy(item, offset, d, (int) extent[0], length);
            offset += length;
        }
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

    /**
     * targets 항목의 구간 [시작, 끝) 절대 위치 목록. 다른 항목을 참조하는 방식(구성 방식 2)은 담지 않는다.
     * 구간 수는 할당 전에 남은 iloc 바이트로 검사해, 손상된 구간 수가 큰 할당과 반복을 만들지 못하게 한다.
     */
    private static Map<Long, List<long[]>> readItemExtents(byte[] d, int[] iloc, int[] idat, Set<Long> targets) {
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

        Map<Long, List<long[]>> items = new HashMap<>();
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
            int extentBytes = indexSize + offsetSize + lengthSize;
            require(p + (long) extentCount * extentBytes <= iloc[2]);
            if (!targets.contains(itemId)) {
                p += extentCount * extentBytes;
                continue;
            }
            List<long[]> extents = new ArrayList<>(extentCount);
            for (int e = 0; e < extentCount; e++) {
                p += indexSize;
                long extentOffset = readSized(d, p, offsetSize);
                p += offsetSize;
                long extentLength = readSized(d, p, lengthSize);
                p += lengthSize;
                // 조작된 큰 오프셋의 합이 long을 넘어 음수로 감기지 않게 한다(넘치면 ArithmeticException → MALFORMED)
                long start = Math.addExact(baseOffset, extentOffset);
                if (constructionMethod == 1 && idat != null) {
                    start = Math.addExact(start, idat[1]);
                }
                extents.add(new long[] {start, Math.addExact(start, extentLength)});
            }
            require(p <= iloc[2]);
            if (constructionMethod > 1 || (constructionMethod == 1 && idat == null)) {
                continue;
            }
            // 구성 방식 1은 idat 본문 안, 방식 0은 파일 안이어야 한다. 벗어나면 다른 상자의 바이트를 고칠 수 있다
            long lower = 0;
            long upper = d.length;
            if (constructionMethod == 1) {
                lower = idat[1];
                upper = idat[2];
            }
            if (!validExtents(extents, lower, upper)) {
                continue;
            }
            items.put(itemId, extents);
        }
        return items;
    }

    /** 길이 0(파일 끝까지)은 이미지 항목에서만 쓰여 메타데이터 항목으로 받지 않는다. */
    private static boolean validExtents(List<long[]> extents, long lower, long upper) {
        if (extents.isEmpty()) {
            return false;
        }
        for (long[] extent : extents) {
            if (extent[0] < lower || extent[1] <= extent[0] || extent[1] > upper) {
                return false;
            }
        }
        return true;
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
     * 지울 구간이 남길 구간(keptRanges)과 겹치면 손상으로 보고 아무것도 쓰지 않는다.
     */
    private static boolean stripTiff(byte[] d, int start, int end) {
        require(isTiffHeader(d, start, end));
        Tiff tiff = new Tiff(d, start, end - start, ascii(d, start, 2).equals("II"));
        long ifd0 = tiff.u32(4);
        tiff.require(ifd0, 2);
        int entryCount = tiff.u16(ifd0);
        tiff.require(ifd0 + 2, 12L * entryCount + 4);

        int gpsIndex = -1;
        for (int k = 0; k < entryCount; k++) {
            if (tiff.u16(ifd0 + 2 + 12L * k) == GPS_IFD_POINTER_TAG) {
                require(gpsIndex < 0); // GPS 포인터가 둘이면 하나만 지우고 남길 수 있어 손상으로 본다
                gpsIndex = k;
            }
        }
        if (gpsIndex < 0) {
            return false;
        }

        List<long[]> gpsRanges = gpsRanges(tiff, tiff.u32(ifd0 + 2 + 12L * gpsIndex + 8));
        requireNoOverlap(gpsRanges, keptRanges(tiff, ifd0, gpsIndex));
        for (long[] gps : gpsRanges) {
            tiff.zero(gps[0], gps[1] - gps[0]);
        }
        tiff.removeEntry(ifd0, entryCount, gpsIndex);
        return true;
    }

    /**
     * 두 구간 목록이 겹치지 않는지 시작 위치로 정렬한 뒤 한 번에 훑어 확인한다(O(n log n)).
     * 정상 파일은 각 수십 개다. 상한을 넘는 조작 파일은 비교하기 전에 손상으로 본다.
     */
    private static void requireNoOverlap(List<long[]> removed, List<long[]> kept) {
        require(removed.size() <= MAX_TIFF_RANGES && kept.size() <= MAX_TIFF_RANGES);
        removed.sort((a, b) -> Long.compare(a[0], b[0]));
        kept.sort((a, b) -> Long.compare(a[0], b[0]));
        int i = 0;
        int j = 0;
        while (i < removed.size() && j < kept.size()) {
            long[] r = removed.get(i);
            long[] k = kept.get(j);
            if (r[1] <= k[0]) {
                i++;
            } else if (k[1] <= r[0]) {
                j++;
            } else {
                throw new MalformedPhotoException();
            }
        }
    }

    /** 지울 구간: GPS IFD(항목 수, 항목, 다음 IFD 포인터)와 4바이트를 넘는 값. 값 위치를 모르거나 블록 밖이면 손상이다. */
    private static List<long[]> gpsRanges(Tiff tiff, long gpsIfd) {
        tiff.require(gpsIfd, 2);
        int count = tiff.u16(gpsIfd);
        tiff.require(gpsIfd + 2, 12L * count);
        List<long[]> ranges = new ArrayList<>();
        long length = 2 + 12L * count;
        if (tiff.contains(gpsIfd, length + 4)) {
            length += 4;
        }
        ranges.add(new long[] {gpsIfd, gpsIfd + length});
        for (int k = 0; k < count; k++) {
            long entry = gpsIfd + 2 + 12L * k;
            long size = valueSize(tiff, entry);
            require(size >= 0);
            if (size > 4) {
                long valueOffset = tiff.u32(entry + 8);
                tiff.require(valueOffset, size);
                ranges.add(new long[] {valueOffset, valueOffset + size});
            }
        }
        return ranges;
    }

    /**
     * 남겨야 할 구간: TIFF 헤더, IFD0, Exif IFD, Interop IFD, IFD1(썸네일)의 항목 표와 4바이트를 넘는 값, 썸네일 본문.
     * 손상된 GPS 오프셋이 이 구간을 가리키면 지우지 않고 손상으로 본다.
     */
    private static List<long[]> keptRanges(Tiff tiff, long ifd0, int gpsIndex) {
        List<long[]> ranges = new ArrayList<>();
        ranges.add(new long[] {0, 8});
        Set<Long> visited = new HashSet<>();
        keepIfd(tiff, ifd0, gpsIndex, ranges, visited, 0);
        long nextIfd = tiff.u32(ifd0 + 2 + 12L * tiff.u16(ifd0));
        if (nextIfd != 0) {
            keepIfd(tiff, nextIfd, -1, ranges, visited, 0);
        }
        return ranges;
    }

    private static void keepIfd(Tiff tiff, long ifd, int skipIndex, List<long[]> ranges, Set<Long> visited,
                                int depth) {
        // 정상 파일은 IFD0 → Exif IFD → Interop IFD로 두 단계다. 더 깊으면 조작된 사슬로 보고 재귀를 끊는다.
        // StackOverflowError는 Exception이 아니라 앨범 마무리의 정리(catch)까지 건너뛰기 때문이다
        require(depth <= MAX_SUB_IFD_DEPTH);
        // 같은 IFD를 두 번 보지 않아 순환, 중복 참조가 반복과 할당을 늘리지 못하게 한다
        if (!visited.add(ifd) || !tiff.contains(ifd, 2)) {
            return;
        }
        int count = tiff.u16(ifd);
        long length = 2 + 12L * count + 4;
        if (!tiff.contains(ifd, length)) {
            return;
        }
        ranges.add(new long[] {ifd, ifd + length});
        long thumbnailOffset = -1;
        long thumbnailLength = -1;
        for (int k = 0; k < count; k++) {
            if (k == skipIndex) {
                continue;
            }
            long entry = ifd + 2 + 12L * k;
            int tag = tiff.u16(entry);
            long size = valueSize(tiff, entry);
            long value = tiff.u32(entry + 8);
            if (size > 4 && tiff.contains(value, size)) {
                ranges.add(new long[] {value, value + size});
            }
            if (tag == EXIF_IFD_POINTER_TAG || tag == INTEROP_IFD_POINTER_TAG) {
                keepIfd(tiff, value, -1, ranges, visited, depth + 1);
            } else if (tag == THUMBNAIL_OFFSET_TAG) {
                thumbnailOffset = value;
            } else if (tag == THUMBNAIL_LENGTH_TAG) {
                thumbnailLength = value;
            }
        }
        if (thumbnailOffset >= 0 && thumbnailLength > 0 && tiff.contains(thumbnailOffset, thumbnailLength)) {
            ranges.add(new long[] {thumbnailOffset, thumbnailOffset + thumbnailLength});
        }
    }

    /** 값의 바이트 수. 자료형 번호를 모르면 -1이다. */
    private static long valueSize(Tiff tiff, long entry) {
        int type = tiff.u16(entry + 2);
        if (type <= 0 || type >= TIFF_TYPE_SIZES.length) {
            return -1;
        }
        return TIFF_TYPE_SIZES[type] * tiff.u32(entry + 4);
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

    // ── XMP: 태그를 읽어 GPS 요소와 속성을 같은 길이의 공백으로 덮는다 ─────────────

    /**
     * 이름(접두사를 뗀 로컬 이름)이 GPS로 시작하는 요소는 시작 태그부터 끝 태그까지, 시작 태그 안 속성은 이름부터 값까지 덮는다.
     * 텍스트, 주석, CDATA, 처리 지시는 건드리지 않는다. 네임스페이스 선언(xmlns)은 남긴다.
     * 여는 태그와 닫는 태그가 짝이 맞지 않거나 끝까지 닫히지 않으면 손상이다.
     * ponytail: DTD, 엔터티를 해석하지 않는 최소 토크나이저다. XMP 사양은 DTD를 쓰지 않는다
     */
    private static boolean blankXmpGps(byte[] d, int start, int end) {
        // ISO-8859-1은 바이트와 문자가 1:1이라 찾은 위치가 그대로 바이트 위치다
        String x = new String(d, start, end - start, StandardCharsets.ISO_8859_1);
        boolean changed = false;
        Deque<String> open = new ArrayDeque<>();
        int gpsDepth = -1;
        int gpsStart = -1;
        String gpsName = null;
        int i = x.indexOf('<');
        while (i >= 0) {
            int afterMarkup = skipMarkup(x, i);
            if (afterMarkup >= 0) {
                i = x.indexOf('<', afterMarkup);
                continue;
            }
            int tagEnd = tagEnd(x, i);
            boolean closing = x.charAt(i + 1) == '/';
            int nameStart = i + 1;
            if (closing) {
                nameStart++;
            }
            int nameEnd = nameEnd(x, nameStart, tagEnd);
            String name = x.substring(nameStart, nameEnd);
            require(!name.isEmpty());
            boolean selfClosing = !closing && x.charAt(tagEnd - 1) == '/';

            if (closing) {
                // 여는 태그와 이름이 맞지 않으면 구조를 믿을 수 없다
                require(!open.isEmpty() && open.pop().equals(name));
                if (open.size() == gpsDepth && name.equals(gpsName)) {
                    Arrays.fill(d, start + gpsStart, start + tagEnd + 1, (byte) ' ');
                    changed = true;
                    gpsDepth = -1;
                }
            } else if (gpsDepth < 0 && isGpsName(name) && selfClosing) {
                Arrays.fill(d, start + i, start + tagEnd + 1, (byte) ' ');
                changed = true;
            } else if (gpsDepth < 0 && isGpsName(name)) {
                gpsDepth = open.size();
                gpsStart = i;
                gpsName = name;
            } else if (gpsDepth < 0) {
                changed |= blankGpsAttributes(d, start, x, nameEnd, tagEnd);
            }
            if (!closing && !selfClosing) {
                open.push(name);
            }
            i = x.indexOf('<', tagEnd + 1);
        }
        require(open.isEmpty());
        return changed;
    }

    /** 주석, CDATA, 처리 지시, 선언이면 그 끝 다음 위치, 아니면 -1. */
    private static int skipMarkup(String x, int i) {
        if (x.startsWith("<!--", i)) {
            return afterToken(x, "-->", i + 4);
        }
        if (x.startsWith("<![CDATA[", i)) {
            return afterToken(x, "]]>", i + 9);
        }
        if (x.startsWith("<?", i)) {
            return afterToken(x, "?>", i + 2);
        }
        if (x.startsWith("<!", i)) {
            return afterToken(x, ">", i + 2);
        }
        return -1;
    }

    private static int afterToken(String x, String token, int from) {
        int at = x.indexOf(token, from);
        require(at >= 0);
        return at + token.length();
    }

    /** 따옴표 안의 '>'는 건너뛰고 태그를 닫는 '>' 위치. */
    private static int tagEnd(String x, int i) {
        char quote = 0;
        for (int k = i + 1; k < x.length(); k++) {
            char c = x.charAt(k);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                return k;
            }
        }
        throw new MalformedPhotoException();
    }

    private static int nameEnd(String x, int from, int limit) {
        int k = from;
        while (k < limit && !Character.isWhitespace(x.charAt(k)) && "/>=".indexOf(x.charAt(k)) < 0) {
            k++;
        }
        return k;
    }

    private static int skipSpaces(String x, int k, int limit) {
        while (k < limit && Character.isWhitespace(x.charAt(k))) {
            k++;
        }
        return k;
    }

    private static boolean blankGpsAttributes(byte[] d, int start, String x, int from, int tagEnd) {
        boolean changed = false;
        int k = skipSpaces(x, from, tagEnd);
        while (k < tagEnd && x.charAt(k) != '/') {
            int attrStart = k;
            int attrNameEnd = nameEnd(x, k, tagEnd);
            String attr = x.substring(attrStart, attrNameEnd);
            k = skipSpaces(x, attrNameEnd, tagEnd);
            require(!attr.isEmpty() && k < tagEnd && x.charAt(k) == '=');
            k = skipSpaces(x, k + 1, tagEnd);
            require(k < tagEnd && (x.charAt(k) == '"' || x.charAt(k) == '\''));
            int valueEnd = x.indexOf(x.charAt(k), k + 1);
            require(valueEnd > k && valueEnd < tagEnd);
            boolean namespaceDeclaration = attr.equals("xmlns") || attr.startsWith("xmlns:");
            if (!namespaceDeclaration && isGpsName(attr)) {
                Arrays.fill(d, start + attrStart, start + valueEnd + 1, (byte) ' ');
                changed = true;
            }
            k = skipSpaces(x, valueEnd + 1, tagEnd);
        }
        return changed;
    }

    private static boolean isGpsName(String qualifiedName) {
        String local = qualifiedName.substring(qualifiedName.indexOf(':') + 1);
        return local.regionMatches(true, 0, "gps", 0, 3);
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

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] joined = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, joined, first.length, second.length);
        return joined;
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
