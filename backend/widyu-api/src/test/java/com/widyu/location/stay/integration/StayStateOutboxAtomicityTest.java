package com.widyu.location.stay.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.willThrow;


import com.widyu.fcm.application.FcmOutboxService;
import com.widyu.fcm.application.FcmTransport;
import com.widyu.fcm.dto.FcmSendDto;
import com.widyu.global.entity.Status;
import com.widyu.global.infrastructure.s3.S3Service;
import com.widyu.location.SeniorLocation;
import com.widyu.location.parentlocation.repository.ParentLocationRepository;
import com.widyu.location.realtime.application.LocationIngestService;
import com.widyu.location.realtime.application.LocationJudgeService;
import com.widyu.location.realtime.application.LocationMaintenanceService;
import com.widyu.location.realtime.application.LocationQueryService;
import com.widyu.location.realtime.dto.LocationUpdateRequest;
import com.widyu.location.realtime.dto.LocationUpdateResponse;
import com.widyu.location.realtime.repository.SeniorLocationRepository;
import com.widyu.location.stay.SafeZoneAlertState;
import com.widyu.location.stay.SeniorStayState;
import com.widyu.location.stay.application.SeniorStayStateService;
import com.widyu.location.stay.repository.SeniorStayStateRepository;
import com.widyu.member.Family;
import com.widyu.member.FamilyMembership;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.SeniorProfile;
import com.widyu.member.repository.FamilyMembershipRepository;
import com.widyu.member.repository.FamilyRepository;
import com.widyu.member.repository.MemberRepository;
import com.widyu.member.repository.SeniorProfileRepository;
import com.widyu.parentlocation.LocationType;
import com.widyu.parentlocation.ParentLocation;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * 체류, 안전구역 판정 상태가 알림 Outbox(알림 센터 행 포함)와 같은 MySQL 트랜잭션에서 커밋, 롤백되는지 본다(LLD-0141).
 * 실제 Spring 트랜잭션, JPA, 이벤트 리스너, Outbox 서비스를 쓰고 Redis 최신 위치 저장소만 대역이다(H2).
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "firebase.config-path=/dev/null",
        "s3.credentials.access-key=test",
        "s3.credentials.secret-key=test",
        "s3.region.statics=ap-northeast-2",
        "s3.bucket-name=test-bucket",
        "coolsms.api-key=test",
        "coolsms.api-secret=test",
        "coolsms.api-url=https://api.coolsms.co.kr",
        "coolsms.from-phone-number=01000000000",
        "coolsms.verification-code-length=6",
        "coolsms.verification-code-ttl=300",
        "coolsms.message-template=인증번호: {code}",
        // 기존 시나리오는 즉시 이탈을 본다. 확정 지연은 아래 시험이 판정 빈의 값을 바꿔 본다(LLD-0192).
        "location.safe-zone.exit-confirm-sec=0"
})
@DisplayName("체류 상태와 알림 Outbox 원자성")
class StayStateOutboxAtomicityTest {

    private static final double HOME_LAT = 37.5665;
    private static final double HOME_LNG = 126.9780;
    private static final double NEAR_HOME_LAT = 37.5666; // 약 11m, 같은 체류
    private static final double AWAY_LAT = 37.5765; // 약 1.1km, 안심구역(75m) 밖
    private static final double FURTHER_AWAY_LAT = 37.5775; // AWAY_LAT에서 약 110m 더, 역시 밖
    private static final AtomicInteger SEQ = new AtomicInteger();

    @MockBean private FcmTransport transport;
    @MockBean private S3Service s3Service;
    @MockBean private S3Client s3Client;
    @MockBean private net.bramp.ffmpeg.FFmpeg ffmpeg;
    @MockBean private net.bramp.ffmpeg.FFprobe ffprobe;
    @MockBean private SeniorLocationRepository seniorLocationRepository;
    // 이동 경로 쓰기만 막는다. 빈을 통째로 대역으로 바꾸면 Redis 저장소 설정이 깨진다.
    @SpyBean(name = "redisTemplate") private RedisTemplate<String, Object> redisTemplate;
    @SpyBean private FcmOutboxService fcmOutboxService;
    @SpyBean private SeniorStayStateService stayStateService;

    @Autowired private LocationIngestService ingestService;
    @Autowired private LocationJudgeService judgeService;
    @Autowired private LocationQueryService queryService;
    @Autowired private LocationMaintenanceService maintenanceService;
    @Autowired private SeniorStayStateRepository stayStateRepository;
    @Autowired private MemberRepository memberRepository;
    @Autowired private FamilyRepository familyRepository;
    @Autowired private SeniorProfileRepository seniorProfileRepository;
    @Autowired private FamilyMembershipRepository familyMembershipRepository;
    @Autowired private ParentLocationRepository parentLocationRepository;
    @Autowired private JdbcTemplate jdbc;

    @org.junit.jupiter.api.BeforeEach
    void 이동_경로_쓰기를_막는다() {
        org.mockito.Mockito.doReturn(org.mockito.Mockito.mock(org.springframework.data.redis.core.ListOperations.class))
                .when(redisTemplate).opsForList();
        org.mockito.Mockito.doReturn(true).when(redisTemplate)
                .expire(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong(), any());
    }

    @Test
    @DisplayName("집에서 나갔다 돌아오면 상태 행에 묶음이 남고 이탈, 복귀 알림이 한 번씩 저장되며 같은 자리 위치는 행을 바꾸지 않는다")
    void 나갔다_돌아오면_상태와_알림이_한_번씩_저장된다() {
        // given
        Long seniorId = seniorWithGuardianAndHome();
        LocationUpdateResponse atHome = ingestService.applyRealtime(request(seniorId, HOME_LAT), seniorId);

        // when
        LocationUpdateResponse stillHome =
                ingestService.applyRealtime(request(seniorId, NEAR_HOME_LAT), seniorId);
        ingestService.applyRealtime(request(seniorId, AWAY_LAT), seniorId);
        LocationUpdateResponse back = ingestService.applyRealtime(request(seniorId, HOME_LAT), seniorId);

        // then
        assertThat(stillHome.stayStartTime()).isEqualTo(atHome.stayStartTime());
        assertThat(back.locationType()).isEqualTo("HOME");
        assertThat(alerts(seniorId, "SAFE_ZONE_EXITED")).isEqualTo(1);
        assertThat(alerts(seniorId, "SAFE_ZONE_ENTERED")).isEqualTo(1);
        SeniorStayState state = stayStateRepository.findById(seniorId).orElseThrow();
        assertThat(state.getAlertState()).isEqualTo(SafeZoneAlertState.RETURNED);
        assertThat(queryService.getOutingStatus(seniorId)).isFalse();
    }

    @Test
    @DisplayName("집에서 나간 뒤 밖에서 30m 넘게 움직여도 체류 시작은 나간 시각이고 그 시각이 상태 행에 저장된다")
    void 밖에서_움직여도_나간_시각이_저장되고_유지된다() {
        // given
        Long seniorId = seniorWithGuardianAndHome();
        ingestService.applyRealtime(request(seniorId, HOME_LAT), seniorId);
        LocationUpdateResponse left = ingestService.applyRealtime(request(seniorId, AWAY_LAT), seniorId);

        // when
        LocationUpdateResponse walking =
                ingestService.applyRealtime(request(seniorId, FURTHER_AWAY_LAT), seniorId);

        // then
        assertThat(walking.stayStartTime()).isEqualTo(left.stayStartTime());
        SeniorStayState state = stayStateRepository.findById(seniorId).orElseThrow();
        assertThat(state.getLatitude()).isEqualTo(FURTHER_AWAY_LAT);
        assertThat(state.getZoneChangedAt()).isEqualTo(left.stayStartTime());
        assertThat(state.getStayStartedAt()).isAfterOrEqualTo(state.getZoneChangedAt());
    }

    @Test
    @DisplayName("이탈 확정 시간 안에 밖으로 찍혔다 돌아오면 상태 행은 HOME 그대로이고 알림이 없으며, 확정 시간이 지나도록 밖이면 이탈 알림이 한 번 저장된다")
    void 이탈_확정_대기는_상태_행에_남고_확정_시간이_지나야_알린다() {
        // given
        Object judgeTarget = AopTestUtils.getUltimateTargetObject(judgeService);
        ReflectionTestUtils.setField(judgeTarget, "exitConfirmSec", 60L);
        try {
            Long seniorId = seniorWithGuardianAndHome();
            ingestService.applyRealtime(request(seniorId, HOME_LAT), seniorId);

            // when: 한 번 튀었다 돌아온다
            LocationUpdateResponse spike = ingestService.applyRealtime(request(seniorId, AWAY_LAT), seniorId);
            LocalDateTime pendingSince = stayStateRepository.findById(seniorId).orElseThrow().getPendingExitSince();
            ingestService.applyRealtime(request(seniorId, HOME_LAT), seniorId);

            // then
            assertThat(spike.locationType()).isEqualTo("HOME");
            assertThat(pendingSince).isNotNull();
            assertThat(stayStateRepository.findById(seniorId).orElseThrow().getPendingExitSince()).isNull();
            assertThat(alerts(seniorId, "SAFE_ZONE_EXITED")).isZero();

            // when: 다시 나가 확정 시간이 지나도록 밖이다
            ingestService.applyRealtime(request(seniorId, AWAY_LAT), seniorId);
            jdbc.update("UPDATE senior_stay_state SET pending_exit_since = ? WHERE member_id = ?",
                    LocalDateTime.now().minusSeconds(61), seniorId);
            LocationUpdateResponse confirmed = ingestService.applyRealtime(request(seniorId, AWAY_LAT), seniorId);

            // then
            assertThat(confirmed.locationType()).isNull();
            assertThat(alerts(seniorId, "SAFE_ZONE_EXITED")).isEqualTo(1);
            assertThat(alerts(seniorId, "SAFE_ZONE_ENTERED")).isZero();
            SeniorStayState state = stayStateRepository.findById(seniorId).orElseThrow();
            assertThat(state.getPendingExitSince()).isNull();
            assertThat(state.getAlertState()).isEqualTo(SafeZoneAlertState.EXITED);
        } finally {
            ReflectionTestUtils.setField(judgeTarget, "exitConfirmSec", 0L);
        }
    }

    @Test
    @DisplayName("이탈 알림 저장이 실패해 트랜잭션이 롤백되면 상태도 남지 않고, 같은 위치를 다시 보내면 이탈과 알림이 함께 한 번 저장된다")
    void 알림_저장이_실패하면_상태도_롤백되고_재전송으로_복구된다() {
        // given
        Long seniorId = seniorWithGuardianAndHome();
        ingestService.applyRealtime(request(seniorId, HOME_LAT), seniorId);
        willThrow(new IllegalStateException("Outbox 저장 실패"))
                .willCallRealMethod()
                .given(fcmOutboxService).enqueue(any(), any(FcmSendDto.class));

        // when
        LocationUpdateRequest away = request(seniorId, AWAY_LAT);
        assertThatThrownBy(() -> ingestService.applyRealtime(away, seniorId))
                .isInstanceOf(IllegalStateException.class);
        SeniorStayState afterRollback = stayStateRepository.findById(seniorId).orElseThrow();
        int alertsAfterRollback = alerts(seniorId, "SAFE_ZONE_EXITED");
        ingestService.applyRealtime(away, seniorId);

        // then
        assertThat(afterRollback.getLocationType()).isEqualTo("HOME");
        assertThat(afterRollback.getAlertState()).isNull();
        assertThat(alertsAfterRollback).isZero();
        assertThat(alerts(seniorId, "SAFE_ZONE_EXITED")).isEqualTo(1);
        SeniorStayState recovered = stayStateRepository.findById(seniorId).orElseThrow();
        assertThat(recovered.getLocationType()).isNull();
        assertThat(recovered.getAlertState()).isEqualTo(SafeZoneAlertState.EXITED);
    }

    @Test
    @DisplayName("커밋 뒤 최신 위치 저장이 Redis 장애로 실패해도 상태와 알림은 남고, 같은 위치를 다시 보내면 알림을 다시 만들지 않는다")
    void 커밋_뒤_최신_위치_저장이_실패해도_재전송에서_알림이_중복되지_않는다() {
        // given
        Long seniorId = seniorWithGuardianAndHome();
        ingestService.applyRealtime(request(seniorId, HOME_LAT), seniorId);
        willThrow(new RedisConnectionFailureException("down"))
                .willReturn(null)
                .given(seniorLocationRepository).save(any(SeniorLocation.class));

        // when
        LocationUpdateRequest away = request(seniorId, AWAY_LAT);
        assertThatThrownBy(() -> ingestService.applyRealtime(away, seniorId))
                .isInstanceOf(RedisConnectionFailureException.class);
        ingestService.applyRealtime(away, seniorId);

        // then
        assertThat(alerts(seniorId, "SAFE_ZONE_EXITED")).isEqualTo(1);
        assertThat(stayStateRepository.findById(seniorId).orElseThrow().getAlertState())
                .isEqualTo(SafeZoneAlertState.EXITED);
    }

    @Test
    @DisplayName("대기를 연 밖 위치의 최신 위치 쓰기가 실패한 뒤 확정 시간이 지나 같은 위치가 재전송되면 이탈을 확정하지 않고 최신 위치 반영만 다시 하며, 새로 잰 밖 위치에서 한 번 확정한다")
    void 대기를_연_위치의_재전송은_확정하지_않고_최신_위치만_복구한다() {
        // given: 최신 위치 대역은 늘 비어 있어 Redis 순서 검사가 모든 위치를 통과시킨다(Redis가 판정보다 뒤처진 상태)
        Object judgeTarget = AopTestUtils.getUltimateTargetObject(judgeService);
        ReflectionTestUtils.setField(judgeTarget, "exitConfirmSec", 60L);
        try {
            long now = System.currentTimeMillis();
            Long seniorId = seniorWithGuardianAndHome();
            ingestService.applyRealtime(fix(seniorId, HOME_LAT, now - 30_000), seniorId);
            willThrow(new RedisConnectionFailureException("down"))
                    .willReturn(null)
                    .given(seniorLocationRepository).save(any(SeniorLocation.class));
            LocationUpdateRequest away = fix(seniorId, AWAY_LAT, now - 20_000);
            assertThatThrownBy(() -> ingestService.applyRealtime(away, seniorId))
                    .isInstanceOf(RedisConnectionFailureException.class);
            ageExitHold(seniorId);

            // when: ACK를 못 받은 앱이 같은 위치를 확정 시간 뒤에 다시 보낸다
            LocationUpdateResponse resent = ingestService.applyRealtime(away, seniorId);

            // then
            assertThat(resent.locationType()).isEqualTo("HOME");
            assertThat(resent.locationSource()).isEqualTo(com.widyu.location.realtime.dto.LocationSource.LATEST);
            assertThat(stayStateRepository.findById(seniorId).orElseThrow().getPendingExitSince()).isNotNull();
            assertThat(alerts(seniorId, "SAFE_ZONE_EXITED")).isZero();
            org.mockito.BDDMockito.then(seniorLocationRepository).should(org.mockito.Mockito.times(3))
                    .save(any(SeniorLocation.class));

            // when: 확정 시간 뒤에 새로 잰 밖 위치
            LocationUpdateResponse confirmed =
                    ingestService.applyRealtime(fix(seniorId, AWAY_LAT, now - 10_000), seniorId);

            // then
            assertThat(confirmed.locationType()).isNull();
            assertThat(alerts(seniorId, "SAFE_ZONE_EXITED")).isEqualTo(1);
        } finally {
            ReflectionTestUtils.setField(judgeTarget, "exitConfirmSec", 0L);
        }
    }

    @Test
    @DisplayName("밖 위치의 최신 위치 쓰기가 실패한 뒤 같은 순간에 잰 다른 밖 위치와 처음 위치의 재전송은 판정 없이 최신 위치에 반영되고, 확정 시간이 지나도 이탈을 확정하지 않는다")
    void 같은_순간의_측정은_판정_없이_최신_위치에_반영된다() {
        // given
        Object judgeTarget = AopTestUtils.getUltimateTargetObject(judgeService);
        ReflectionTestUtils.setField(judgeTarget, "exitConfirmSec", 60L);
        try {
            long now = System.currentTimeMillis();
            Long seniorId = seniorWithGuardianAndHome();
            ingestService.applyRealtime(fix(seniorId, HOME_LAT, now - 30_000), seniorId);
            willThrow(new RedisConnectionFailureException("down"))
                    .willReturn(null)
                    .given(seniorLocationRepository).save(any(SeniorLocation.class));
            LocationUpdateRequest first = fix(seniorId, AWAY_LAT, now - 20_000);
            assertThatThrownBy(() -> ingestService.applyRealtime(first, seniorId))
                    .isInstanceOf(RedisConnectionFailureException.class);

            // when: 같은 순간에 잰 다른 측정(seq만 다름)이 오고, 확정 시간이 지나 ACK를 못 받은 처음 위치가 재전송된다.
            // 우편함은 같은 시각에 기다리던 위치를 앞 작업의 결과로 끝내므로(LLD-0144), 다른 측정이 생략으로 끝나면 처음
            // 위치의 재전송도 생략으로 끝나 최신 위치가 복구되지 않는다. 그래서 다른 측정도 최신 위치에 반영한다.
            LocationUpdateResponse sameMoment =
                    ingestService.applyRealtime(fix(seniorId, AWAY_LAT, now - 20_000), seniorId);
            ageExitHold(seniorId);
            LocationUpdateResponse resent = ingestService.applyRealtime(first, seniorId);

            // then
            assertThat(sameMoment.locationSource()).isEqualTo(com.widyu.location.realtime.dto.LocationSource.LATEST);
            assertThat(resent.locationSource()).isEqualTo(com.widyu.location.realtime.dto.LocationSource.LATEST);
            SeniorStayState state = stayStateRepository.findById(seniorId).orElseThrow();
            assertThat(state.getChangedBySeq()).isEqualTo(first.seq());
            assertThat(state.getPendingExitSince()).isNotNull();
            assertThat(alerts(seniorId, "SAFE_ZONE_EXITED")).isZero();
            org.mockito.BDDMockito.then(seniorLocationRepository).should(org.mockito.Mockito.times(4))
                    .save(any(SeniorLocation.class));
        } finally {
            ReflectionTestUtils.setField(judgeTarget, "exitConfirmSec", 0L);
        }
    }

    @Test
    @DisplayName("대기를 지운 안 위치의 최신 위치 쓰기가 실패한 뒤 그보다 먼저 잰 밖 위치가 늦게 오면 대기를 다시 열지 않고 최신 위치로도 쓰지 않는다")
    void 대기를_지운_뒤_늦게_온_옛_밖_위치는_대기를_열지_않는다() {
        // given
        Object judgeTarget = AopTestUtils.getUltimateTargetObject(judgeService);
        ReflectionTestUtils.setField(judgeTarget, "exitConfirmSec", 60L);
        try {
            long now = System.currentTimeMillis();
            Long seniorId = seniorWithGuardianAndHome();
            ingestService.applyRealtime(fix(seniorId, HOME_LAT, now - 40_000), seniorId);
            ingestService.applyRealtime(fix(seniorId, AWAY_LAT, now - 30_000), seniorId);
            willThrow(new RedisConnectionFailureException("down"))
                    .willReturn(null)
                    .given(seniorLocationRepository).save(any(SeniorLocation.class));
            LocationUpdateRequest back = fix(seniorId, HOME_LAT, now - 10_000);
            assertThatThrownBy(() -> ingestService.applyRealtime(back, seniorId))
                    .isInstanceOf(RedisConnectionFailureException.class);

            // when: 취소보다 먼저 잰 밖 위치가 늦게 도착한다
            LocationUpdateResponse late = ingestService.applyRealtime(fix(seniorId, AWAY_LAT, now - 20_000), seniorId);

            // then: 앞의 두 위치와 실패한 한 번만 최신 위치를 쓰려 했다
            assertThat(late.locationSource()).isEqualTo(com.widyu.location.realtime.dto.LocationSource.REQUEST);
            SeniorStayState state = stayStateRepository.findById(seniorId).orElseThrow();
            assertThat(state.getPendingExitSince()).isNull();
            assertThat(state.getChangedByOrderMs()).isEqualTo(now - 10_000);
            assertThat(alerts(seniorId, "SAFE_ZONE_EXITED")).isZero();
            org.mockito.BDDMockito.then(seniorLocationRepository).should(org.mockito.Mockito.times(3))
                    .save(any(SeniorLocation.class));
        } finally {
            ReflectionTestUtils.setField(judgeTarget, "exitConfirmSec", 0L);
        }
    }

    @Test
    @DisplayName("대기 중 밖 위치의 최신 위치 쓰기가 실패한 뒤 확정 시간이 지나 그보다 먼저 잰 밖 위치가 늦게 와도 이탈을 확정하지 않는다")
    void 대기_중_늦게_온_옛_밖_위치는_확정하지_않는다() {
        // given: 대기를 연 뒤 계속 밖인 위치를 판정했지만 최신 위치 쓰기가 실패했다
        Object judgeTarget = AopTestUtils.getUltimateTargetObject(judgeService);
        ReflectionTestUtils.setField(judgeTarget, "exitConfirmSec", 60L);
        try {
            long now = System.currentTimeMillis();
            Long seniorId = seniorWithGuardianAndHome();
            ingestService.applyRealtime(fix(seniorId, HOME_LAT, now - 40_000), seniorId);
            ingestService.applyRealtime(fix(seniorId, AWAY_LAT, now - 30_000), seniorId);
            willThrow(new RedisConnectionFailureException("down"))
                    .willReturn(null)
                    .given(seniorLocationRepository).save(any(SeniorLocation.class));
            LocationUpdateRequest stillAway = fix(seniorId, AWAY_LAT, now - 10_000);
            assertThatThrownBy(() -> ingestService.applyRealtime(stillAway, seniorId))
                    .isInstanceOf(RedisConnectionFailureException.class);
            ageExitHold(seniorId);

            // when: 대기 중 마지막으로 판정한 위치보다 먼저 잰 밖 위치가 확정 시간 뒤에 도착한다
            LocationUpdateResponse late = ingestService.applyRealtime(fix(seniorId, AWAY_LAT, now - 20_000), seniorId);

            // then
            assertThat(late.locationSource()).isEqualTo(com.widyu.location.realtime.dto.LocationSource.REQUEST);
            SeniorStayState state = stayStateRepository.findById(seniorId).orElseThrow();
            assertThat(state.getLocationType()).isEqualTo("HOME");
            assertThat(state.getPendingExitSince()).isNotNull();
            assertThat(alerts(seniorId, "SAFE_ZONE_EXITED")).isZero();
        } finally {
            ReflectionTestUtils.setField(judgeTarget, "exitConfirmSec", 0L);
        }
    }

    @Test
    @DisplayName("같은 자리 위치의 최신 위치 쓰기가 실패한 뒤 그보다 먼저 잰 밖 위치가 늦게 와 대기를 열어도 같은 자리 위치가 재전송되면 대기를 지우고 알림은 없다")
    void 같은_자리_위치가_실패한_뒤_늦게_온_밖_위치의_대기는_재전송이_지운다() {
        // given: 같은 자리 위치는 행을 쓰지 않으므로 그 위치를 판정에 반영했다는 기록이 없다(LLD-0218 한계)
        Object judgeTarget = AopTestUtils.getUltimateTargetObject(judgeService);
        ReflectionTestUtils.setField(judgeTarget, "exitConfirmSec", 60L);
        try {
            long now = System.currentTimeMillis();
            Long seniorId = seniorWithGuardianAndHome();
            ingestService.applyRealtime(fix(seniorId, HOME_LAT, now - 40_000), seniorId);
            willThrow(new RedisConnectionFailureException("down"))
                    .willReturn(null)
                    .given(seniorLocationRepository).save(any(SeniorLocation.class));
            LocationUpdateRequest stillHome = fix(seniorId, NEAR_HOME_LAT, now - 10_000);
            assertThatThrownBy(() -> ingestService.applyRealtime(stillHome, seniorId))
                    .isInstanceOf(RedisConnectionFailureException.class);
            ingestService.applyRealtime(fix(seniorId, AWAY_LAT, now - 20_000), seniorId);
            assertThat(stayStateRepository.findById(seniorId).orElseThrow().getPendingExitSince()).isNotNull();

            // when: ACK를 못 받은 같은 자리 위치가 다시 온다
            ingestService.applyRealtime(stillHome, seniorId);

            // then
            SeniorStayState state = stayStateRepository.findById(seniorId).orElseThrow();
            assertThat(state.getPendingExitSince()).isNull();
            assertThat(state.getLocationType()).isEqualTo("HOME");
            assertThat(alerts(seniorId, "SAFE_ZONE_EXITED")).isZero();
        } finally {
            ReflectionTestUtils.setField(judgeTarget, "exitConfirmSec", 0L);
        }
    }

    @Test
    @DisplayName("기기 시계가 앞서 미래 시각으로 잰 밖 위치도 최신 위치 쓰기가 실패한 뒤 확정 시간이 지나 재전송되면 이탈을 확정하지 않는다")
    void 시계가_앞선_위치의_재전송도_확정하지_않는다() {
        // given: 순서 시각(LLD-0140)은 받은 시각으로 잘려 재전송 때마다 커지지만, 행에는 앱이 잰 시각 원본이 남는다
        Object judgeTarget = AopTestUtils.getUltimateTargetObject(judgeService);
        ReflectionTestUtils.setField(judgeTarget, "exitConfirmSec", 60L);
        try {
            long now = System.currentTimeMillis();
            Long seniorId = seniorWithGuardianAndHome();
            ingestService.applyRealtime(fix(seniorId, HOME_LAT, now - 10_000), seniorId);
            willThrow(new RedisConnectionFailureException("down"))
                    .willReturn(null)
                    .given(seniorLocationRepository).save(any(SeniorLocation.class));
            LocationUpdateRequest aheadAway = fix(seniorId, AWAY_LAT, now + 120_000);
            assertThatThrownBy(() -> ingestService.applyRealtime(aheadAway, seniorId))
                    .isInstanceOf(RedisConnectionFailureException.class);
            ageExitHold(seniorId);

            // when
            LocationUpdateResponse resent = ingestService.applyRealtime(aheadAway, seniorId);

            // then
            assertThat(resent.locationType()).isEqualTo("HOME");
            assertThat(stayStateRepository.findById(seniorId).orElseThrow().getPendingExitSince()).isNotNull();
            assertThat(alerts(seniorId, "SAFE_ZONE_EXITED")).isZero();
        } finally {
            ReflectionTestUtils.setField(judgeTarget, "exitConfirmSec", 0L);
        }
    }

    @Test
    @DisplayName("같은 자리(30m) 위치는 행을 바꾼 위치로 남지 않는다")
    void 같은_자리_위치는_반영한_위치_시각을_쓰지_않는다() {
        // given
        long now = System.currentTimeMillis();
        Long seniorId = seniorWithGuardianAndHome();
        ingestService.applyRealtime(fix(seniorId, HOME_LAT, now - 20_000), seniorId);

        // when
        ingestService.applyRealtime(fix(seniorId, NEAR_HOME_LAT, now - 10_000), seniorId);

        // then
        assertThat(stayStateRepository.findById(seniorId).orElseThrow().getChangedByOrderMs()).isEqualTo(now - 20_000);
    }

    @Test
    @DisplayName("회원 순서 잠금을 거치지 않는 두 판정(다른 인스턴스)이 같은 회원의 첫 상태를 동시에 만들어도 PK가 행 하나만 남기고 진 쪽은 상태와 알림을 남기지 않는다")
    void 첫_상태를_동시에_만들어도_행은_하나다() throws Exception {
        // given
        Long seniorId = seniorWithGuardianAndHome();
        // 두 판정이 모두 INSERT 직전의 마지막 읽기(lockForChange)에서 "행 없음"을 본 뒤에 INSERT로 가게 맞춘다.
        // 첫 읽기(find)만 맞추면 한쪽이 먼저 커밋한 행을 다른 쪽이 lockForChange에서 읽어 UPDATE로 끝날 수 있다(H2는
        // READ COMMITTED라 보이고, MySQL REPEATABLE READ는 트랜잭션 스냅숏이라 보이지 않는다). #1119
        // lockForChange는 MANDATORY라 트랜잭션 프록시를 거치지 않게 프록시 안쪽 스파이에 스텁한다.
        java.util.concurrent.CyclicBarrier bothRead = new java.util.concurrent.CyclicBarrier(2);
        SeniorStayStateService stayStateSpy = AopTestUtils.getUltimateTargetObject(stayStateService);
        org.mockito.BDDMockito.willAnswer(invocation -> {
            Object read = invocation.callRealMethod();
            bothRead.await(10, TimeUnit.SECONDS);
            return read;
        }).given(stayStateSpy).lockForChange(seniorId);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> results = new ArrayList<>();
        for (double latitude : new double[]{HOME_LAT, AWAY_LAT}) {
            results.add(pool.submit(() -> {
                start.await();
                try {
                    judgeService.judge(request(seniorId, latitude), System.currentTimeMillis());
                    return "ok";
                } catch (RuntimeException e) {
                    return e.getClass().getSimpleName();
                }
            }));
        }

        // when
        List<String> outcomes = new ArrayList<>();
        try {
            start.countDown();
            for (Future<String> result : results) {
                outcomes.add(result.get(30, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        // then
        Integer rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM senior_stay_state WHERE member_id = ?", Integer.class, seniorId);
        assertThat(rows).isEqualTo(1);
        assertThat(outcomes).containsExactlyInAnyOrder("ok", "DataIntegrityViolationException");
        assertThat(alerts(seniorId, "SAFE_ZONE_EXITED") + alerts(seniorId, "SAFE_ZONE_ENTERED")).isZero();
    }

    @Test
    @DisplayName("활성이 아닌 회원은 최신 위치가 만료돼 없어도 TTL 갱신 때 체류 상태 행을 지우고 활성 회원 행은 남긴다")
    void 비활성_회원의_체류_상태는_최신_위치가_없어도_지운다() {
        // given
        Long inactive = seniorWithGuardianAndHome();
        Long active = seniorWithGuardianAndHome();
        ingestService.applyRealtime(request(inactive, HOME_LAT), inactive);
        ingestService.applyRealtime(request(active, HOME_LAT), active);
        jdbc.update("UPDATE member SET status = 'INACTIVE' WHERE id = ?", inactive);
        // 정리는 Redis 위치 키도 지운다. 실제 Redis 없이 돌도록 삭제만 대역으로 막는다.
        org.mockito.Mockito.doReturn(2L).when(redisTemplate).delete(org.mockito.ArgumentMatchers.anyCollection());

        // when
        maintenanceService.refreshLocationTtl();

        // then
        assertThat(stayStateRepository.existsById(inactive)).isFalse();
        assertThat(stayStateRepository.existsById(active)).isTrue();
    }

    private int alerts(Long seniorId, String type) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM fcm_notification WHERE senior_id = ? AND type = ?",
                Integer.class, seniorId, type);
        return count;
    }

    private Long seniorWithGuardianAndHome() {
        int n = SEQ.incrementAndGet();
        Family family = familyRepository.save(Family.createFamily("SS" + String.format("%04d", n)));
        Member senior = memberRepository.save(
                Member.createMember(MemberType.SENIOR, "시니어" + n, "0197" + String.format("%07d", n)));
        seniorProfileRepository.save(SeniorProfile.createSeniorProfile(
                senior, family, "서울", "SSI" + String.format("%04d", n), LocalDate.of(1950, 1, 1)));
        Member guardian = memberRepository.save(
                Member.createMember(MemberType.GUARDIAN, "보호자" + n, "0187" + String.format("%07d", n)));
        familyMembershipRepository.save(FamilyMembership.createMembership(family, guardian));
        parentLocationRepository.save(ParentLocation.builder()
                .member(senior).locationType(LocationType.HOME).placeAddress("서울")
                .latitude(HOME_LAT).longitude(HOME_LNG).name("집").status(Status.ACTIVE).build());
        return senior.getId();
    }

    private static LocationUpdateRequest request(Long memberId, double latitude) {
        return LocationUpdateRequest.of(memberId, latitude, HOME_LNG, null);
    }

    /** 앱이 잰 시각({@code ts_ms})을 싣은 v2 위치. */
    private static LocationUpdateRequest fix(Long memberId, double latitude, long tsMs) {
        return new LocationUpdateRequest(memberId, null, null, null, 2, "device-1", "session-1",
                (long) SEQ.incrementAndGet(), null, null, null, latitude, HOME_LNG, 10.0, null, null, null, null,
                null, null, tsMs, "move");
    }

    /** 밖으로 처음 찍힌 뒤 확정 시간(60초)이 지난 것으로 만든다. */
    private void ageExitHold(Long seniorId) {
        jdbc.update("UPDATE senior_stay_state SET pending_exit_since = ? WHERE member_id = ?",
                LocalDateTime.now().minusSeconds(61), seniorId);
    }
}
