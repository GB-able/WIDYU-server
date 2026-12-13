package com.widyu.heart.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.widyu.global.properties.AiProperties;
import com.widyu.global.properties.Stage0Properties;
import java.util.Map;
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
 * <p>두 서버 모두 200이고 본문이 삭제 응답({@code "ok": true})일 때만 true다. 호출자는 true를 받은 회원만 서버 DB를 지운다.
 * 판정 서버 자료를 지웠다는 확인 없이 DB를 지우면 다시 부를 근거(탈퇴 회원 목록)가 사라진다. ver3 주소가 비어 있으면 ver3는
 * 부르지 않는다. 두 서버 모두 리다이렉트를 따라가지 않는 {@code stage0RestTemplate}으로 부른다. 옮겨 간 곳의 200을 삭제로
 * 읽지 않기 위해서다(LLD-0220 5.4). 응답 본문은 로그에 남기지 않는다.
 */
@Slf4j
@Component
public class AiMemberForgetClient {

    static final String VER2_FORGET_PATH = "/api/forget";
    private static final int HTTP_OK = 200;

    private final AiProperties aiProperties;
    private final Stage0Properties stage0Properties;
    private final Stage0Sender stage0Sender;
    private final RestTemplate restTemplate;
    private final ObjectReader responseReader;

    public AiMemberForgetClient(AiProperties aiProperties, Stage0Properties stage0Properties, Stage0Sender stage0Sender,
                                @Qualifier("stage0RestTemplate") RestTemplate restTemplate, ObjectMapper objectMapper) {
        this.aiProperties = aiProperties;
        this.stage0Properties = stage0Properties;
        this.stage0Sender = stage0Sender;
        this.restTemplate = restTemplate;
        this.responseReader = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    /** ver3(주소가 있을 때), ver2 순서로 부른다. 앞 서버가 지우지 못하면 뒤 서버는 부르지 않고 false다. */
    public boolean forget(Long memberId, boolean keepPseudonymized) {
        if (stage0Properties.configured()
                && !deleted("ver3", memberId, () -> stage0Sender.forget(memberId, keepPseudonymized))) {
            return false;
        }
        return deleted("ver2", memberId, () -> forgetVer2(memberId, keepPseudonymized));
    }

    private ResponseEntity<String> forgetVer2(Long memberId, boolean keepPseudonymized) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> body = Map.of("user_id", memberId.toString(), "keep_pseudonymized", keepPseudonymized);
        return restTemplate.postForEntity(Stage0Sender.urlOf(aiProperties.server().url(), VER2_FORGET_PATH),
                new HttpEntity<>(body, headers), String.class);
    }

    /** 404(삭제 입구가 없는 옛 이미지), 3xx, 연결 실패, 시간 초과, 형식이 다른 200, 잘못된 꼴의 주소는 모두 false다. */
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
        } catch (RestClientException | IllegalArgumentException e) {
            // IllegalArgumentException은 주소가 상대 경로처럼 잘못된 꼴이라 요청을 못 만든 경우다. 메시지에 주소가 들어 있어
            // 클래스 이름만 남긴다. 예외를 올리면 미룸이 아니라 실패로 세어진다.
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
}
