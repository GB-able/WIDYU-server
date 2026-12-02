package com.widyu.admin.controller;

import com.widyu.admin.application.AdminSeniorFacade;
import com.widyu.admin.controller.docs.AdminSeniorDocs;
import com.widyu.admin.dto.response.AdminPageResponse;
import com.widyu.admin.dto.response.AdminSeniorLiveStatusResponse;
import com.widyu.admin.dto.response.AdminSeniorResponse;
import com.widyu.global.response.ApiResponseTemplate;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 센터 목업 연동용 어르신 조회(LLD-0214). `/api/v1/admin/**`는 SecurityConfig에서 ROLE_ADMIN만 허용한다.
 * 열람 통보 없이 위치를 주므로 개발 서버 시연에만 등록한다. 운영 사용은 위치 제3자 제공 고지를 정한 뒤 연다.
 */
@Profile({"local", "dev"})
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/admin/seniors")
public class AdminSeniorController implements AdminSeniorDocs {

    private final AdminSeniorFacade adminSeniorFacade;

    @Override
    @GetMapping
    public ApiResponseTemplate<AdminPageResponse<AdminSeniorResponse>> getSeniors(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponseTemplate.ok()
                .code("200")
                .message("어르신 목록 조회 성공")
                .body(adminSeniorFacade.getSeniors(page, size));
    }

    @Override
    @GetMapping("/{memberId}/live-status")
    public ApiResponseTemplate<AdminSeniorLiveStatusResponse> getLiveStatus(@PathVariable Long memberId) {
        return ApiResponseTemplate.ok()
                .code("200")
                .message("어르신 상태 조회 성공")
                .body(adminSeniorFacade.getLiveStatus(memberId));
    }
}
