package com.widyu.heart.application;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * ver3 판정 서버가 남긴 판정 기록 CSV를 zip으로 묶는다(LLD-0241).
 *
 * <p>ver3의 기록 볼륨을 읽기 전용으로 연결한 폴더를 읽는다. 바로 아래의 CSV만 담으므로 옆 폴더의 판정 상태와
 * 하위 폴더의 가명 기록은 나가지 않는다. 링크를 따라가면 이 컨테이너의 다른 파일(비밀 키 등)이 담길 수 있어
 * 링크는 담지 않는다. 내용은 해석하지 않고 로그에도 남기지 않는다.
 */
@Service
public class Stage0RecordService {

    private final Path recordDir;

    public Stage0RecordService(@Value("${ai.stage0.record-dir}") Path recordDir) {
        this.recordDir = recordDir;
    }

    public byte[] zip() {
        List<Path> records = records();
        if (records.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "내려받을 ver3 판정 기록이 없습니다.");
        }
        // ponytail: 기록이 하루 수 KB라 메모리에서 묶는다. 수십 MB로 커지면 스트리밍 응답으로 바꾼다.
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Path record : records) {
                zip.putNextEntry(new ZipEntry(record.getFileName().toString()));
                try (InputStream in = Files.newInputStream(record, NOFOLLOW_LINKS)) {
                    in.transferTo(zip);
                }
                zip.closeEntry();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    /** ver3가 없는 서버는 볼륨이 비어 있어 폴더가 없다. */
    private List<Path> records() {
        if (!Files.isDirectory(recordDir, NOFOLLOW_LINKS)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(recordDir)) {
            return files.filter(file -> Files.isRegularFile(file, NOFOLLOW_LINKS))
                    .filter(file -> file.getFileName().toString().endsWith(".csv"))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
