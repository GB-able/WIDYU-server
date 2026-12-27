package com.widyu.heart.repository;

import com.widyu.heart.HeartRateEmergency;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface HeartRateEmergencyRepository extends JpaRepository<HeartRateEmergency, Long> {

    List<HeartRateEmergency> findByMemberIdOrderByMeasuredAtDesc(Long memberId);

    Optional<HeartRateEmergency> findFirstByMemberIdAndMeasuredAtAfterOrderByMeasuredAtAsc(Long memberId, LocalDateTime since);

    boolean existsByMemberIdAndMeasuredAtAfter(Long memberId, LocalDateTime since);

    boolean existsByMemberIdAndMeasuredAt(Long memberId, LocalDateTime measuredAt);

    Optional<HeartRateEmergency> findByMemberIdAndMeasuredAt(Long memberId, LocalDateTime measuredAt);

    /** 구간 {@code [from, to)} 안에 위급이 있는지. 위급상황의 첫 감지인지 가릴 때 쓴다(#1287). */
    boolean existsByMemberIdAndMeasuredAtGreaterThanEqualAndMeasuredAtLessThan(
            Long memberId, LocalDateTime from, LocalDateTime to);

    long countByMemberId(Long memberId);
    long countByMeasuredAtAfter(LocalDateTime measuredAt);
}
