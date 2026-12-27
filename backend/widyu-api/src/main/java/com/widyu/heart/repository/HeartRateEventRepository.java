package com.widyu.heart.repository;

import com.widyu.heart.HeartRateEvent;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface HeartRateEventRepository extends JpaRepository<HeartRateEvent, Long> {

    boolean existsByMemberIdAndMeasuredAt(Long memberId, LocalDateTime measuredAt);

    List<HeartRateEvent> findByMemberIdAndMeasuredAtAfterOrderByMeasuredAtAsc(Long memberId, LocalDateTime since);

    List<HeartRateEvent> findTop5ByMemberIdOrderByMeasuredAtDesc(Long memberId);

    List<HeartRateEvent> findByMemberIdAndMeasuredAtBetweenOrderByMeasuredAtAsc(
            Long memberId, LocalDateTime start, LocalDateTime end);

    Optional<HeartRateEvent> findFirstByMemberIdOrderByMeasuredAtDesc(Long memberId);

    /** 기준 시각과 같거나 이전에 잰 가장 늦은 샘플. (member_id, measured_at) UK를 거꾸로 한 건만 읽는다(LLD-0198). */
    Optional<HeartRateEvent> findFirstByMemberIdAndMeasuredAtLessThanEqualOrderByMeasuredAtDesc(
            Long memberId, LocalDateTime cutoff);

    @Query("SELECT MAX(h.heartRate) FROM HeartRateEvent h WHERE h.member.id = :memberId AND h.measuredAt > :since")
    Optional<Integer> findMaxHeartRateByMemberIdSince(@Param("memberId") Long memberId, @Param("since") LocalDateTime since);

    @Query("SELECT MIN(h.heartRate) FROM HeartRateEvent h WHERE h.member.id = :memberId AND h.measuredAt > :since")
    Optional<Integer> findMinHeartRateByMemberIdSince(@Param("memberId") Long memberId, @Param("since") LocalDateTime since);
}
