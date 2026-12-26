package com.widyu.sensor.repository;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** 임시 보관 원문({@code sensor_batch_raw})과 묶음 객체({@code sensor_object})의 SQL(LLD-0228). */
@Repository
@RequiredArgsConstructor
public class SensorRawRepository {

    private final NamedParameterJdbcTemplate jdbc;

    /** 묶음의 원문이 든 객체와 그 안의 시작 위치. */
    public record RawLocation(String objectKey, int offset) {}

    /** 아직 임시 보관 중인 묶음의 원문. 없는 묶음은 결과에 없다. */
    public Map<Long, byte[]> findStagedPayloads(Collection<Long> sensorBatchIds) {
        Map<Long, byte[]> payloads = new HashMap<>();
        if (sensorBatchIds.isEmpty()) {
            return payloads;
        }
        RowCallbackHandler collect = rs -> payloads.put(rs.getLong(1), rs.getBytes(2));
        jdbc.query("SELECT sensor_batch_id, payload FROM sensor_batch_raw WHERE sensor_batch_id IN (:ids)",
                Map.of("ids", sensorBatchIds), collect);
        return payloads;
    }

    /** 묶음 객체 안의 위치. 객체에 배정되지 않은 묶음은 결과에 없다. */
    public Map<Long, RawLocation> findLocations(Collection<Long> sensorBatchIds) {
        Map<Long, RawLocation> locations = new HashMap<>();
        if (sensorBatchIds.isEmpty()) {
            return locations;
        }
        RowCallbackHandler collect =
                rs -> locations.put(rs.getLong(1), new RawLocation(rs.getString(2), rs.getInt(3)));
        jdbc.query("SELECT b.sensor_batch_id, o.object_key, b.object_offset FROM sensor_batch b"
                        + " JOIN sensor_object o ON o.sensor_object_id = b.sensor_object_id"
                        + " WHERE b.sensor_batch_id IN (:ids)",
                Map.of("ids", sensorBatchIds), collect);
        return locations;
    }
}
