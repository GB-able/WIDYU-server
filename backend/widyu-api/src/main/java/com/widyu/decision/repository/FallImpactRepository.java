package com.widyu.decision.repository;

import com.widyu.decision.FallImpact;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public interface FallImpactRepository extends JpaRepository<FallImpact, Long> {

    /**
     * 충격 초 범위 {@code [lo, hi]}와 겹치는 같은 회원의 사건, 이른 것부터(LLD-0221 5.2). 상태는 보지 않는다.
     *
     * <p>행을 쓰기 잠금으로 읽는다. 잠금 없이 읽으면 그 사이 폴링이 {@code CALLED}로 바꾼 행을, 합치기의 엔티티 UPDATE가
     * 읽어 둔 {@code PENDING}으로 되돌려 같은 사건을 두 번 부른다. 호출자는 READ COMMITTED 트랜잭션이라 빈자리 잠금이
     * 없고, 회원 행 잠금 뒤에만 불러 잠금 순서가 한 방향이다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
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

    /**
     * 대기 사건을 부르기로 잡는다. 이미 다른 상태면 0건이라 두 번 부르지 않는다. 폴링이 읽은 뒤 더 센 충격이 합쳐져 가장 센
     * 초, 그 크기, 첫 초가 바뀌었어도 0건이다. 옛 창으로 부르지 않고 다음 폴링이 새 값으로 다시 본다.
     */
    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("""
            UPDATE FallImpact f
               SET f.status = com.widyu.decision.FallImpact.Status.CALLED,
                   f.calledAtMs = :calledAtMs, f.postReady = :postReady, f.updatedAt = :now
             WHERE f.id = :id
               AND f.status = com.widyu.decision.FallImpact.Status.PENDING
               AND f.peakMs = :#{#read.peakMs}
               AND f.peakMg = :#{#read.peakMg}
               AND f.firstOverMs = :#{#read.firstOverMs}
            """)
    int markCalled(@Param("id") Long id, @Param("read") FallImpact read, @Param("calledAtMs") long calledAtMs,
                   @Param("postReady") boolean postReady, @Param("now") LocalDateTime now);

    /** 대기 사건을 늦음으로 둔다. 폴링이 읽은 뒤 가장 센 초가 바뀌었으면 0건이고 다음 폴링이 다시 본다. */
    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("""
            UPDATE FallImpact f
               SET f.status = com.widyu.decision.FallImpact.Status.LATE, f.updatedAt = :now
             WHERE f.id = :id
               AND f.status = com.widyu.decision.FallImpact.Status.PENDING
               AND f.peakMs = :peakMs
            """)
    int markLate(@Param("id") Long id, @Param("peakMs") long peakMs, @Param("now") LocalDateTime now);
}
