package com.widyu.heart.application;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("Stage0RecordService 단위 테스트")
class Stage0RecordServiceTest {

    @TempDir private Path volume;

    @Test
    @DisplayName("기록을 묶으면 기록 폴더 바로 아래의 CSV만 내용 그대로 담는다")
    void 기록을_묶으면_기록_폴더_바로_아래의_CSV만_내용_그대로_담는다() throws IOException {
        // given
        Path logs = Files.createDirectory(volume.resolve("logs"));
        Files.writeString(logs.resolve("state_daily.csv"), "member_id,상태\n28,모름\n");
        Files.writeString(logs.resolve("alerts.cols-20261220.csv"), "옛 열\n");
        Files.writeString(logs.resolve("alerts.csv.tmp"), "쓰는 중");
        Files.writeString(Files.createDirectory(logs.resolve("pseudonymized")).resolve("alerts.csv"), "가명");
        Files.writeString(Files.createDirectory(volume.resolve("state")).resolve("28.pkl"), "상태");

        Path secret = Files.writeString(volume.resolve("secret.json"), "비밀");
        Files.createSymbolicLink(logs.resolve("suppressed.csv"), secret);

        // when
        Map<String, String> entries = unzip(new Stage0RecordService(logs).zip());

        // then
        assertThat(entries).containsExactly(
                Map.entry("alerts.cols-20261220.csv", "옛 열\n"),
                Map.entry("state_daily.csv", "member_id,상태\n28,모름\n"));
    }

    @Test
    @DisplayName("기록 폴더가 없으면 찾을 수 없다는 예외가 발생한다")
    void 기록_폴더가_없으면_찾을_수_없다는_예외가_발생한다() {
        // when & then
        assertNotFound(volume.resolve("logs"));
    }

    @Test
    @DisplayName("기록 폴더에 CSV가 없으면 찾을 수 없다는 예외가 발생한다")
    void 기록_폴더에_CSV가_없으면_찾을_수_없다는_예외가_발생한다() {
        // when & then
        assertNotFound(volume);
    }

    @Test
    @DisplayName("기록 폴더가 다른 폴더를 가리키는 링크면 찾을 수 없다는 예외가 발생한다")
    void 기록_폴더가_링크면_찾을_수_없다는_예외가_발생한다() throws IOException {
        // given
        Path other = Files.createDirectory(volume.resolve("other"));
        Files.writeString(other.resolve("other.csv"), "다른 자료");

        // when & then
        assertNotFound(Files.createSymbolicLink(volume.resolve("logs"), other));
    }

    private void assertNotFound(Path recordDir) {
        assertThatThrownBy(() -> new Stage0RecordService(recordDir).zip())
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    private Map<String, String> unzip(byte[] bytes) throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                entries.put(entry.getName(), new String(zip.readAllBytes(), UTF_8));
            }
        }
        return entries;
    }
}
