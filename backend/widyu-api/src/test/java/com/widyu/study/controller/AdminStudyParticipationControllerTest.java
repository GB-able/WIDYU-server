package com.widyu.study.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.SerializationFeature;
import com.widyu.global.error.GlobalExceptionHandler;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.study.StudyParticipation;
import com.widyu.study.application.StudyParticipationService;
import com.widyu.study.dto.request.StudyParticipationEndRequest;
import com.widyu.study.dto.response.StudyParticipationResponse;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

@ExtendWith(MockitoExtension.class)
@DisplayName("AdminStudyParticipationController 참여 종료 요청 테스트")
class AdminStudyParticipationControllerTest {

    private static final String PARTICIPATION_ID = "part-0f3a";

    @Mock private StudyParticipationService studyParticipationService;
    @InjectMocks private AdminStudyParticipationController controller;

    private MockMvc mockMvc() {
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        // 스프링 부트 기본값처럼 날짜를 "yyyy-MM-dd" 문자열로 쓴다(JacksonAutoConfiguration이 끄는 기능).
        MappingJackson2HttpMessageConverter json = new MappingJackson2HttpMessageConverter(
                Jackson2ObjectMapperBuilder.json()
                        .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build());
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(json)
                .setValidator(validator)
                .build();
    }

    @Test
    @DisplayName("종료일 없이 참여 종료를 요청하면 서비스를 부르지 않고 400을 반환한다")
    void 종료일_없이_참여_종료를_요청하면_400을_반환한다() throws Exception {
        // when & then
        mockMvc().perform(put("/api/v1/admin/studies/participations/{id}/end", PARTICIPATION_ID)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("REQ_4001"));
        verifyNoInteractions(studyParticipationService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"[2026, 12, 1]", "20423", "\"2026/12/01\"", "\"2026-02-30\"", "\"+02026-12-01\"", "\"2026-12-1\"", "\"\""})
    @DisplayName("종료일이 yyyy-MM-dd 문자열이 아니면 서비스를 부르지 않고 400 REQ_4002를 반환한다")
    void 종료일이_날짜_문자열이_아니면_400을_반환한다(String endedOn) throws Exception {
        // when & then
        mockMvc().perform(put("/api/v1/admin/studies/participations/{id}/end", PARTICIPATION_ID)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"endedOn\": " + endedOn + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("REQ_4002"));
        verifyNoInteractions(studyParticipationService);
    }

    @Test
    @DisplayName("종료일을 넣어 참여 종료를 요청하면 200과 종료일을 반환한다")
    void 종료일을_넣어_참여_종료를_요청하면_200과_종료일을_반환한다() throws Exception {
        // given
        StudyParticipation participation = StudyParticipation.of("STUDY-2026", PARTICIPATION_ID, senior(),
                "IRB-v1", LocalDate.of(2026, 9, 20), Map.of(), null, null, null, null);
        participation.end(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 1));
        given(studyParticipationService.end(eq(PARTICIPATION_ID), any(StudyParticipationEndRequest.class)))
                .willReturn(StudyParticipationResponse.from(participation));

        // when & then
        mockMvc().perform(put("/api/v1/admin/studies/participations/{id}/end", PARTICIPATION_ID)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"endedOn\": \"2026-12-01\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ENDED"))
                .andExpect(jsonPath("$.data.endedOn").value("2026-12-01"));
    }

    private static Member senior() {
        Member member = Member.createMember(MemberType.SENIOR, "시니어", "01012345678");
        ReflectionTestUtils.setField(member, "id", 1023L);
        return member;
    }
}
