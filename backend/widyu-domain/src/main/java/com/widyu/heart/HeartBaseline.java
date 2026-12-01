package com.widyu.heart;

import com.widyu.global.entity.BaseTimeEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.LocalDate;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * 회원 한 명의 낮 또는 밤 평소 심박 기준(LLD-0208, ADR-0042 결정 1).
 *
 * <p>값은 AI가 계산해 응답으로 돌려준 것이고 서버는 저장해 다음 요청에 다시 싣는다. AI가 재시작해도 기준이 남게 하려는
 * 저장소다. 멱등 키는 {@code (member_id, period)}이고 새 값이 오면 덮어쓴다. 값은 건강정보라 로그에 남기지 않는다.
 */
@Entity
@Getter
@Table(
    name = "heart_baseline",
    uniqueConstraints = @UniqueConstraint(
            name = "uk_heart_baseline_member_period", columnNames = {"member_id", "period"})
)
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class HeartBaseline extends BaseTimeEntity {

    /** 낮과 밤의 경계는 AI가 정한다. 서버는 AI가 붙인 구간 이름 그대로 저장한다. */
    public enum Period { DAY, NIGHT }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "heart_baseline_id")
    private Long id;

    @Column(name = "member_id", nullable = false)
    private Long memberId;

    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "period", nullable = false, length = 8)
    private Period period;

    /** 평소 값(bpm). */
    @Column(name = "usual_bpm", nullable = false)
    private Double usualBpm;

    /** 변동 폭(bpm). */
    @Column(name = "spread_bpm", nullable = false)
    private Double spreadBpm;

    /** 기준이 선 날짜. 아직 서지 않았으면 null이고 AI는 고정 기준만 쓴다(노션 4-3). */
    @Column(name = "established_on")
    private LocalDate establishedOn;

    public static HeartBaseline of(
            Long memberId, Period period, double usualBpm, double spreadBpm, LocalDate establishedOn) {
        HeartBaseline baseline = new HeartBaseline();
        baseline.memberId = memberId;
        baseline.period = period;
        baseline.update(usualBpm, spreadBpm, establishedOn);
        return baseline;
    }

    public void update(double usualBpm, double spreadBpm, LocalDate establishedOn) {
        this.usualBpm = usualBpm;
        this.spreadBpm = spreadBpm;
        this.establishedOn = establishedOn;
    }
}
