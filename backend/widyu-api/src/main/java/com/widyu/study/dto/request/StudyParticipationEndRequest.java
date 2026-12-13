package com.widyu.study.dto.request;

import jakarta.validation.constraints.NotNull;
import java.time.LocalDate;

/** 실증 참여 종료일(한국 날짜). 처음이면 참여를 끝내고, 이미 끝난 참여면 날짜를 고친다(LLD-0226 4.2). */
public record StudyParticipationEndRequest(
        @NotNull(message = "endedOn은 필수입니다.") LocalDate endedOn
) {
}
