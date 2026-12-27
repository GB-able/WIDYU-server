package com.widyu.goal.addressbookmark.client;

import feign.Request;
import java.util.concurrent.TimeUnit;
import org.springframework.context.annotation.Bean;

public class KakaoGeocodingClientConfig {

    // 지정하지 않으면 OpenFeign 기본값(연결 10초, 읽기 60초)이 적용된다. 주소 API(#856)와 같은 값이다.
    // 위급 주소 채우기(#1287)는 심박 배치 요청 안에서 부르므로 오래 묶이면 안 된다.
    @Bean
    Request.Options kakaoGeocodingRequestOptions() {
        return new Request.Options(2, TimeUnit.SECONDS, 3, TimeUnit.SECONDS, true);
    }
}
