package com.widyu.goal.addressbookmark.application;

import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.goal.addressbookmark.client.KakaoGeocodingClient;
import com.widyu.goal.addressbookmark.dto.external.KakaoCoordToAddressResponse;
import com.widyu.goal.addressbookmark.dto.external.KakaoGeocodingResponse;
import com.widyu.goal.addressbookmark.dto.response.GeocodingResponse;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class GeocodingService {

    private final KakaoGeocodingClient kakaoGeocodingClient;

    @Value("${kakao.geocoding.api-key}")
    private String apiKey;

    public GeocodingResponse geocode(String address) {
        KakaoGeocodingResponse response;
        try {
            response = kakaoGeocodingClient.geocode("KakaoAK " + apiKey, address);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "주소 좌표 변환 중 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.");
        }

        if (response.documents() == null || response.documents().isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                    "입력한 주소의 좌표를 찾을 수 없습니다. 정확한 도로명주소를 입력해 주세요.");
        }

        return GeocodingResponse.from(response.documents().get(0));
    }

    /**
     * 좌표를 주소로 바꾼다. 도로명 주소가 있으면 그것을, 없으면 지번 주소를 준다. 찾지 못하면 비운다.
     * 호출 실패는 그대로 던진다. 부르는 쪽이 실패를 어떻게 다룰지 정한다.
     */
    public Optional<String> findAddress(double latitude, double longitude) {
        KakaoCoordToAddressResponse response =
                kakaoGeocodingClient.coordToAddress("KakaoAK " + apiKey, longitude, latitude);
        if (response == null || response.documents() == null || response.documents().isEmpty()) {
            return Optional.empty();
        }
        KakaoCoordToAddressResponse.Document document = response.documents().get(0);
        if (document.roadAddress() != null && document.roadAddress().addressName() != null) {
            return Optional.of(document.roadAddress().addressName());
        }
        if (document.address() != null) {
            return Optional.ofNullable(document.address().addressName());
        }
        return Optional.empty();
    }
}
