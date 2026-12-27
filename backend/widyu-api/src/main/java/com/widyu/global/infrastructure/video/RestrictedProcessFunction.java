package com.widyu.global.infrastructure.video;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import net.bramp.ffmpeg.ProcessFunction;

/**
 * FFmpeg, FFprobe 실행을 감싸 두 가지를 강제한다(#1252).
 * <ul>
 *   <li>입력은 로컬 파일로만 열고, 컨테이너 형식은 앨범이 받는 동영상 형식만 허용한다.
 *       재생목록이나 연결 목록처럼 다른 파일, 주소를 끌어오는 형식은 열지 않는다.</li>
 *   <li>프로세스가 상한 시간을 넘기면 강제 종료한다. 라이브러리는 출력이 끝날 때까지 읽고 나서야 종료를 기다리므로
 *       멈춘 프로세스를 죽여야 읽기가 끝나고, 0이 아닌 종료 코드가 IOException으로 기존 실패 경로를 탄다.</li>
 * </ul>
 */
public class RestrictedProcessFunction implements ProcessFunction {

    // AlbumMediaPolicy의 동영상 MIME과 맞춘 FFmpeg 입력 형식 이름(mp4, mov, 3gp는 mov, mkv와 webm은 matroska, wmv는 asf)
    static final String ALLOWED_INPUT_FORMATS = "mov,matroska,avi,flv,asf";
    // 2GB 원본을 1분 길이로 재인코딩하는 한 번의 실행 기준으로 넉넉히 잡는다
    static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(10);

    private final List<String> inputOptions;
    private final Duration timeout;

    public RestrictedProcessFunction() {
        this(List.of("-protocol_whitelist", "file", "-format_whitelist", ALLOWED_INPUT_FORMATS), DEFAULT_TIMEOUT);
    }

    RestrictedProcessFunction(List<String> inputOptions, Duration timeout) {
        this.inputOptions = inputOptions;
        this.timeout = timeout;
    }

    @Override
    public Process run(List<String> args) throws IOException {
        Process process = new ProcessBuilder(withInputOptions(args)).redirectErrorStream(true).start();
        Thread.ofVirtual().start(() -> killAfterTimeout(process));
        return process;
    }

    // 실행 파일 바로 뒤에 넣어 첫 입력(-i 또는 ffprobe 대상)에 적용한다. 버전 확인(-version)처럼 입력이 없는 호출은 그대로 둔다.
    private List<String> withInputOptions(List<String> args) {
        if (args.size() <= 2) {
            return args;
        }
        List<String> result = new ArrayList<>(args.size() + inputOptions.size());
        result.add(args.get(0));
        result.addAll(inputOptions);
        result.addAll(args.subList(1, args.size()));
        return result;
    }

    private void killAfterTimeout(Process process) {
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }
}
