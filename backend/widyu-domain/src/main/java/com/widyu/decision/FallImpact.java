package com.widyu.decision;

import com.widyu.global.entity.BaseTimeEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * 서버가 워치 가속에서 찾은 충격 한 사건(LLD-0221 4.1). 판정 서버와 같게 1초 칸 최대 크기가 문턱 이상인 초를 충격 초로 보고,
 * 충격 초 사이가 60초 이하면 한 사건으로 묶는다. 한 사건에 넘어짐 판정을 한 번만 부르고, 판정을 기다리는 동안 서버가
 * 재시작돼도 이 행이 남는다. 시각은 모두 1초 칸의 시작(epoch ms)이다. 판정 결과는 {@code decision_record}에 둔다.
 */
@Entity
@Getter
@Table(
    name = "fall_impact",
    indexes = {
        @Index(name = "idx_fall_impact_member_time", columnList = "member_id, first_over_ms"),
        @Index(name = "idx_fall_impact_status_peak", columnList = "status, peak_ms")
    }
)
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class FallImpact extends BaseTimeEntity {

    /** {@code PENDING} 부르기 전, {@code CALLED} 부르기로 잡음(다시 부르지 않음), {@code LATE} 늦게 알게 돼 부르지 않음. */
    public enum Status { PENDING, CALLED, LATE }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "fall_impact_id")
    private Long id;

    @Column(name = "member_id", nullable = false)
    private Long memberId;

    /** 이 사건을 처음 연 묶음. 판정 기록의 {@code trigger_batch_id}이자 요청 {@code run_id}, {@code wear_state}의 출처다. */
    @Column(name = "trigger_batch_id", nullable = false, length = 26)
    private String triggerBatchId;

    @Column(name = "first_over_ms", nullable = false)
    private Long firstOverMs;

    @Column(name = "last_over_ms", nullable = false)
    private Long lastOverMs;

    /** 1초 칸 최대 크기가 가장 큰 칸. 같으면 이른 칸이다. */
    @Column(name = "peak_ms", nullable = false)
    private Long peakMs;

    @Column(name = "peak_mg", nullable = false)
    private Integer peakMg;

    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "status", nullable = false, length = 16)
    private Status status;

    @Column(name = "called_at_ms")
    private Long calledAtMs;

    /** 부를 때 충격 뒤 10초 가속이 저장돼 있었는지. {@code CALLED}일 때만 채운다. */
    @Column(name = "post_ready")
    private Boolean postReady;

    public static FallImpact open(Long memberId, String triggerBatchId, long firstOverMs, long lastOverMs,
                                  long peakMs, int peakMg, Status status) {
        FallImpact impact = new FallImpact();
        impact.memberId = memberId;
        impact.triggerBatchId = triggerBatchId;
        impact.firstOverMs = firstOverMs;
        impact.lastOverMs = lastOverMs;
        impact.peakMs = peakMs;
        impact.peakMg = peakMg;
        impact.status = status;
        return impact;
    }

    /**
     * 같은 사건의 충격 초를 넓힌다. 부르기 전이면 더 센 칸으로, 크기가 같으면 더 이른 칸으로 가장 센 초를 옮긴다(도착 순서와
     * 무관하게 같은 초가 뽑힌다). 이미 부른 사건은 판정 기록의 가장 센 초와
     * 어긋나지 않게 두고 범위만 넓힌다(뒤 충격이 새 사건을 열지 않게). 상태는 바꾸지 않는다.
     */
    public void merge(long firstOverMs, long lastOverMs, long peakMs, int peakMg) {
        this.firstOverMs = Math.min(this.firstOverMs, firstOverMs);
        this.lastOverMs = Math.max(this.lastOverMs, lastOverMs);
        boolean stronger = peakMg > this.peakMg || (peakMg == this.peakMg && peakMs < this.peakMs);
        if (status == Status.PENDING && stronger) {
            this.peakMs = peakMs;
            this.peakMg = peakMg;
        }
    }
}
