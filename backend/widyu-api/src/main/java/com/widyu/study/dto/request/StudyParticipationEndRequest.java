package com.widyu.study.dto.request;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.deser.std.StdScalarDeserializer;
import jakarta.validation.constraints.NotNull;
import java.io.IOException;
import java.time.DateTimeException;
import java.time.LocalDate;

/** 실증 참여 종료일(한국 날짜). 처음이면 참여를 끝내고, 이미 끝난 참여면 날짜를 고친다(LLD-0226 4.2). */
public record StudyParticipationEndRequest(
        @NotNull(message = "endedOn은 필수입니다.")
        @JsonDeserialize(using = IsoDateOnly.class)
        LocalDate endedOn
) {

    /**
     * `yyyy-MM-dd` 문자열만 받는다. Jackson 기본 변환은 배열 `[2026, 12, 1]`과 정수(1970-01-01부터 센 날 수)도
     * 날짜로 바꿔서, 형식이 틀린 요청이 참여를 끝낼 수 있다(LLD-0226 6절은 400 `REQ_4002`).
     */
    static final class IsoDateOnly extends StdScalarDeserializer<LocalDate> {

        private static final int ISO_DATE_LENGTH = "yyyy-MM-dd".length();

        IsoDateOnly() {
            super(LocalDate.class);
        }

        @Override
        public LocalDate deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return (LocalDate) context.handleUnexpectedToken(LocalDate.class, parser);
            }
            String text = parser.getText();
            // LocalDate.parse는 "+02026-12-01"처럼 부호와 다섯 자리 연도도 받는다. 열 글자가 아니면 yyyy-MM-dd가 아니다.
            if (text.length() != ISO_DATE_LENGTH) {
                return (LocalDate) context.handleWeirdStringValue(LocalDate.class, text, "yyyy-MM-dd 형식이 아닙니다");
            }
            try {
                return LocalDate.parse(text);
            } catch (DateTimeException e) {
                return (LocalDate) context.handleWeirdStringValue(LocalDate.class, text, "yyyy-MM-dd 형식이 아닙니다");
            }
        }
    }
}
