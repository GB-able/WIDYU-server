package com.widyu.heart.controller;

import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.widyu.global.error.GlobalExceptionHandler;
import com.widyu.global.util.SecurityUtil;
import com.widyu.heart.HeartRateStatus;
import com.widyu.heart.application.HeartRateService;
import com.widyu.heart.dto.response.HeartRateStatusResponse;
import java.time.LocalDateTime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

@ExtendWith(MockitoExtension.class)
@DisplayName("심박 상태 조회 조회자 전달")
class HeartRateControllerTest {

    @Mock private HeartRateService heartRateService;
    @Mock private SecurityUtil securityUtil;
    @InjectMocks private HeartRateController controller;

    private MockMvc mockMvc() {
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("보호자가 어르신 memberId로 조회하면 조회자와 대상 회원을 함께 넘겨 받은 값을 반환한다")
    void 보호자가_어르신_memberId로_조회하면_조회자와_대상을_함께_넘긴다() throws Exception {
        // given
        given(securityUtil.getCurrentMemberId()).willReturn(3L);
        given(heartRateService.getHeartRateStatusForViewer(3L, 7L)).willReturn(HeartRateStatusResponse.of(
                7L, HeartRateStatus.CAUTION, 79, LocalDateTime.of(2026, 11, 30, 18, 59, 54)));

        // when & then
        mockMvc().perform(get("/api/v1/heart-rate/status").param("memberId", "7"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.memberId").value(7))
                .andExpect(jsonPath("$.data.heartRate").value(79));
    }

    @Test
    @DisplayName("memberId 없이 조회하면 조회자 본인을 대상으로 넘긴다")
    void memberId_없이_조회하면_본인을_대상으로_넘긴다() throws Exception {
        // given
        given(securityUtil.getCurrentMemberId()).willReturn(7L);
        given(heartRateService.getHeartRateStatusForViewer(7L, 7L)).willReturn(HeartRateStatusResponse.of(
                7L, HeartRateStatus.NORMAL, 82, LocalDateTime.of(2026, 11, 30, 19, 0, 4)));

        // when & then
        mockMvc().perform(get("/api/v1/heart-rate/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.heartRate").value(82));
    }
}
