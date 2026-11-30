package com.widyu.admin.controller;

import com.widyu.admin.application.AdminPhotoLocationService;
import com.widyu.admin.controller.docs.AdminPhotoLocationDocs;
import com.widyu.admin.dto.response.AdminPhotoLocationStripResponse;
import com.widyu.global.response.ApiResponseTemplate;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 저장된 사진의 촬영 위치 일괄 제거(LLD-0196 3절). `/api/v1/admin/**`는 SecurityConfig에서 ROLE_ADMIN만 허용한다. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/admin/photos")
public class AdminPhotoLocationController implements AdminPhotoLocationDocs {

    private final AdminPhotoLocationService adminPhotoLocationService;

    @Override
    @PostMapping("/location-strip")
    public ApiResponseTemplate<AdminPhotoLocationStripResponse> stripLocations(
            @RequestParam String prefix,
            @RequestParam(required = false) String startAfter,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(defaultValue = "false") boolean apply) {
        return ApiResponseTemplate.ok()
                .code("200")
                .message("사진 촬영 위치 처리 완료")
                .body(adminPhotoLocationService.stripLocations(prefix, startAfter, limit, apply));
    }
}
