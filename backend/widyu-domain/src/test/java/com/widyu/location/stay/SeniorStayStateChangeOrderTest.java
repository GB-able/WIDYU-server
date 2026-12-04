package com.widyu.location.stay;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("SeniorStayState 반영한 위치 순서 단위 테스트(LLD-0218)")
class SeniorStayStateChangeOrderTest {

    private static final long CHANGED_TS = 1_764_000_000_000L;
    private static final String DEVICE = "device-1";
    private static final String SESSION = "session-1";
    private static final long CHANGED_SEQ = 10L;

    @Test
    @DisplayName("행을 바꾼 위치와 같은 측정이 다시 오면 이미 반영한 위치로 보지만 먼저 잰 위치로 보지는 않는다")
    void 같은_측정의_재전송은_이미_반영한_위치다() {
        // given
        SeniorStayState state = changedBy(CHANGED_SEQ, CHANGED_TS, CHANGED_TS + 1_000);

        // when
        boolean settled = state.isChangedAtOrAfter(DEVICE, SESSION, CHANGED_SEQ, CHANGED_TS, CHANGED_TS + 120_000);
        boolean earlier = state.isChangedAfter(DEVICE, SESSION, CHANGED_SEQ, CHANGED_TS, CHANGED_TS + 120_000);

        // then
        assertThat(settled).isTrue();
        assertThat(earlier).isFalse();
    }

    @Test
    @DisplayName("행을 바꾼 위치보다 먼저 잰 위치가 늦게 오면 먼저 잰 위치로 본다")
    void 먼저_잰_위치는_이미_반영한_위치다() {
        // given
        SeniorStayState state = changedBy(CHANGED_SEQ, CHANGED_TS, CHANGED_TS + 1_000);

        // when
        boolean earlier = state.isChangedAfter(DEVICE, SESSION, CHANGED_SEQ - 2, CHANGED_TS - 20_000, CHANGED_TS + 5_000);
        boolean settled = state.isChangedAtOrAfter(DEVICE, SESSION, CHANGED_SEQ - 2, CHANGED_TS - 20_000,
                CHANGED_TS + 5_000);

        // then
        assertThat(earlier).isTrue();
        assertThat(settled).isTrue();
    }

    @Test
    @DisplayName("행을 바꾼 위치보다 늦게 잰 위치는 판정한다")
    void 늦게_잰_위치는_판정한다() {
        // given
        SeniorStayState state = changedBy(CHANGED_SEQ, CHANGED_TS, CHANGED_TS + 1_000);

        // when
        boolean settled = state.isChangedAtOrAfter(DEVICE, SESSION, CHANGED_SEQ + 1, CHANGED_TS + 5_000,
                CHANGED_TS + 5_100);

        // then
        assertThat(settled).isFalse();
    }

    @Test
    @DisplayName("기기 시계가 앞서 미래 시각으로 바꾼 행은 같은 측정의 재전송만 거르고, 시계가 보정된 뒤 더 늦게 잰 위치는 그 미래 시각이 지나 도착해도 판정한다")
    void 미래_시각으로_바뀐_행은_같은_측정만_거른다() {
        // given: 12:00에 받은 위치의 기기 시각이 12:02였다
        long receivedAtMs = CHANGED_TS - 120_000;
        SeniorStayState state = changedBy(CHANGED_SEQ, CHANGED_TS, receivedAtMs);

        // when
        boolean resend = state.isChangedAtOrAfter(DEVICE, SESSION, CHANGED_SEQ, CHANGED_TS, receivedAtMs + 61_000);
        boolean nextFix = state.isChangedAtOrAfter(DEVICE, SESSION, CHANGED_SEQ + 1, CHANGED_TS - 115_000,
                receivedAtMs + 5_000);
        boolean correctedFix = state.isChangedAtOrAfter(DEVICE, SESSION, CHANGED_SEQ + 2, CHANGED_TS - 1_000,
                CHANGED_TS + 1_000);

        // then
        assertThat(resend).isTrue();
        assertThat(nextFix).isFalse();
        assertThat(correctedFix).isFalse();
    }

    @Test
    @DisplayName("시계가 보정된 뒤 새로 잰 위치의 잰 시각이 행을 바꾼 미래 시각과 밀리초까지 같아도 seq가 다르면 재전송으로 보지 않는다")
    void 잰_시각이_같아도_다른_측정은_판정한다() {
        // given: 12:00에 받은 위치의 기기 시각이 12:02였다
        long receivedAtMs = CHANGED_TS - 120_000;
        SeniorStayState state = changedBy(CHANGED_SEQ, CHANGED_TS, receivedAtMs);

        // when: 보정된 시계로 정확히 12:02에 잰 다음 측정이 12:02 뒤에 온다
        boolean sameTsNextFix = state.isChangedAtOrAfter(DEVICE, SESSION, CHANGED_SEQ + 5, CHANGED_TS,
                CHANGED_TS + 1_000);
        boolean otherSession = state.isChangedAtOrAfter(DEVICE, "session-2", CHANGED_SEQ, CHANGED_TS,
                CHANGED_TS + 1_000);

        // then
        assertThat(sameTsNextFix).isFalse();
        assertThat(otherSession).isFalse();
    }

    @Test
    @DisplayName("행을 바꾼 위치와 순서 시각이 같은 다른 측정은 앞뒤를 가릴 수 없어 먼저 잰 위치로 거른다")
    void 순서_시각이_같은_다른_측정은_거른다() {
        // given: 같은 순간에 잰 밖 위치 두 건 중 두 번째(seq 11)가 행을 바꿨다
        SeniorStayState state = changedBy(CHANGED_SEQ + 1, CHANGED_TS, CHANGED_TS + 1_000);

        // when: 첫 번째(seq 10)가 60초 뒤 재전송된다
        boolean earlier = state.isChangedAfter(DEVICE, SESSION, CHANGED_SEQ, CHANGED_TS, CHANGED_TS + 61_000);
        boolean settled = state.isChangedAtOrAfter(DEVICE, SESSION, CHANGED_SEQ, CHANGED_TS, CHANGED_TS + 61_000);

        // then
        assertThat(earlier).isTrue();
        assertThat(settled).isTrue();
    }

    @Test
    @DisplayName("식별자와 잰 시각이 없는 위치나 바꾼 위치를 모르는 행은 비교하지 않는다")
    void 식별자와_시각이_없으면_비교하지_않는다() {
        // given
        SeniorStayState unknown = SeniorStayState.start(
                1L, 37.5, 127.0, LocalDateTime.of(2026, 12, 1, 12, 0), "HOME", "집");
        SeniorStayState known = changedBy(CHANGED_SEQ, CHANGED_TS, CHANGED_TS);

        // when
        boolean withoutRow = unknown.isChangedAtOrAfter(DEVICE, SESSION, CHANGED_SEQ, CHANGED_TS - 20_000, CHANGED_TS);
        boolean withoutFix = known.isChangedAtOrAfter(null, null, null, null, CHANGED_TS);

        // then
        assertThat(withoutRow).isFalse();
        assertThat(withoutFix).isFalse();
    }

    private static SeniorStayState changedBy(long seq, Long tsMs, long receivedAtMs) {
        SeniorStayState state = SeniorStayState.start(
                1L, 37.5, 127.0, LocalDateTime.of(2026, 12, 1, 12, 0), "HOME", "집");
        state.markChangedBy(DEVICE, SESSION, seq, tsMs, receivedAtMs);
        return state;
    }
}
