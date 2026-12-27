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
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

/** 심박 상태 조회가 조회자 유형에 따라 실제 테이블에서 고르는 샘플(LLD-0198). 보호자는 지연 재생, 어르신 본인은 최신값. */
@DataJpaTest
@ActiveProfiles("test")
@Import(JpaAuditingConfig.class)
@DisplayName("심박 상태 조회의 보호자 지연 재생")
class HeartRateLiveStatusTest {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final Duration LIVE_DELAY = Duration.ofSeconds(10);
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 11, 30, 19, 0, 0, 491_000_000);

    @Autowired private HeartRateEventRepository heartRateEventRepository;
    @Autowired private MemberRepository memberRepository;

    @Test
    @DisplayName("보호자가 1초 간격 샘플을 1초마다 조회하면 지연 이전의 가장 늦은 샘플을 고르고 측정 시각이 1초씩 나아간다")
    void 보호자가_일초마다_조회하면_지연_이전_가장_늦은_샘플을_고르고_측정시각이_1초씩_나아간다() {
        // given: 워치가 T0부터 20초 동안 1초마다 잰 샘플. 열 번째 샘플만 주의다.
        Member senior = senior("01011950001");
        Member guardian = guardian("01021950001");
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
            responses.add(service(firstPoll.plusSeconds(poll))
                    .getHeartRateStatusForViewer(guardian.getId(), senior.getId()));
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
    @DisplayName("보호자 조회는 기준 시각과 같은 시각에 잰 샘플을 기준 이전으로 보고 고른다")
    void 기준_시각과_같은_시각에_잰_샘플을_고른다() {
        // given
        Member senior = senior("01011950002");
        Member guardian = guardian("01021950002");
        save(senior, 80, T0, HeartRateStatus.NORMAL);
        save(senior, 81, T0.plusSeconds(1), HeartRateStatus.NORMAL);

        // when
        HeartRateStatusResponse response = service(T0.plus(LIVE_DELAY))
                .getHeartRateStatusForViewer(guardian.getId(), senior.getId());

        // then
        assertThat(response.measuredAt()).isEqualTo(T0);
        assertThat(response.heartRate()).isEqualTo(80);
    }

    @Test
    @DisplayName("보호자 조회에서 측정을 막 시작해 기준 이전 샘플이 없으면 가장 최근 샘플을 반환한다")
    void 기준_이전_샘플이_없으면_가장_최근_샘플을_반환한다() {
        // given: 지금으로부터 4초 전부터 잰 샘플만 있다.
        Member senior = senior("01011950003");
        Member guardian = guardian("01021950003");
        LocalDateTime now = T0.plusSeconds(4);
        save(senior, 90, T0, HeartRateStatus.NORMAL);
        save(senior, 91, T0.plusSeconds(3), HeartRateStatus.NORMAL);

        // when
        HeartRateStatusResponse response = service(now)
                .getHeartRateStatusForViewer(guardian.getId(), senior.getId());

        // then
        assertThat(response.measuredAt()).isEqualTo(T0.plusSeconds(3));
        assertThat(response.heartRate()).isEqualTo(91);
    }

    @Test
    @DisplayName("보호자 조회에서 기준 이전 샘플이 30초보다 오래됐고 최근 샘플이 있으면 가장 최근 샘플을 반환한다")
    void 기준_이전_샘플이_오래됐고_최근_샘플이_있으면_가장_최근_샘플을_반환한다() {
        // given: 1분 끊겼다가 2초 전부터 다시 잰다.
        Member senior = senior("01011950004");
        Member guardian = guardian("01021950004");
        LocalDateTime now = T0.plusSeconds(62);
        save(senior, 70, T0, HeartRateStatus.NORMAL);
        save(senior, 95, T0.plusSeconds(60), HeartRateStatus.CAUTION);

        // when
        HeartRateStatusResponse response = service(now)
                .getHeartRateStatusForViewer(guardian.getId(), senior.getId());

        // then
        assertThat(response.measuredAt()).isEqualTo(T0.plusSeconds(60));
        assertThat(response.heartRateStatus()).isEqualTo(HeartRateStatus.CAUTION);
    }

    @Test
    @DisplayName("보호자 조회에서 고른 샘플이 정확히 30초 전에 잰 것이면 그 값을 반환한다")
    void 고른_샘플이_정확히_30초_전이면_그_값을_반환한다() {
        // given
        Member senior = senior("01011950005");
        Member guardian = guardian("01021950005");
        save(senior, 88, T0, HeartRateStatus.EMERGENCY);

        // when
        HeartRateStatusResponse response = service(T0.plusSeconds(30))
                .getHeartRateStatusForViewer(guardian.getId(), senior.getId());

        // then
        assertThat(response.heartRateStatus()).isEqualTo(HeartRateStatus.EMERGENCY);
        assertThat(response.heartRate()).isEqualTo(88);
        assertThat(response.measuredAt()).isEqualTo(T0);
    }

    @Test
    @DisplayName("보호자 조회에서 마지막 샘플이 30초보다 오래됐으면 UNKNOWN과 빈 심박수, 마지막 측정 시각을 반환한다")
    void 마지막_샘플이_30초보다_오래됐으면_UNKNOWN을_반환한다() {
        // given
        Member senior = senior("01011950006");
        Member guardian = guardian("01021950006");
        save(senior, 176, T0, HeartRateStatus.EMERGENCY);

        // when
        HeartRateStatusResponse response = service(T0.plusSeconds(30).plusNanos(1_000_000))
                .getHeartRateStatusForViewer(guardian.getId(), senior.getId());

        // then
        assertThat(response.memberId()).isEqualTo(senior.getId());
        assertThat(response.heartRateStatus()).isEqualTo(HeartRateStatus.UNKNOWN);
        assertThat(response.heartRate()).isNull();
        assertThat(response.measuredAt()).isEqualTo(T0);
    }

    @Test
    @DisplayName("보호자 조회에서 샘플이 하나도 없으면 UNKNOWN과 빈 측정 시각을 반환한다")
    void 샘플이_없으면_UNKNOWN을_반환한다() {
        // given
        Member senior = senior("01011950007");
        Member guardian = guardian("01021950007");

        // when
        HeartRateStatusResponse response = service(T0)
                .getHeartRateStatusForViewer(guardian.getId(), senior.getId());

        // then
        assertThat(response.heartRateStatus()).isEqualTo(HeartRateStatus.UNKNOWN);
        assertThat(response.heartRate()).isNull();
        assertThat(response.measuredAt()).isNull();
    }

    @Test
    @DisplayName("어르신이 본인 심박을 조회하면 지연하지 않고 가장 최근 샘플을 반환한다")
    void 어르신_본인_조회는_가장_최근_샘플을_반환한다() {
        // given: 1초 간격 샘플 20개. 마지막 샘플만 주의다.
        Member senior = senior("01011950008");
        for (int second = 0; second < 20; second++) {
            HeartRateStatus status = HeartRateStatus.NORMAL;
            if (second == 19) {
                status = HeartRateStatus.CAUTION;
            }
            save(senior, 70 + second, T0.plusSeconds(second), status);
        }

        // when
        HeartRateStatusResponse response = service(T0.plusSeconds(19).plusNanos(200_000_000))
                .getHeartRateStatusForViewer(senior.getId(), senior.getId());

        // then
        assertThat(response.measuredAt()).isEqualTo(T0.plusSeconds(19));
        assertThat(response.heartRate()).isEqualTo(89);
        assertThat(response.heartRateStatus()).isEqualTo(HeartRateStatus.CAUTION);
    }

    @Test
    @DisplayName("보호자 조회 중 샘플이 30초를 넘기면 조회가 끝난 뒤 시각으로 판정해 UNKNOWN을 반환한다")
    void 보호자_조회_중_샘플이_30초를_넘기면_UNKNOWN을_반환한다() {
        // given: 조회를 시작할 때는 29.5초 된 샘플이고, 조회가 끝났을 때는 30.5초가 지났다.
        Member senior = senior("01011950009");
        Member guardian = guardian("01021950009");
        save(senior, 176, T0, HeartRateStatus.EMERGENCY);
        Clock clock = new SteppingClock(
                T0.plusSeconds(29).plusNanos(500_000_000), T0.plusSeconds(30).plusNanos(500_000_000));

        // when
        HeartRateStatusResponse response = service(clock)
                .getHeartRateStatusForViewer(guardian.getId(), senior.getId());

        // then
        assertThat(response.heartRateStatus()).isEqualTo(HeartRateStatus.UNKNOWN);
        assertThat(response.heartRate()).isNull();
    }

    /** 최신값 저장소(Redis)는 비어 있다고 본다. 기본 조회는 DB의 마지막 샘플로 대신한다. */
    private HeartRateService service(LocalDateTime now) {
        return service(Clock.fixed(now.atZone(SEOUL).toInstant(), SEOUL));
    }

    private HeartRateService service(Clock clock) {
        HeartRateService service = new HeartRateService(
                mock(HeartRateAnomalyDetector.class),
                mock(HeartRatePersistenceService.class),
                mock(HeartRateResultRepository.class),
                heartRateEventRepository,
                mock(HeartRateEmergencyRepository.class),
                memberRepository,
                mock(DegradedEmergencyAlertService.class),
                mock(SensorProperties.class));
        ReflectionTestUtils.setField(service, "clock", clock);
        ReflectionTestUtils.setField(service, "liveDelay", LIVE_DELAY);
        return service;
    }

    private Member senior(String phone) {
        return memberRepository.save(Member.createMember(MemberType.SENIOR, "시니어", phone));
    }

    private Member guardian(String phone) {
        return memberRepository.save(Member.createMember(MemberType.GUARDIAN, "보호자", phone));
    }

    private void save(Member member, int heartRate, LocalDateTime measuredAt, HeartRateStatus status) {
        heartRateEventRepository.save(HeartRateEvent.of(member, heartRate, measuredAt, status, "HIGH", "batch"));
    }

    /** 읽을 때마다 다음 시각을 주고 마지막 시각에 머무는 시계. 조회 도중 시간이 흐르는 경우를 만든다. */
    private static final class SteppingClock extends Clock {

        private final Deque<Instant> instants = new ArrayDeque<>();

        private SteppingClock(LocalDateTime... times) {
            for (LocalDateTime time : times) {
                instants.add(time.atZone(SEOUL).toInstant());
            }
        }

        @Override
        public Instant instant() {
            if (instants.size() > 1) {
                return instants.poll();
            }
            return instants.peek();
        }

        @Override
        public ZoneId getZone() {
            return SEOUL;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
