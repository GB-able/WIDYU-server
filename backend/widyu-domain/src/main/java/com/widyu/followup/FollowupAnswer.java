package com.widyu.followup;

import com.widyu.global.entity.BaseTimeEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name = "followup_answer", uniqueConstraints =
        @UniqueConstraint(name = "uk_followup_answer_card", columnNames = "card_id"))
public class FollowupAnswer extends BaseTimeEntity {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "card_id", nullable = false)
    private FollowupCard card;

    @Column(name = "question_set_version", nullable = false, length = 32)
    private String questionSetVersion;

    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "q1", length = 32)
    private FollowupQ1 q1;

    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "q2", length = 32)
    private FollowupQ2 q2;

    /** 옛 판본(HR_V1, FALL_V1)의 3번 「기억나는 상황」. HR_V2 답은 아래 두 칸에만 둔다. */
    @Column(name = "q3", length = 128)
    private String q3;

    /** HR_V2 3번 「그때 무엇을 하고 계셨나요?」 */
    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "q3_activity", length = 32)
    private FollowupQ3Activity q3Activity;

    /** HR_V2 4번 「기억나는 일이 있나요?」. 고른 순서대로 쉼표로 잇는다 */
    @Column(name = "q4", length = 128)
    private String q4;

    @Column(name = "device_submitted_at_ms", nullable = false)
    private long deviceSubmittedAtMs;

    @Column(name = "server_received_at_ms", nullable = false)
    private long serverReceivedAtMs;

    public static FollowupAnswer of(FollowupCard card, FollowupQ1 q1, FollowupQ2 q2, String q3,
            FollowupQ3Activity q3Activity, String q4, long deviceSubmittedAtMs, long serverReceivedAtMs) {
        FollowupAnswer answer = new FollowupAnswer();
        answer.card = card;
        answer.questionSetVersion = card.getQuestionSetVersion();
        answer.q1 = q1;
        answer.q2 = q2;
        answer.q3 = q3;
        answer.q3Activity = q3Activity;
        answer.q4 = q4;
        answer.deviceSubmittedAtMs = deviceSubmittedAtMs;
        answer.serverReceivedAtMs = serverReceivedAtMs;
        return answer;
    }
}
