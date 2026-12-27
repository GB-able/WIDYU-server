package com.widyu.incident.repository;

import com.widyu.incident.GuardianResponseType;

/**
 * 보호자 대응 내보내기의 한 줄(LLD-0131 3.4.4). 대응 한 행에 그 알림의 외부 식별자와 어르신 회원 ID를 붙인 값이다.
 * 보호자는 회원 ID만 싣는다.
 */
public record IncidentGuardianResponseRow(
        String incidentRef, Long memberId, Long guardianMemberId, GuardianResponseType responseType,
        Long respondedAtMs) {
}
