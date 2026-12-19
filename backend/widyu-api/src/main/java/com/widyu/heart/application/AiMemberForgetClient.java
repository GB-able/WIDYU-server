package com.widyu.heart.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.widyu.global.properties.AiProperties;
import com.widyu.global.properties.Stage0Properties;
import java.util.Optional;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

/**
 * 탈퇴 30일 삭제 때 판정 서버(ver3, ver2)에 남은 그 회원 자료를 지운다(LLD-0225).
 *
 * <p>두 서버 모두 200이고 본문이 삭제 응답({@code "ok": true})일 때만 {@link Result#DELETED}다. 호출자는 이때만 서버 DB를
 * 지운다. 판정 서버 자료를 지웠다는 확인 없이 DB를 지우면 다시 부를 근거(탈퇴 회원 목록)가 사라진다. ver3 주소가 비어 있으면
 * ver3는 부르지 않는다. 두 서버 모두 리다이렉트를 따라가지 않는 {@code stage0RestTemplate}으로 부른다. 옮겨 간 곳의 200을
 * 삭제로 읽지 않기 위해서다(LLD-0220 5.4). 요청과 응답 본문은 로그에 남기지 않는다.
 */
@Slf4j
@Component
public class AiMemberForgetClient {

    static final String VER3_FORGET_PATH = "/api/stage0/forget";
    static final String VER2_FORGET_PATH = "/api/forget";
    private static final int HTTP_OK = 200;

    /** 판정 서버 삭제 결과. */
    public enum Result {
        /** 두 서버가 지웠다고 답했다. DB를 지운다. */
        DELETED,
        /** 한 서버라도 지웠다고 답하지 않았다. DB를 두고 다음 날 다시 부른다. */
        DEFERRED,
        /** 부르기 직전에 보니 정리 대상이 아니었다. 아무것도 부르지 않았다. */
        SKIPPED
    }

    private final AiProperties aiProperties;
    private final Stage0Properties stage0Properties;
    private final Stage0Sender stage0Sender;
    private final Stage0SampleBuffer stage0Buffer;
    private final RestTemplate restTemplate;
    private final ObjectReader responseReader;

    public AiMemberForgetClient(AiProperties aiProperties, Stage0Properties stage0Properties, Stage0Sender stage0Sender,
                                Stage0SampleBuffer stage0Buffer,
                                @Qualifier("stage0RestTemplate") RestTemplate restTemplate, ObjectMapper objectMapper) {
        this.aiProperties = aiProperties;
        this.stage0Properties = stage0Properties;
        this.stage0Sender = stage0Sender;
        this.stage0Buffer = stage0Buffer;
        this.restTemplate = restTemplate;
        this.responseReader = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    /**
     * ver3(주소가 있을 때), ver2 순서로 부른다. 앞 서버가 지우지 못하면 뒤 서버는 부르지 않는다.
     *
     * @param keepIfDue 아직 정리 대상이면 가명 사본을 남길지, 대상이 아니면 빈 값. ver3가 있으면 송신 잠금을 얻은 뒤, 없으면
     *                  ver2를 부르기 직전에 한 번만 읽는다(LLD-0225 5.1). 여기서 난 예외는 그대로 올린다
     */
    public Result forget(Long memberId, Supplier<Optional<Boolean>> keepIfDue) {
        Optional<Boolean> keep;
        if (stage0Properties.configured()) {
            Ver3Step ver3 = stage0Sender.whileSendingPaused(() -> forgetVer3(memberId, keepIfDue));
            if (ver3.result() != Result.DELETED) {
                return ver3.result();
            }
            keep = Optional.of(ver3.keep());
        } else {
            keep = keepIfDue.get();
        }
        if (keep.isEmpty()) {
            return Result.SKIPPED;
        }
        ForgetRequest request = ForgetRequest.ver2(memberId, keep.get());
        if (!deleted("ver2", memberId, () -> post(aiProperties.server().url(), VER2_FORGET_PATH, request))) {
            return Result.DEFERRED;
        }
        return Result.DELETED;
    }

    /**
     * 송신 잠금 안에서 돈다. 대상 여부와 동의를 읽고, 대상이면 그 회원의 버퍼 항목을 표본째 지운 뒤 ver3를 부른다. 그래야
     * 보내는 중이던 수집 요청이 삭제 뒤에 도착하거나 버퍼에 남은 표본이 다음 주기에 다시 가서 ver3에 그 회원 상태를 새로 만드는
     * 일이 없다(LLD-0225 5.4). 대상이 아니면 버퍼를 건드리지 않는다.
     */
    private Ver3Step forgetVer3(Long memberId, Supplier<Optional<Boolean>> keepIfDue) {
        Optional<Boolean> keep = keepIfDue.get();
        if (keep.isEmpty()) {
            return new Ver3Step(Result.SKIPPED, false);
        }
        stage0Buffer.remove(memberId);
        ForgetRequest request = ForgetRequest.ver3(memberId, keep.get());
        if (!deleted("ver3", memberId, () -> post(stage0Properties.url(), VER3_FORGET_PATH, request))) {
            return new Ver3Step(Result.DEFERRED, keep.get());
        }
        return new Ver3Step(Result.DELETED, keep.get());
    }

    private ResponseEntity<String> post(String baseUrl, String path, ForgetRequest request) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.postForEntity(Stage0Sender.urlOf(baseUrl, path), new HttpEntity<>(request, headers),
                String.class);
    }

    /**
     * 404(삭제 입구가 없는 옛 이미지), 3xx, 연결 실패, 시간 초과, 형식이 다른 200, 잘못된 꼴의 주소는 모두 false다.
     * 이 안에서는 HTTP 요청만 만든다. 대상 여부와 동의 읽기는 밖에서 해 그 예외를 여기서 삼키지 않는다.
     */
    private boolean deleted(String server, Long memberId, Supplier<ResponseEntity<String>> call) {
        try {
            ResponseEntity<String> response = call.get();
            int status = response.getStatusCode().value();
            if (status == HTTP_OK && isForgetResponse(response.getBody())) {
                return true;
            }
            log.warn("판정 서버 회원 삭제 미확인: server={}, memberId={}, status={}", server, memberId, status);
        } catch (RestClientResponseException e) {
            log.warn("판정 서버 회원 삭제 거절: server={}, memberId={}, status={}",
                    server, memberId, e.getStatusCode().value());
        } catch (RestClientException | IllegalArgumentException | IllegalStateException e) {
            // 주소가 상대 경로면 IllegalArgumentException, file: 처럼 HTTP가 아니면 IllegalStateException이다. 둘 다 요청을
            // 만들지 못한 경우이고 메시지에 주소가 들어 있어 클래스 이름만 남긴다. 올리면 미룸이 아니라 실패로 세어진다.
            log.warn("판정 서버 회원 삭제 호출 실패: server={}, memberId={}, exception={}",
                    server, memberId, e.getClass().getSimpleName());
        }
        return false;
    }

    /** ver2, ver3 삭제 응답은 {@code "ok": true}를 가진 JSON 객체다. 다른 꼴은 삭제 확인이 아니다. */
    private boolean isForgetResponse(String body) {
        if (body == null) {
            return false;
        }
        try {
            JsonNode root = responseReader.readTree(body);
            return root != null && BooleanNode.TRUE.equals(root.get("ok"));
        } catch (JsonProcessingException e) {
            return false;
        }
    }

    private record Ver3Step(Result result, boolean keep) {
    }

    /**
     * 삭제 요청 본문. ver3는 {@code member_id}, ver2는 {@code user_id}로 회원을 받는다. 다른 쪽 칸은 비워 싣지 않는다.
     * RestTemplate은 DEBUG에서 요청 본문을 {@code toString()}으로 남긴다. 회원 번호와 연구 동의 여부는 뺀다(LLD-0225 6절).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ForgetRequest(
            @JsonProperty("member_id") String memberId,
            @JsonProperty("user_id") String userId,
            @JsonProperty("keep_pseudonymized") boolean keepPseudonymized
    ) {

        static ForgetRequest ver3(Long memberId, boolean keepPseudonymized) {
            return new ForgetRequest(memberId.toString(), null, keepPseudonymized);
        }

        static ForgetRequest ver2(Long memberId, boolean keepPseudonymized) {
            return new ForgetRequest(null, memberId.toString(), keepPseudonymized);
        }

        @Override
        public String toString() {
            return "ForgetRequest[값 생략]";
        }
    }
}
