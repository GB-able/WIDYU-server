package com.widyu.goal.addressbookmark.dto.external;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** 카카오 좌표→주소 변환 응답. 도로명 주소는 없을 수 있고 지번 주소는 늘 온다. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record KakaoCoordToAddressResponse(
        List<Document> documents
) {
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Document(
            @JsonProperty("road_address") Address roadAddress,
            @JsonProperty("address") Address address
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Address(
            @JsonProperty("address_name") String addressName
    ) {}
}
