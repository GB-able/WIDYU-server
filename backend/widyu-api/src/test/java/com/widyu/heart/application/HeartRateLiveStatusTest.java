package com.widyu.heart.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.widyu.fcm.application.degraded.DegradedEmergencyAlertService;
import com.widyu.global.config.JpaAuditingConfig;
import com.widyu.global.properties.SensorProperties;
import com.widyu.heart.HeartRateEvent;
import com.widyu.heart.HeartRateStatus;
import com.widyu.heart.dto.response.HeartRateStatusResponse;
import com.widyu.heart.repository.HeartRateEmergencyRepository;
import com.widyu.heart.repository.HeartRateEventRepository;
import com.widyu.heart.repository.HeartRateResultRepository;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.repository.MemberRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

/** 심박 상태 조회 실시간 재생(mode=live)이 실제 테이블에서 고르는 샘플(LLD-0198). */
@DataJpaTest
@ActiveProfiles("test")
@Import(JpaAuditingConfig.class)
@DisplayName("심박 상태 실시간 재생 조회")
class HeartRateLiveStatusTest {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final Duration LIVE_DELAY = Duration.ofSeconds(10);
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 11, 30, 19, 0, 0, 491_000_000);

    @Autowired private HeartRateEventRepository heartRateEventRepository;
    @Autowired private MemberRepository memberRepository;

    @Test
    @DisplayName("1초 간격 샘플을 1초마다 조회하면 지연 이전의 가장 늦은 샘플을 고르고 측정 시각이 1초씩 나아간다")
    void 일초마다_조회하면_지연_이전_가장_늦은_샘플을_고르고_측정시각이_1초씩_나아간다() {
        // given: 워치가 T0부터 20초 동안 1초마다 잰 샘플. 열 번째 샘플만 주의다.
        Member senior = senior("01011950001");
        for (int second = 0; second < 20; second++) {
            HeartRateStatus status = HeartRateStatus.NORMAL;
            if (second == 10) {
                status = HeartRateStatus.CAUTION;
            }
            save(senior, 70 + second, T0.plusSeconds(second), status);
        }
        LocalDateTime firstPoll = T0.plusSeconds(19).plusNanos(200_000_000);

        // when: 기준 시각이 T0+9.2초부터 1초씩 늘어나는 다섯 번의 조회
        List<HeartRateStatusResponse> responses = new ArrayList<>();
        for (int poll = 0; poll < 5; poll++) {
            responses.add(liveService(firstPoll.plusSeconds(poll)).getLiveHeartRateStatus(senior.getId()));
        }

        // then
        assertThat(responses).extracting(HeartRateStatusResponse::measuredAt).containsExactly(
                T0.plusSeconds(9), T0.plusSeconds(10), T0.plusSeconds(11), T0.plusSeconds(12), T0.plusSeconds(13));
        assertThat(responses).extracting(HeartRateStatusResponse::heartRate).containsExactly(79, 80, 81, 82, 83);
        assertThat(responses).extracting(HeartRateStatusResponse::heartRateStatus).containsExactly(
                HeartRateStatus.NORMAL, HeartRateStatus.CAUTION, HeartRateStatus.NORMAL,
                HeartRateStatus.NORMAL, HeartRateStatus.NORMAL);
    }

    @Test
    @DisplayName("기준 시각과 같은 시각에 잰 샘플은 기준 이전으로 보고 고른다")
    void 기준_시각과_같은_시각에_잰_샘플을_고른다() {
        // given
        Member senior = senior("01011950002");
        save(senior, 80, T0, HeartRateStatus.NORMAL);
        save(senior, 81, T0.plusSeconds(1), HeartRateStatus.NORMAL);

        // when
        HeartRateStatusResponse response = liveService(T0.plus(LIVE_DELAY)).getLiveHeartRateStatus(senior.getId());

        // then
        assertThat(response.measuredAt()).isEqualTo(T0);
        assertThat(response.heartRate()).isEqualTo(80);
    }

    @Test
    @DisplayName("측정을 막 시작해 기준 이전 샘플이 없으면 기존 조회처럼 가장 최근 샘플을 반환한다")
    void 기준_이전_샘플이_없으면_가장_최근_샘플을_반환한다() {
        // given: 지금으로부터 4초 전부터 잰 샘플만 있다.
        Member senior = senior("01011950003");
        LocalDateTime now = T0.plusSeconds(4);
        save(senior, 90, T0, HeartRateStatus.NORMAL);
        save(senior, 91, T0.plusSeconds(3), HeartRateStatus.NORMAL);

        // when
        HeartRateStatusResponse response = liveService(now).getLiveHeartRateStatus(senior.getId());

        // then
        assertThat(response.measuredAt()).isEqualTo(T0.plusSeconds(3));
        assertThat(response.heartRate()).isEqualTo(91);
    }

    @Test
    @DisplayName("기준 이전 샘플이 30초보다 오래됐고 최근 샘플이 있으면 가장 최근 샘플을 반환한다")
    void 기준_이전_샘플이_오래됐고_최근_샘플이_있으면_가장_최근_샘플을_반환한다() {
        // given: 1분 끊겼다가 2초 전부터 다시 잰다.
        Member senior = senior("01011950004");
        LocalDateTime now = T0.plusSeconds(62);
        save(senior, 70, T0, HeartRateStatus.NORMAL);
        save(senior, 95, T0.plusSeconds(60), HeartRateStatus.CAUTION);

        // when
        HeartRateStatusResponse response = liveService(now).getLiveHeartRateStatus(senior.getId());

        // then
        assertThat(response.measuredAt()).isEqualTo(T0.plusSeconds(60));
        assertThat(response.heartRateStatus()).isEqualTo(HeartRateStatus.CAUTION);
    }

    @Test
    @DisplayName("고른 샘플이 정확히 30초 전에 잰 것이면 그 값을 반환한다")
    void 고른_샘플이_정확히_30초_전이면_그_값을_반환한다() {
        // given
        Member senior = senior("01011950005");
        save(senior, 88, T0, HeartRateStatus.EMERGENCY);

        // when
        HeartRateStatusResponse response = liveService(T0.plusSeconds(30)).getLiveHeartRateStatus(senior.getId());

        // then
        assertThat(response.heartRateStatus()).isEqualTo(HeartRateStatus.EMERGENCY);
        assertThat(response.heartRate()).isEqualTo(88);
        assertThat(response.measuredAt()).isEqualTo(T0);
    }

    @Test
    @DisplayName("마지막 샘플이 30초보다 오래됐으면 UNKNOWN과 빈 심박수를 반환한다")
    void 마지막_샘플이_30초보다_오래됐으면_UNKNOWN을_반환한다() {
        // given
        Member senior = senior("01011950006");
        save(senior, 176, T0, HeartRateStatus.EMERGENCY);

        // when
        HeartRateStatusResponse response = liveService(T0.plusSeconds(30).plusNanos(1_000_000))
                .getLiveHeartRateStatus(senior.getId());

        // then
        assertThat(response.memberId()).isEqualTo(senior.getId());
        assertThat(response.heartRateStatus()).isEqualTo(HeartRateStatus.UNKNOWN);
        assertThat(response.heartRate()).isNull();
        assertThat(response.measuredAt()).isNull();
    }

    @Test
    @DisplayName("샘플이 하나도 없으면 UNKNOWN을 반환한다")
    void 샘플이_없으면_UNKNOWN을_반환한다() {
        // given
        Member senior = senior("01011950007");

        // when
        HeartRateStatusResponse response = liveService(T0).getLiveHeartRateStatus(senior.getId());

        // then
        assertThat(response.heartRateStatus()).isEqualTo(HeartRateStatus.UNKNOWN);
        assertThat(response.heartRate()).isNull();
    }

    /** 최신값 저장소(Redis)는 비어 있다고 본다. 기본 조회는 DB의 마지막 샘플로 대신한다. */
    private HeartRateService liveService(LocalDateTime now) {
        HeartRateService service = new HeartRateService(
                mock(HeartRateAnomalyDetector.class),
                mock(HeartRatePersistenceService.class),
                mock(HeartRateResultRepository.class),
                heartRateEventRepository,
                mock(HeartRateEmergencyRepository.class),
                memberRepository,
                mock(DegradedEmergencyAlertService.class),
                mock(SensorProperties.class));
        ReflectionTestUtils.setField(service, "clock", Clock.fixed(now.atZone(SEOUL).toInstant(), SEOUL));
        ReflectionTestUtils.setField(service, "liveDelay", LIVE_DELAY);
        return service;
    }

    private Member senior(String phone) {
        return memberRepository.save(Member.createMember(MemberType.SENIOR, "시니어", phone));
    }

    private void save(Member member, int heartRate, LocalDateTime measuredAt, HeartRateStatus status) {
        heartRateEventRepository.save(HeartRateEvent.of(member, heartRate, measuredAt, status, "HIGH", "batch"));
    }
}
