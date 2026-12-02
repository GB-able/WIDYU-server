package com.widyu.location.stay;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("SeniorStayState 반영한 위치 순서 단위 테스트(LLD-0218)")
class SeniorStayStateChangeOrderTest {

    private static final long CHANGED_TS = 1_764_000_000_000L;

    @Test
    @DisplayName("행을 바꾼 위치와 같은 측정이 다시 오면 이미 반영한 위치로 보지만 먼저 잰 위치로 보지는 않는다")
    void 같은_측정의_재전송은_이미_반영한_위치다() {
        // given
        SeniorStayState state = changedBy(CHANGED_TS, CHANGED_TS + 1_000);

        // when
        boolean settled = state.isChangedAtOrAfter(CHANGED_TS, CHANGED_TS + 120_000);
        boolean earlier = state.isChangedAfter(CHANGED_TS, CHANGED_TS + 120_000);

        // then
        assertThat(settled).isTrue();
        assertThat(earlier).isFalse();
    }

    @Test
    @DisplayName("행을 바꾼 위치보다 먼저 잰 위치가 늦게 오면 먼저 잰 위치로 본다")
    void 먼저_잰_위치는_이미_반영한_위치다() {
        // given
        SeniorStayState state = changedBy(CHANGED_TS, CHANGED_TS + 1_000);

        // when
        boolean earlier = state.isChangedAfter(CHANGED_TS - 20_000, CHANGED_TS + 5_000);
        boolean settled = state.isChangedAtOrAfter(CHANGED_TS - 20_000, CHANGED_TS + 5_000);

        // then
        assertThat(earlier).isTrue();
        assertThat(settled).isTrue();
    }

    @Test
    @DisplayName("행을 바꾼 위치보다 늦게 잰 위치는 판정한다")
    void 늦게_잰_위치는_판정한다() {
        // given
        SeniorStayState state = changedBy(CHANGED_TS, CHANGED_TS + 1_000);

        // when
        boolean settled = state.isChangedAtOrAfter(CHANGED_TS + 5_000, CHANGED_TS + 5_100);

        // then
        assertThat(settled).isFalse();
    }

    @Test
    @DisplayName("기기 시계가 앞서 미래 시각으로 바꾼 행은 같은 측정의 재전송만 거르고, 시계가 보정된 뒤 더 늦게 잰 위치는 그 미래 시각이 지나 도착해도 판정한다")
    void 미래_시각으로_바뀐_행은_같은_측정만_거른다() {
        // given: 12:00에 받은 위치의 기기 시각이 12:02였다
        long receivedAtMs = CHANGED_TS - 120_000;
        SeniorStayState state = changedBy(CHANGED_TS, receivedAtMs);

        // when
        boolean resend = state.isChangedAtOrAfter(CHANGED_TS, receivedAtMs + 61_000);
        boolean nextFix = state.isChangedAtOrAfter(CHANGED_TS - 115_000, receivedAtMs + 5_000);
        boolean correctedFix = state.isChangedAtOrAfter(CHANGED_TS - 1_000, CHANGED_TS + 1_000);

        // then
        assertThat(resend).isTrue();
        assertThat(nextFix).isFalse();
        assertThat(correctedFix).isFalse();
    }

    @Test
    @DisplayName("잰 시각이 없는 위치나 바꾼 위치의 시각을 모르는 행은 비교하지 않는다")
    void 시각이_없으면_비교하지_않는다() {
        // given
        SeniorStayState unknown = changedBy(null, CHANGED_TS);
        SeniorStayState known = changedBy(CHANGED_TS, CHANGED_TS);

        // when
        boolean withoutRowTs = unknown.isChangedAtOrAfter(CHANGED_TS - 20_000, CHANGED_TS);
        boolean withoutFixTs = known.isChangedAtOrAfter(null, CHANGED_TS);

        // then
        assertThat(withoutRowTs).isFalse();
        assertThat(withoutFixTs).isFalse();
    }

    private static SeniorStayState changedBy(Long tsMs, long receivedAtMs) {
        SeniorStayState state = SeniorStayState.start(
                1L, 37.5, 127.0, LocalDateTime.of(2026, 12, 1, 12, 0), "HOME", "집");
        state.markChangedBy(tsMs, receivedAtMs);
        return state;
    }
}
