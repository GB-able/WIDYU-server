package com.widyu.global.infrastructure.video;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RestrictedProcessFunctionTest {

    @Test
    @DisplayName("입력 제한 옵션을 실행 파일 바로 뒤, 나머지 인자 앞에 넣는다")
    void 입력_제한_옵션을_실행_파일_바로_뒤에_넣는다() throws Exception {
        // given
        RestrictedProcessFunction function = new RestrictedProcessFunction();

        // when
        Process process = function.run(List.of("echo", "-i", "input.mp4"));
        String output = readAll(process.getInputStream());

        // then
        assertThat(output.trim()).isEqualTo(
                "-protocol_whitelist file -format_whitelist " + RestrictedProcessFunction.ALLOWED_INPUT_FORMATS
                        + " -i input.mp4");
    }

    @Test
    @DisplayName("버전 확인처럼 입력이 없는 호출에는 옵션을 넣지 않는다")
    void 입력이_없는_호출에는_옵션을_넣지_않는다() throws Exception {
        // given
        RestrictedProcessFunction function = new RestrictedProcessFunction();

        // when
        Process process = function.run(List.of("echo", "-version"));

        // then
        assertThat(readAll(process.getInputStream()).trim()).isEqualTo("-version");
    }

    @Test
    @DisplayName("상한 시간을 넘긴 프로세스는 강제 종료되어 출력 읽기가 끝나고 실패 코드로 끝난다")
    void 상한_시간을_넘긴_프로세스는_강제_종료된다() throws Exception {
        // given
        RestrictedProcessFunction function = new RestrictedProcessFunction(List.of(), Duration.ofMillis(300));
        long startedAt = System.nanoTime();

        // when
        Process process = function.run(List.of("sleep", "30"));
        readAll(process.getInputStream());
        int exitCode = process.waitFor();

        // then
        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(Duration.ofSeconds(10));
        assertThat(exitCode).isNotZero();
    }

    private String readAll(InputStream in) throws Exception {
        return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
}
