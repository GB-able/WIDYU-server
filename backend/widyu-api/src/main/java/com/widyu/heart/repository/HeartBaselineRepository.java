package com.widyu.heart.repository;

import com.widyu.heart.HeartBaseline;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.stereotype.Repository;

@Repository
public interface HeartBaselineRepository extends JpaRepository<HeartBaseline, Long> {

    /** 회원의 낮, 밤 기준(최대 2행). UK {@code (member_id, period)}를 탄다. */
    List<HeartBaseline> findByMemberId(Long memberId);

    Optional<HeartBaseline> findByMemberIdAndPeriod(Long memberId, HeartBaseline.Period period);

    /**
     * 행이 요청에 실어 보낸 값 그대로일 때만 새 값으로 바꾼다(LLD-0208 5절). 그 사이 다른 요청이 더 새 값을 썼으면 0건이고,
     * 늦게 도착한 옛 응답이 새 기준을 덮지 않는다.
     */
    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("""
            update HeartBaseline b
               set b.usualBpm = :usualBpm, b.spreadBpm = :spreadBpm, b.establishedOn = :establishedOn,
                   b.updatedAt = :now
             where b.memberId = :memberId and b.period = :period
               and b.usualBpm = :sentUsualBpm and b.spreadBpm = :sentSpreadBpm
               and ((:sentEstablishedOn is null and b.establishedOn is null) or b.establishedOn = :sentEstablishedOn)
            """)
    int updateIfUnchanged(
            @Param("memberId") Long memberId, @Param("period") HeartBaseline.Period period,
            @Param("sentUsualBpm") double sentUsualBpm, @Param("sentSpreadBpm") double sentSpreadBpm,
            @Param("sentEstablishedOn") LocalDate sentEstablishedOn,
            @Param("usualBpm") double usualBpm, @Param("spreadBpm") double spreadBpm,
            @Param("establishedOn") LocalDate establishedOn, @Param("now") LocalDateTime now);
}
