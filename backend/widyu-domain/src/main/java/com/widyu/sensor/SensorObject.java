package com.widyu.sensor;

import com.widyu.global.entity.BaseTimeEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 여러 묶음의 원문을 이어 붙인 S3 객체 하나(LLD-0228). 한 객체에는 같은 회원, 스트림, 회차의 묶음만 들어간다.
 * 이 행이 객체의 유일한 목록이라 S3에 올리기 전에 커밋하고, 지울 때는 객체를 먼저 지운다.
 * 행은 {@code SensorRawRepository}가 JDBC로 쓴다.
 */
@Entity
@Getter
@Table(
    name = "sensor_object",
    indexes = {
        @Index(name = "idx_sensor_object_member", columnList = "member_id"),
        @Index(name = "idx_sensor_object_uploaded", columnList = "uploaded_at_ms")
    }
)
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SensorObject extends BaseTimeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "sensor_object_id")
    private Long id;

    @Column(name = "member_id", nullable = false)
    private Long memberId;

    @Column(name = "object_key", nullable = false, length = 255)
    private String objectKey;

    /** S3에 다 올린 시각. null이면 아직 올리는 중이고 원문은 {@link SensorBatchRaw}에 있다. */
    @Column(name = "uploaded_at_ms")
    private Long uploadedAtMs;
}
