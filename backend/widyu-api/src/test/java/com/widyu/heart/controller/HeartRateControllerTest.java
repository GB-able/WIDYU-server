package com.widyu.heart.controller;

import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.widyu.global.error.GlobalExceptionHandler;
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
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

@ExtendWith(MockitoExtension.class)
@DisplayName("심박 상태 조회 mode 파라미터")
class HeartRateControllerTest {

    @Mock private HeartRateService heartRateService;
    @InjectMocks private HeartRateController controller;

    private MockMvc mockMvc() {
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setValidator(validator)
                .build();
    }

    @Test
    @DisplayName("mode 없이 조회하면 가장 최근 값을 반환한다")
    void mode_없이_조회하면_가장_최근_값을_반환한다() throws Exception {
        // given
        given(heartRateService.getHeartRateStatus(7L)).willReturn(HeartRateStatusResponse.of(
                7L, HeartRateStatus.NORMAL, 82, LocalDateTime.of(2026, 11, 30, 19, 0, 4)));

        // when & then
        mockMvc().perform(get("/api/v1/heart-rate/status").param("memberId", "7"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.heartRate").value(82));
    }

    @Test
    @DisplayName("mode=live로 조회하면 실시간 재생 값을 반환한다")
    void mode_live로_조회하면_실시간_재생_값을_반환한다() throws Exception {
        // given
        given(heartRateService.getLiveHeartRateStatus(7L)).willReturn(HeartRateStatusResponse.of(
                7L, HeartRateStatus.CAUTION, 79, LocalDateTime.of(2026, 11, 30, 18, 59, 54)));

        // when & then
        mockMvc().perform(get("/api/v1/heart-rate/status").param("memberId", "7").param("mode", "live"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.heartRate").value(79))
                .andExpect(jsonPath("$.data.heartRateStatus").value("CAUTION"));
    }

    @Test
    @DisplayName("mode에 live가 아닌 값을 주면 400을 반환한다")
    void mode에_live가_아닌_값을_주면_400을_반환한다() throws Exception {
        // when & then
        mockMvc().perform(get("/api/v1/heart-rate/status").param("memberId", "7").param("mode", "LIVE"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(heartRateService);
    }
}
