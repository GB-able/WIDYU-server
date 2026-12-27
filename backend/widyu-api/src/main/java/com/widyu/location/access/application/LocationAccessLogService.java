package com.widyu.location.access.application;

import com.widyu.location.access.LocationAccessLog;
import com.widyu.location.access.LocationAccessPath;
import com.widyu.location.access.dto.response.LocationAccessLogResponse;
import com.widyu.location.access.repository.LocationAccessLogRepository;
import com.widyu.member.Member;
import com.widyu.member.repository.MemberRepository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 보호자의 위치 열람을 기록한다(LLD-0056 5절, ADR-0036 결정 3).
 *
 * <p>어르신에게 알리지 않는다(LLD-0219). 열람마다 보내던 즉시 통보(L01, LLD-0130)와 미통보 기록을 묶어 보내던
 * 요약(L02)을 모두 없앴다. 기록은 어르신의 열람 기록 조회와 관리자 내보내기에 그대로 쓰이고 {@code notified_at}은
 * 비어 있다.
 *
 * <p>기록은 {@code REQUIRES_NEW}로 쓴다. 위치 조회 트랜잭션이 뒤에서 무슨 일을 하든
 * 「봤다」는 사실은 남아야 하고, 반대로 기록이 깨져도 조회는 성공해야 한다. 후자는
 * 호출부가 {@code try/catch}로 지킨다 — 프록시가 커밋 시점에 던지는 예외는 이 메서드
 * 안에서 잡을 수 없기 때문이다.
 *
 * <p>로그에는 회원 식별자와 경로만 남긴다. 좌표·이름·전화번호는 남기지 않는다(LLD-0029).
 */
@Service
@RequiredArgsConstructor
public class LocationAccessLogService {

    private static final int DEFAULT_RANGE_DAYS = 30;

    private final LocationAccessLogRepository locationAccessLogRepository;
    private final MemberRepository memberRepository;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(Long viewerMemberId, Long seniorMemberId, LocationAccessPath path) {
        if (viewerMemberId == null || seniorMemberId == null) {
            return;
        }
        // 본인이 자기 위치를 보는 것은 「타인의 위치 조회」가 아니다(ADR-0036 결정 3).
        if (viewerMemberId.equals(seniorMemberId)) {
            return;
        }

        // 어르신 탈퇴는 회원 행을 쓰기 잠금한 채 열람 기록을 지운다. 탈퇴 전에 시작한 조회가 탈퇴 뒤에 기록을 다시
        // 남기지 않도록 공유 잠금으로 줄 세우고, 탈퇴가 먼저 커밋했으면 기록을 남기지 않는다(LLD-0186).
        // 탈퇴 시각으로 가른다. 관리자가 정지만 한 어르신은 가족 연결이 남아 보호자가 볼 수 있으므로 기록해야 한다.
        boolean seniorWithdrawn = memberRepository.findByIdForShare(seniorMemberId)
                .map(senior -> senior.getWithdrawnAt() != null)
                .orElse(true);
        if (seniorWithdrawn) {
            return;
        }

        locationAccessLogRepository.save(
                LocationAccessLog.of(viewerMemberId, seniorMemberId, path, LocalDateTime.now()));
    }

    /** 기간을 주지 않으면 최근 30일이다(LLD-0056 3절). */
    @Transactional(readOnly = true)
    public Page<LocationAccessLogResponse> myLogs(
            Long seniorMemberId, LocalDateTime from, LocalDateTime to, int page, int size) {
        LocalDateTime end = to;
        if (end == null) {
            end = LocalDateTime.now();
        }
        LocalDateTime start = from;
        if (start == null) {
            start = end.minusDays(DEFAULT_RANGE_DAYS);
        }

        PageRequest pageRequest = PageRequest.of(page, size, Sort.by("accessedAt").descending());
        Page<LocationAccessLog> logs = locationAccessLogRepository
                .findBySeniorMemberIdAndAccessedAtBetween(seniorMemberId, start, end, pageRequest);

        Map<Long, String> names = viewerNames(logs.getContent());
        return logs.map(accessLog ->
                LocationAccessLogResponse.of(accessLog, names.get(accessLog.getViewerMemberId())));
    }

    /** 한 페이지의 보호자 이름을 한 번에 읽는다. 행마다 조회하면 N+1이 된다. */
    private Map<Long, String> viewerNames(List<LocationAccessLog> logs) {
        List<Long> viewerIds = logs.stream()
                .map(LocationAccessLog::getViewerMemberId)
                .distinct()
                .toList();
        if (viewerIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> names = new HashMap<>();
        for (Member viewer : memberRepository.findAllById(viewerIds)) {
            names.put(viewer.getId(), viewer.getName());
        }
        return names;
    }
}
