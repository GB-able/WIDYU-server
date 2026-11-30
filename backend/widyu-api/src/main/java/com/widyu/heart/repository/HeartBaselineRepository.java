package com.widyu.heart.repository;

import com.widyu.heart.HeartBaseline;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface HeartBaselineRepository extends JpaRepository<HeartBaseline, Long> {

    /** 회원의 낮, 밤 기준(최대 2행). UK {@code (member_id, period)}를 탄다. */
    List<HeartBaseline> findByMemberId(Long memberId);

    Optional<HeartBaseline> findByMemberIdAndPeriod(Long memberId, HeartBaseline.Period period);
}
