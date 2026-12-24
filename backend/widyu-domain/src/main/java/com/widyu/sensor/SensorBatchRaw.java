package com.widyu.sensor;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 아직 S3에 올리지 않은 묶음의 원문 바이트(LLD-0228). 인덱스 행과 한 트랜잭션으로 생기고 올린 뒤 지운다.
 * 행은 {@code SensorRawRepository}가 JDBC로 쓴다.
 */
@Entity
@Getter
@Table(name = "sensor_batch_raw")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SensorBatchRaw {

    @Id
    @Column(name = "sensor_batch_id")
    private Long sensorBatchId;

    @Column(name = "payload", nullable = false, columnDefinition = "MEDIUMBLOB")
    private byte[] payload;
}
