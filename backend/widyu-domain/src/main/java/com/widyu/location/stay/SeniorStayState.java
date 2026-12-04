package com.widyu.location.stay;

import com.widyu.global.entity.BaseTimeEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Objects;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * 시니어 한 명의 체류와 안전구역 판정 상태(LLD-0141, ADR-0044). 판정의 권위 있는 저장소이며, 같은 DB 트랜잭션에서
 * 알림 Outbox와 함께 커밋되거나 함께 롤백된다. 이전에는 Redis 체류 키와 알림 표식 키였다.
 *
 * <p>좌표와 시작 시각은 체류가 시작된 지점이다. 같은 자리(30m 안) 위치는 이 행을 바꾸지 않는다. 단 이탈 확정을 기다리는
 * 중({@link #pendingExitSince})에는 같은 자리 위치도 판정을 탄다(LLD-0192).
 * 보호자에게 보이는 체류 시간은 {@link #zoneChangedAt}부터 센다(LLD-0191). 이탈 확정 대기 중에는 구역 상태를 바꾸지 않으므로
 * 이 시각도 그대로이고, 이탈을 확정할 때 {@link #moveTo}가 바꾼다(LLD-0192).
 * 이미 반영한 위치나 그보다 먼저 잰 위치는 다시 판정하지 않는다({@link #changedBySeq}, {@link #changedByOrderMs}, LLD-0218).
 */
@Getter
@Entity
@Table(name = "senior_stay_state")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SeniorStayState extends BaseTimeEntity {

    @Id
    @Column(name = "member_id")
    private Long memberId;

    @Column(nullable = false)
    private Double latitude;

    @Column(nullable = false)
    private Double longitude;

    @Column(name = "stay_started_at", nullable = false)
    private LocalDateTime stayStartedAt;

    /** 체류 지점이 들어간 안전구역 종류(HOME, OTHER). 안전구역 밖이면 null. */
    @Column(name = "location_type", length = 16)
    private String locationType;

    @Column(name = "location_name", length = 255)
    private String locationName;

    /**
     * 안전구역 상태(어느 안전구역 안, 또는 밖)가 마지막으로 바뀐 시각. 같은 구역 안이나 밖에서 30m 넘게 움직여도 그대로다.
     * 보호자 카드의 「N시간 N분 동안 휴식/활동 중」은 이 시각부터 센다(LLD-0191).
     */
    @Column(name = "zone_changed_at", nullable = false)
    private LocalDateTime zoneChangedAt;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "alert_state", length = 16)
    private SafeZoneAlertState alertState;

    /** 알림 묶음이 끝나는 시각. 이 시각이 지나면 {@link #alertState}는 없는 것과 같다. */
    @Column(name = "alert_until")
    private LocalDateTime alertUntil;

    /**
     * 안전구역 안 상태에서 위치가 밖으로 처음 찍힌 시각(LLD-0192). 이탈 확정을 기다리는 중이면 값이 있고, 그동안 체류 지점,
     * 안전구역, 알림 묶음은 바꾸지 않는다. 이탈을 확정하거나 다시 안으로 찍히면 지운다.
     */
    @Column(name = "pending_exit_since")
    private LocalDateTime pendingExitSince;

    /**
     * 이 행을 마지막으로 바꾼 위치의 측정 식별자({@code device_id}, {@code session_id}, {@code seq}, LLD-0218). 위치 원본의
     * 멱등 키와 같아(LLD-0048) 세 값이 모두 같으면 같은 측정의 재전송이다. 잰 시각은 시계가 보정되면 다른 측정과 겹칠 수 있어
     * 식별에 쓰지 않는다. 판정과 같은 트랜잭션에서 커밋되므로 커밋 뒤 Redis 최신 위치 쓰기가 실패해도 남는다. 같은 자리(30m)
     * 위치는 행을 쓰지 않으므로 바꾸지 않는다(LLD-0141). 이 칸이 생기기 전 행, 옛 Redis 상태에서 옮긴 행, 식별자가 없는 옛 형식
     * 위치가 바꾼 행은 null이다.
     */
    @Column(name = "changed_by_device_id", length = 64)
    private String changedByDeviceId;

    @Column(name = "changed_by_session_id", length = 64)
    private String changedBySessionId;

    @Column(name = "changed_by_seq")
    private Long changedBySeq;

    /**
     * 이 행을 마지막으로 바꾼 위치의 순서 시각({@code min(ts_ms, 받은 시각)}, LLD-0140, LLD-0218). Redis 최신 위치와 같은
     * 기준이라, 그보다 먼저 잰 위치는 Redis 쓰기가 실패해 Redis가 뒤처져 있어도 다시 판정하지 않는다. 잰 시각이 없는 위치가
     * 바꾼 행은 null이다.
     */
    @Column(name = "changed_by_order_ms")
    private Long changedByOrderMs;

    private SeniorStayState(Long memberId, Double latitude, Double longitude, LocalDateTime stayStartedAt,
                            String locationType, String locationName,
                            SafeZoneAlertState alertState, LocalDateTime alertUntil) {
        this.memberId = memberId;
        this.latitude = latitude;
        this.longitude = longitude;
        this.stayStartedAt = stayStartedAt;
        this.locationType = locationType;
        this.locationName = locationName;
        this.zoneChangedAt = stayStartedAt;
        this.alertState = alertState;
        this.alertUntil = alertUntil;
    }

    public static SeniorStayState start(Long memberId, Double latitude, Double longitude, LocalDateTime now,
                                        String locationType, String locationName) {
        return new SeniorStayState(memberId, latitude, longitude, now, locationType, locationName, null, null);
    }

    /** 기존 Redis 상태를 옮겨 올 때만 쓴다(LLD-0141 8절). 구역 상태가 바뀐 시각은 모르므로 체류 시작으로 둔다(LLD-0191). */
    public static SeniorStayState imported(Long memberId, Double latitude, Double longitude,
                                           LocalDateTime stayStartedAt, String locationType, String locationName,
                                           SafeZoneAlertState alertState, LocalDateTime alertUntil) {
        return new SeniorStayState(memberId, latitude, longitude, stayStartedAt, locationType, locationName,
                alertState, alertUntil);
    }

    /**
     * 새 체류 지점으로 옮긴다. 안전구역 알림 판정은 {@link #applySafeZoneTransition}이 따로 한다.
     *
     * <p>구역 상태가 바뀐 시각은 안전구역 종류나 이름이 바뀔 때만 지금으로 바꾼다. 안전구역을 하나도 등록하지 않았으면 구역
     * 상태가 바뀌지 않아 시간이 끝없이 늘어나므로 예전처럼 30m 이동마다 새로 센다(LLD-0191).
     */
    public void moveTo(Double latitude, Double longitude, LocalDateTime now, String locationType, String locationName,
                       boolean safeZonesRegistered) {
        if (!safeZonesRegistered || !Objects.equals(this.locationType, locationType)
                || !Objects.equals(this.locationName, locationName)) {
            this.zoneChangedAt = now;
        }
        this.latitude = latitude;
        this.longitude = longitude;
        this.stayStartedAt = now;
        this.locationType = locationType;
        this.locationName = locationName;
        this.pendingExitSince = null;
    }

    /**
     * 안전구역 안 상태에서 밖으로 찍힌 위치를 아직 이탈로 보지 않을지 정한다(LLD-0192). 밖으로 처음 찍힌 시각을 남기고,
     * 그때부터 {@code confirm}이 지나지 않았으면 true다. 이 동안 체류 지점, 안전구역, 알림 묶음은 그대로다.
     * false면 호출자가 {@link #moveTo}로 이탈을 확정한다. {@code confirm}이 0이면 늘 false(즉시 이탈)다.
     */
    public boolean holdExit(LocalDateTime now, Duration confirm) {
        if (pendingExitSince == null) {
            pendingExitSince = now;
        }
        return now.isBefore(pendingExitSince.plus(confirm));
    }

    /** 이탈 확정 전에 다시 안전구역 안으로 찍혔다. 알림 없이 확정 대기만 지운다(LLD-0192). */
    public void cancelExitHold() {
        this.pendingExitSince = null;
    }

    /** 이 위치가 행을 바꾼다. 판정이 행을 쓰는 모든 경로(첫 행, 대기 시작과 유지, 취소, 이동)에서 부른다(LLD-0218). */
    public void markChangedBy(String deviceId, String sessionId, Long seq, Long tsMs, long receivedAtMs) {
        this.changedByDeviceId = deviceId;
        this.changedBySessionId = sessionId;
        this.changedBySeq = seq;
        this.changedByOrderMs = orderAt(tsMs, receivedAtMs);
    }

    /**
     * 이 행을 바꾼 위치와 같은 측정({@code device_id}, {@code session_id}, {@code seq}가 모두 같다)이거나, 그보다 먼저 또는
     * 같은 순간에 잰 위치라 다시 판정하지 않을지(LLD-0218). 같은 측정은 커밋 뒤 Redis 최신 위치 쓰기가 실패해 다시 온
     * 재전송이다. 순서 시각이 같은 다른 측정은 앞뒤를 가릴 수 없다(서버는 {@code seq} 순서에 기대지 않는다, ADR-0041).
     * 판정하면 옛 측정의 재전송으로 이탈을 확정할 수 있으므로 판정하지 않고, 같은 순간의 좌표라 최신 위치 반영은 한다.
     * 식별자나 시각이 없으면 그 비교는 하지 않는다.
     */
    public boolean isChangedAtOrAfter(String deviceId, String sessionId, Long seq, Long tsMs, long receivedAtMs) {
        if (isSameMeasurement(deviceId, sessionId, seq)) {
            return true;
        }
        Long order = orderAt(tsMs, receivedAtMs);
        if (order == null || changedByOrderMs == null) {
            return false;
        }
        return order <= changedByOrderMs;
    }

    /**
     * 이 행을 바꾼 위치보다 먼저 잰 위치인지(LLD-0218). 판정도 최신 위치 반영도 하지 않는다. Redis 최신 위치와 같은 순서
     * 시각으로 비교한다. 원본 시각으로 비교하면 시계가 앞서던 기기가 보정된 뒤 실제로 더 늦게 잰 위치를 먼저 잰 것으로 본다.
     * 같은 순간에 잰 위치는 여기서 거르지 않는다. 생략으로 답하면 회원 우편함이 같은 시각에 기다리던 다른 위치(Redis에
     * 반영되지 않은 위치의 재전송일 수 있다)까지 생략으로 끝낸다(LLD-0144). 시각이 없으면 false다.
     */
    public boolean isChangedAfter(Long tsMs, long receivedAtMs) {
        Long order = orderAt(tsMs, receivedAtMs);
        if (order == null || changedByOrderMs == null) {
            return false;
        }
        return order < changedByOrderMs;
    }

    private boolean isSameMeasurement(String deviceId, String sessionId, Long seq) {
        if (deviceId == null || sessionId == null || seq == null) {
            return false;
        }
        return deviceId.equals(changedByDeviceId) && sessionId.equals(changedBySessionId) && seq.equals(changedBySeq);
    }

    /** 순서 시각. 미래로 잰 시각은 받은 시각으로 자른다({@code LocationIngestService}와 같은 규칙, LLD-0140). */
    private static Long orderAt(Long tsMs, long receivedAtMs) {
        if (tsMs == null) {
            return null;
        }
        return Math.min(tsMs, receivedAtMs);
    }

    /**
     * 안전구역 밖으로 나가거나 돌아왔을 때 보낼 알림을 정하고 묶음 상태를 바꾼다. 규칙은 이전 Redis 표식과 같다(ADR-0039).
     * 이탈은 묶음이 없거나 끝났을 때만 알리고 30분 묶음을 연다. 복귀는 이탈 알림만 보낸 상태면 묶음이 끝났어도 한 번 알리고,
     * 그때부터 다시 30분 묶음을 연다. 귀가 직후 경계에서 위치가 흔들려도 이탈, 복귀를 또 알리지 않는다(LLD-0190).
     */
    public SafeZoneTransition applySafeZoneTransition(String previousType, String currentType, LocalDateTime now,
                                                      Duration window) {
        if (currentType != null) {
            if (previousType != null || alertState != SafeZoneAlertState.EXITED) {
                return SafeZoneTransition.NONE;
            }
            alertState = SafeZoneAlertState.RETURNED;
            alertUntil = now.plus(window);
            return SafeZoneTransition.RETURN_ALERT;
        }
        if (previousType == null || isAlertWindowOpen(now)) {
            return SafeZoneTransition.NONE;
        }
        alertState = SafeZoneAlertState.EXITED;
        alertUntil = now.plus(window);
        return SafeZoneTransition.EXIT_ALERT;
    }

    private boolean isAlertWindowOpen(LocalDateTime now) {
        return alertState != null && alertUntil != null && alertUntil.isAfter(now);
    }
}
