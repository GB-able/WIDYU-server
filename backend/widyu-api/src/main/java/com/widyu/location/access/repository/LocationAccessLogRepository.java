package com.widyu.location.access.repository;

import com.widyu.location.access.LocationAccessLog;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

/**
 * 추가 전용 테이블이라 조회만 정의한다(LLD-0056 4절).
 * 예외는 어르신 탈퇴 때의 삭제 하나다(LLD-0186).
 */
@Repository
public interface LocationAccessLogRepository extends JpaRepository<LocationAccessLog, Long> {

    Page<LocationAccessLog> findBySeniorMemberIdAndAccessedAtBetween(
            Long seniorMemberId, LocalDateTime from, LocalDateTime to, Pageable pageable);

    /** 관리자 내보내기(LLD-0132). 기간 안의 행 전체를 시간순으로 읽는다. 인덱스 {@code (senior_member_id, accessed_at)}. */
    List<LocationAccessLog> findBySeniorMemberIdAndAccessedAtBetweenOrderByAccessedAtAscIdAsc(
            Long seniorMemberId, LocalDateTime from, LocalDateTime to);

    /**
     * 어르신 탈퇴 때 그 어르신의 열람 기록을 바로 지운다(LLD-0186, ADR-0043 결정 8).
     * 컨텍스트를 비우지 않는다. 같은 트랜잭션의 아직 flush하지 않은 탈퇴 처리 변경이 버려진다.
     */
    @Modifying
    @Query("delete from LocationAccessLog l where l.seniorMemberId = :seniorMemberId")
    int deleteBySeniorMemberId(@Param("seniorMemberId") Long seniorMemberId);
}
