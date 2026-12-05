package com.widyu.global.infrastructure.video;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Optional;
import net.bramp.ffmpeg.FFmpeg;
import net.bramp.ffmpeg.FFprobe;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 실제 FFmpeg로 길이 자르기를 확인한다. FFmpeg가 없는 환경(CI)에서는 건너뛴다.
 */
class FFmpegVideoTrimTest {

    private static final String FFMPEG_PATH = "/opt/homebrew/bin/ffmpeg";
    private static final String FFPROBE_PATH = "/opt/homebrew/bin/ffprobe";

    @Test
    @DisplayName("70초 영상을 자르면 60초 영상이 된다")
    void 일분을_넘는_영상은_60초로_잘린다() throws Exception {
        // given
        FFmpegVideoCompressionService service = service();
        File video = generateVideo(70);

        // when
        Optional<File> trimmed = service.trimToMaxDuration(video);

        // then
        assertThat(trimmed).isPresent();
        assertThat(service.extractDuration(trimmed.get())).isEqualTo(60);
        Files.deleteIfExists(video.toPath());
        Files.deleteIfExists(trimmed.get().toPath());
    }

    @Test
    @DisplayName("60초를 1초 미만으로 넘는 영상도 자른다")
    void 반올림하면_60초인_영상도_자른다() throws Exception {
        // given
        FFmpegVideoCompressionService service = service();
        File video = generateVideo(60.4);

        // when
        Optional<File> trimmed = service.trimToMaxDuration(video);

        // then
        assertThat(trimmed).isPresent();
        Files.deleteIfExists(video.toPath());
        Files.deleteIfExists(trimmed.get().toPath());
    }

    @Test
    @DisplayName("스트림 길이가 없는 MKV 영상도 컨테이너 길이로 판단해 60초로 자른다")
    void 스트림_길이가_없는_MKV도_60초로_잘린다() throws Exception {
        // given
        FFmpegVideoCompressionService service = service();
        File video = generateVideo(70, ".mkv");

        // when
        Optional<File> trimmed = service.trimToMaxDuration(video);

        // then
        assertThat(trimmed).isPresent();
        assertThat(service.extractDuration(trimmed.get())).isEqualTo(60);
        Files.deleteIfExists(video.toPath());
        Files.deleteIfExists(trimmed.get().toPath());
    }

    @Test
    @DisplayName("60초 이하 영상은 자르지 않는다")
    void 일분_이하_영상은_자르지_않는다() throws Exception {
        // given
        FFmpegVideoCompressionService service = service();
        File video = generateVideo(60);

        // when
        Optional<File> trimmed = service.trimToMaxDuration(video);

        // then
        assertThat(trimmed).isEmpty();
        Files.deleteIfExists(video.toPath());
    }

    @Test
    @DisplayName("다른 파일을 끌어오는 목록 형식은 분석하지 않고 압축 실패로 처리한다")
    void 다른_파일을_끌어오는_목록_형식은_분석하지_않는다() throws Exception {
        // given
        FFmpegVideoCompressionService service = service();
        File video = generateVideo(5);
        File list = Files.createTempFile("list_", ".mp4").toFile();
        Files.writeString(list.toPath(), "ffconcat version 1.0\nfile '" + video.getName() + "'\n");
        // 제한이 없으면 FFprobe가 목록이 가리키는 다른 파일까지 연다
        assertThat(new FFprobe(FFPROBE_PATH).probe(list.getAbsolutePath()).getFormat().format_name)
                .isEqualTo("concat");

        // when & then
        assertThatThrownBy(() -> service.extractDuration(list))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.FILE_UPLOAD_FAILED);
        Files.deleteIfExists(video.toPath());
        Files.deleteIfExists(list.toPath());
    }

    private FFmpegVideoCompressionService service() throws IOException {
        assumeTrue(new File(FFMPEG_PATH).exists(), "FFmpeg 없음 — 로컬 전용 테스트, CI 스킵");
        assumeTrue(new File(FFPROBE_PATH).exists(), "FFprobe 없음 — 로컬 전용 테스트, CI 스킵");
        return new FFmpegVideoCompressionService(
                new FFmpeg(FFMPEG_PATH, new RestrictedProcessFunction()),
                new FFprobe(FFPROBE_PATH, new RestrictedProcessFunction()));
    }

    private File generateVideo(double seconds) throws Exception {
        return generateVideo(seconds, ".mp4");
    }

    private File generateVideo(double seconds, String extension) throws Exception {
        File output = Files.createTempFile("trim_source_", extension).toFile();
        Process process = new ProcessBuilder(FFMPEG_PATH, "-y", "-loglevel", "error",
                "-f", "lavfi", "-i", "testsrc=size=160x120:rate=5",
                "-t", String.valueOf(seconds), "-c:v", "libx264", "-preset", "ultrafast", "-g", "5",
                output.getAbsolutePath())
                .redirectErrorStream(true)
                .start();
        assertThat(process.waitFor()).isZero();
        return output;
    }
}
