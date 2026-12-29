package com.widyu.heart.controller;

import static org.hamcrest.Matchers.matchesPattern;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.error.GlobalExceptionHandler;
import com.widyu.heart.application.Stage0RecordService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

@ExtendWith(MockitoExtension.class)
@DisplayName("AdminStage0RecordController 응답 형식 테스트")
class AdminStage0RecordControllerTest {

    private static final String PATH = "/api/v1/admin/stage0-records";

    @Mock private Stage0RecordService stage0RecordService;
    @InjectMocks private AdminStage0RecordController controller;

    private MockMvc mockMvc() {
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("판정 기록을 내려받으면 zip 첨부 파일로 내려준다")
    void 판정_기록을_내려받으면_zip_첨부_파일로_내려준다() throws Exception {
        // given
        byte[] zip = {1, 2, 3};
        given(stage0RecordService.zip()).willReturn(zip);

        // when & then
        mockMvc().perform(get(PATH))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/zip"))
                .andExpect(header().string("Content-Disposition",
                        matchesPattern("attachment; filename=\"stage0_records_\\d{8}T\\d{4}\\.zip\"")))
                .andExpect(content().bytes(zip));
    }

    @Test
    @DisplayName("판정 기록이 없으면 404를 반환한다")
    void 판정_기록이_없으면_404를_반환한다() throws Exception {
        // given
        given(stage0RecordService.zip()).willThrow(new BusinessException(ErrorCode.NOT_FOUND));

        // when & then
        mockMvc().perform(get(PATH)).andExpect(status().isNotFound());
    }
}
