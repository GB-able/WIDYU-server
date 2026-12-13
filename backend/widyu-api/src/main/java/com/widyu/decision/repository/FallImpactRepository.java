package com.widyu.decision.repository;

import com.widyu.decision.FallImpact;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public interface FallImpactRepository extends JpaRepository<FallImpact, Long> {

    /** 충격 초 범위 {@code [lo, hi]}와 겹치는 같은 회원의 사건, 이른 것부터(LLD-0221 5.2). 상태는 보지 않는다. */
    @Query("""
            SELECT f FROM FallImpact f
             WHERE f.memberId = :memberId
               AND f.firstOverMs <= :hi
               AND f.lastOverMs >= :lo
             ORDER BY f.firstOverMs ASC, f.id ASC
            """)
    List<FallImpact> findOverlapping(@Param("memberId") Long memberId, @Param("lo") long lo, @Param("hi") long hi);

    /** 폴링 대상: 가장 센 초가 기준 시각 이하인 대기 사건(LLD-0221 5.3). */
    List<FallImpact> findByStatusAndPeakMsLessThanEqualOrderByPeakMsAsc(FallImpact.Status status, long peakMs);

    /** 대기 사건을 부르기로 잡는다. 이미 다른 상태면 0건이라 두 번 부르지 않는다. */
    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("""
            UPDATE FallImpact f
               SET f.status = com.widyu.decision.FallImpact.Status.CALLED,
                   f.calledAtMs = :calledAtMs, f.postReady = :postReady, f.updatedAt = :now
             WHERE f.id = :id
               AND f.status = com.widyu.decision.FallImpact.Status.PENDING
            """)
    int markCalled(@Param("id") Long id, @Param("calledAtMs") long calledAtMs, @Param("postReady") boolean postReady,
                   @Param("now") LocalDateTime now);

    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("""
            UPDATE FallImpact f
               SET f.status = com.widyu.decision.FallImpact.Status.LATE, f.updatedAt = :now
             WHERE f.id = :id
               AND f.status = com.widyu.decision.FallImpact.Status.PENDING
            """)
    int markLate(@Param("id") Long id, @Param("now") LocalDateTime now);
}
