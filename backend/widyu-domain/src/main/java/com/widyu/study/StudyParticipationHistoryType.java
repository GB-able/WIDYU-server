package com.widyu.study;

/** 참여 기록의 불변 변경 이력 종류. */
public enum StudyParticipationHistoryType {
    REGISTERED,
    RETENTION_CHANGED,
    WITHDRAWN,
    DELETION_PROCESSED,
    /** 참여 종료일을 넣거나 고쳤다(LLD-0226). */
    ENDED
}
