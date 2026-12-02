package com.widyu.admin.controller;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.widyu.admin.application.AdminSeniorFacade;
import com.widyu.global.error.GlobalExceptionHandler;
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
@DisplayName("AdminSeniorController 페이지 파라미터 검증 테스트")
class AdminSeniorControllerTest {

    @Mock private AdminSeniorFacade adminSeniorFacade;
    @InjectMocks private AdminSeniorController controller;

    private MockMvc mockMvc() {
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setValidator(validator)
                .build();
    }

    @Test
    @DisplayName("오프셋이 int를 넘을 만큼 큰 page로 어르신 목록을 조회하면 조회하지 않고 400을 반환한다")
    void 상한을_넘는_page로_어르신_목록을_조회하면_400을_반환한다() throws Exception {
        // when & then
        mockMvc().perform(get("/api/v1/admin/seniors").param("page", "21474837").param("size", "100"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(adminSeniorFacade);
    }
}
