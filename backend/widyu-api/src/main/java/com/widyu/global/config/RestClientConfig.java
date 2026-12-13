package com.widyu.global.config;

import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;

@Configuration
public class RestClientConfig {

    @Value("${ai.server.connect-timeout:5000}")
    private int aiConnectTimeout;

    @Value("${ai.server.read-timeout:10000}")
    private int aiReadTimeout;

    @Bean
    public RestClient restClient() {
        RestTemplate restTemplate =
                new RestTemplateBuilder()
                        .setConnectTimeout(Duration.ofSeconds(10))
                        .setReadTimeout(Duration.ofSeconds(5))
                        .build();

        return RestClient.create(restTemplate);
    }

    @Bean(name = "aiRestTemplate")
    public RestTemplate aiRestTemplate(RestTemplateBuilder restTemplateBuilder) {
        return restTemplateBuilder
                .setConnectTimeout(Duration.ofMillis(aiConnectTimeout))
                .setReadTimeout(Duration.ofMillis(aiReadTimeout))
                .build();
    }

    /** ver3(0단계) 전송 전용(LLD-0220 5.4). 시간 제한은 ver2와 같은 {@code ai.server.*} 값을 쓴다. */
    @Bean(name = "stage0RestTemplate")
    public RestTemplate stage0RestTemplate(RestTemplateBuilder restTemplateBuilder) {
        return stage0RestTemplate(restTemplateBuilder, aiConnectTimeout, aiReadTimeout);
    }

    /**
     * 리다이렉트를 따라가지 않는 JDK HttpClient로 만든다. 자동 감지되는 OkHttp는 리다이렉트를 따라가, 옮겨 간 곳의 200이나
     * 400을 ver3 응답으로 보고 표본을 지울 수 있었다. 이 클라이언트는 3xx를 예외 없이 상태 코드로 돌려줘 송신기가 표본을
     * 남긴다. 주입된 빌더에 요청 팩토리만 바꿔 넣어 메시지 컨버터와 관측 설정은 다른 빈과 같다. 테스트도 이 메서드를 쓴다.
     */
    public static RestTemplate stage0RestTemplate(RestTemplateBuilder builder, int connectTimeoutMs, int readTimeoutMs) {
        HttpClient httpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
        return builder.requestFactory(() -> requestFactory).build();
    }
}
