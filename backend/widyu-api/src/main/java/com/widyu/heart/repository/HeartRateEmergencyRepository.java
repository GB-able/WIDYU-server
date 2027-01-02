package com.widyu.heart.repository;

import com.widyu.heart.HeartRateEmergency;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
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

    /**
     * 사건 열기 대기인 위급에 처리 시각을 채운다(LLD-0242 5.1). 1이면 이 호출이 처리권을 얻었고, 0이면 이미 처리된 위급이다.
     * 사건 열기와 같은 트랜잭션에서 불러 사건과 함께 커밋되거나 함께 롤백되게 한다.
     */
    @Modifying
    @Query("update HeartRateEmergency e set e.incidentProcessedAt = :now "
            + "where e.member.id = :memberId and e.measuredAt = :measuredAt and e.incidentProcessedAt is null")
    int markIncidentProcessed(@Param("memberId") Long memberId,
                              @Param("measuredAt") LocalDateTime measuredAt,
                              @Param("now") LocalDateTime now);

    /**
     * 비어 있는 주소만 채운다(#1287). 엔티티를 다시 저장하면 읽은 뒤 다른 트랜잭션이 채운 사건 처리 시각을
     * 읽어 둔 값(NULL)으로 덮을 수 있어 주소 칸만 바꾼다(LLD-0242).
     */
    @Transactional
    @Modifying
    @Query("update HeartRateEmergency e set e.location = :location where e.id = :id and e.location is null")
    int assignLocationIfEmpty(@Param("id") Long id, @Param("location") String location);

    /** 사건을 열지 않고 처리 시각만 채운다(오래된 위급의 만료, LLD-0242 5.2). */
    @Transactional
    @Modifying
    @Query("update HeartRateEmergency e set e.incidentProcessedAt = :now "
            + "where e.id = :id and e.incidentProcessedAt is null")
    int markIncidentExpired(@Param("id") Long id, @Param("now") LocalDateTime now);

    /** 저장 시각이 {@code createdBefore}보다 앞선 사건 열기 대기 위급. id 키셋으로 나눠 읽는다(LLD-0242 5.2). */
    @Query("select e.id as id, e.member.id as memberId, e.measuredAt as measuredAt from HeartRateEmergency e "
            + "where e.incidentProcessedAt is null and e.createdAt < :createdBefore and e.id > :afterId "
            + "order by e.id")
    List<PendingIncident> findPendingIncidents(@Param("createdBefore") LocalDateTime createdBefore,
                                               @Param("afterId") Long afterId,
                                               Pageable pageable);

    /** 가장 오래된 사건 열기 대기 위급의 저장 시각. 없으면 null이다(처리 대기 지연 지표, LLD-0242 6절). */
    @Query("select min(e.createdAt) from HeartRateEmergency e where e.incidentProcessedAt is null")
    LocalDateTime findOldestPendingCreatedAt();

    interface PendingIncident {
        Long getId();

        Long getMemberId();

        LocalDateTime getMeasuredAt();
    }
}
