package com.widyu.heart;

import com.widyu.global.entity.BaseTimeEntity;
import com.widyu.member.Member;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.LocalDateTime;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Getter
@Table(
    name = "heart_rate_emergency",
    uniqueConstraints = @UniqueConstraint(
        name = "uk_heart_emergency_member_time",
        columnNames = {"member_id", "measured_at"}
    ),
    indexes = @Index(name = "idx_heart_emergency_pending", columnList = "incident_processed_at, created_at")
)
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class HeartRateEmergency extends BaseTimeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "heart_rate_emergency_id")
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "member_id", nullable = false)
    private Member member;

    @Column(name = "heart_rate", nullable = false)
    private Integer heartRate;

    @Column(name = "measured_at", nullable = false)
    private LocalDateTime measuredAt;

    @Column(name = "location", length = 500)
    private String location;

    /**
     * 사건을 열었거나 기존 사건에 붙였거나 만료로 처리한 시각(LLD-0242). NULL이면 사건 열기 대기다.
     * 위급 기록과 같은 트랜잭션에 저장되므로 이 열이 사건 열기의 Outbox 역할을 한다. 조건부 UPDATE로만 채운다.
     */
    @Column(name = "incident_processed_at")
    private LocalDateTime incidentProcessedAt;

    @Builder(access = AccessLevel.PRIVATE)
    private HeartRateEmergency(Member member, Integer heartRate, LocalDateTime measuredAt, String location) {
        this.member = member;
        this.heartRate = heartRate;
        this.measuredAt = measuredAt;
        this.location = location;
    }

    public static HeartRateEmergency of(Member member, Integer heartRate, LocalDateTime measuredAt, String location) {
        return HeartRateEmergency.builder()
                .member(member)
                .heartRate(heartRate)
                .measuredAt(measuredAt)
                .location(location)
                .build();
    }

    /** 사건을 이미 연 경로가 저장할 때 처리 시각을 함께 채워 복구 대상에서 뺀다(LLD-0242). 이미 있으면 바꾸지 않는다. */
    public void markIncidentProcessed(LocalDateTime processedAt) {
        if (this.incidentProcessedAt != null) {
            return;
        }
        this.incidentProcessedAt = processedAt;
    }

    /** 위급 당시 주소를 나중에 채운다(#1287). 이미 있는 주소는 바꾸지 않는다. */
    public void assignLocation(String location) {
        if (this.location != null) {
            return;
        }
        this.location = location;
    }
}
