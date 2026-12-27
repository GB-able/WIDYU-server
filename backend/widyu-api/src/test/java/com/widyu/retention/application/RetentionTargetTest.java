package com.widyu.retention.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("RetentionTarget 참여 종료일 기준 날짜 테스트")
class RetentionTargetTest {

    @Test
    @DisplayName("서버 시간대가 UTC여도 실행 시각을 한국 날짜로 바꾼 뒤 1년을 빼서 보관 기준일을 반환한다")
    void 서버_시간대가_UTC여도_한국_날짜에서_1년을_뺀다() {
        // given: 한국 2027-03-31 03:30 실행이 UTC로는 전날 18:30이다
        LocalDateTime utcNow = LocalDateTime.of(2027, 3, 30, 18, 30);

        // when
        LocalDate keepEndedFrom = RetentionTarget.keepEndedFrom(utcNow, ZoneOffset.UTC);

        // then
        assertThat(keepEndedFrom).isEqualTo(LocalDate.of(2026, 3, 31));
    }

    @Test
    @DisplayName("서버 시간대가 한국이면 실행 날짜에서 1년을 빼서 보관 기준일을 반환한다")
    void 서버_시간대가_한국이면_실행_날짜에서_1년을_뺀다() {
        // given
        LocalDateTime kstNow = LocalDateTime.of(2027, 3, 31, 3, 30);

        // when
        LocalDate keepEndedFrom = RetentionTarget.keepEndedFrom(kstNow, ZoneId.of("Asia/Seoul"));

        // then
        assertThat(keepEndedFrom).isEqualTo(LocalDate.of(2026, 3, 31));
    }
}
