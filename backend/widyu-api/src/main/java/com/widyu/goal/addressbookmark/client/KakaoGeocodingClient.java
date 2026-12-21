package com.widyu.goal.addressbookmark.client;

import com.widyu.goal.addressbookmark.dto.external.KakaoCoordToAddressResponse;
import com.widyu.goal.addressbookmark.dto.external.KakaoGeocodingResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;

@FeignClient(
        name = "kakaoGeocodingClient",
        url = "${kakao.geocoding.url}",
        configuration = KakaoGeocodingClientConfig.class
)
public interface KakaoGeocodingClient {

    @GetMapping("/v2/local/search/address.json")
    KakaoGeocodingResponse geocode(
            @RequestHeader("Authorization") String authorization,
            @RequestParam("query") String query
    );

    /** 좌표를 주소로 바꾼다. x는 경도, y는 위도다. */
    @GetMapping("/v2/local/geo/coord2address.json")
    KakaoCoordToAddressResponse coordToAddress(
            @RequestHeader("Authorization") String authorization,
            @RequestParam("x") double longitude,
            @RequestParam("y") double latitude
    );
}
