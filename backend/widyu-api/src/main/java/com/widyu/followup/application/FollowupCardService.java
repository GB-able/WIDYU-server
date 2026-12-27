package com.widyu.followup.application;

import com.widyu.fcm.NotificationType;
import com.widyu.fcm.application.FcmService;
import com.widyu.fcm.dto.FcmSendDto;
import com.widyu.fcm.dto.NotificationCopy;
import com.widyu.followup.FollowupAnswer;
import com.widyu.followup.FollowupCard;
import com.widyu.followup.FollowupCardState;
import com.widyu.followup.FollowupQ3;
import com.widyu.followup.FollowupQ3Activity;
import com.widyu.followup.FollowupQ4;
import com.widyu.followup.dto.request.FollowupAnswerRequest;
import com.widyu.followup.dto.response.CurrentFollowupResponse;
import com.widyu.followup.dto.response.FollowupSubmissionResponse;
import com.widyu.followup.repository.FollowupAnswerRepository;
import com.widyu.followup.repository.FollowupCardRepository;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.properties.SensorProperties;
import com.widyu.incident.Incident;
import com.widyu.incident.IncidentKind;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.repository.MemberRepository;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class FollowupCardService {
    private final FollowupCardRepository cardRepository;
    private final FollowupAnswerRepository answerRepository;
    private final MemberRepository memberRepository;
    private final SensorProperties sensorProperties;
    private final FollowupRewardService rewardService;
    private final FcmService fcmService;

    @Transactional
    public void issueIfEnabled(Incident incident) {
        if (!enabled()) {
            return;
        }
        if (cardRepository.existsByIncidentRef(incident.getIncidentRef())) {
            return;
        }
        if (incident.getKind() != IncidentKind.HR_ANOMALY
                && incident.getKind() != IncidentKind.FALL_SUSPECTED) {
            return;
        }
        String version = "HR_V2";
        if (incident.getKind() == IncidentKind.FALL_SUSPECTED) {
            version = "FALL_V1";
        }
        FollowupCard card = cardRepository.save(FollowupCard.issue(incident.getIncidentRef(),
                incident.getMemberId(), version, incident.getOpenedAtMs(), System.currentTimeMillis()));
        notifyIssued(card);
    }

    /**
     * 카드가 생기면 어르신에게 푸시+센터로 알린다(위듀 정책서 3절, LLD-0180). 보상이 꺼져 있으면 포인트를 약속하지
     * 않는다. 기한이 지난 카드를 열라는 푸시가 늦게 닿지 않도록 푸시 만료를 카드 기한에 맞춘다.
     */
    private void notifyIssued(FollowupCard card) {
        NotificationType type = NotificationType.FOLLOWUP_SURVEY_REQUESTED;
        NotificationCopy copy = NotificationCopy.of(type, "F01-NOREWARD", Map.of());
        if (sensorProperties.followup().rewardEnabled()) {
            copy = NotificationCopy.of(type, "F01",
                    Map.of("포인트", String.valueOf(FollowupRewardService.REWARD_POINTS)));
        }
        LocalDateTime expiresAt = LocalDateTime.ofInstant(
                Instant.ofEpochMilli(card.getExpiresAtMs()), ZoneId.systemDefault());
        fcmService.sendMessageToUser(card.getSeniorId(), FcmSendDto.builder()
                .title(copy.title()).content(copy.body())
                .fcmCategory(type.fcmCategory()).notificationType(type)
                .eventId("F01:" + card.getId()).entityId(String.valueOf(card.getId()))
                .pushExpiresAt(expiresAt).build());
    }

    @Transactional
    public CurrentFollowupResponse current(Long seniorId, String visitKey) {
        requireEnabled();
        requireSenior(seniorId, true);
        String normalizedVisitKey = normalizeVisitKey(visitKey);
        long nowMs = System.currentTimeMillis();
        FollowupCard assigned = cardRepository.findBySeniorIdAndVisitKey(seniorId, normalizedVisitKey).orElse(null);
        if (assigned != null) {
            if (assigned.getState() == FollowupCardState.ISSUED && assigned.getExpiresAtMs() > nowMs) {
                return CurrentFollowupResponse.of(assigned, closeAllowed(), nowMs);
            }
            return CurrentFollowupResponse.of(null, closeAllowed(), nowMs);
        }
        FollowupCard available = cardRepository
                .findFirstBySeniorIdAndStateAndVisitKeyIsNullAndExpiresAtMsGreaterThanOrderByIssuedAtMsAscIdAsc(
                        seniorId, FollowupCardState.ISSUED, nowMs).orElse(null);
        if (available == null) {
            return CurrentFollowupResponse.of(null, closeAllowed(), nowMs);
        }
        cardRepository.assignVisitIfIssued(available.getId(), seniorId, normalizedVisitKey,
                FollowupCardState.ISSUED, nowMs);
        FollowupCard refreshed = cardRepository.findBySeniorIdAndVisitKey(seniorId, normalizedVisitKey).orElse(null);
        if (refreshed != null && refreshed.getState() == FollowupCardState.ISSUED
                && refreshed.getExpiresAtMs() > nowMs) {
            return CurrentFollowupResponse.of(refreshed, closeAllowed(), nowMs);
        }
        return CurrentFollowupResponse.of(null, closeAllowed(), nowMs);
    }

    @Transactional
    public FollowupSubmissionResponse answer(Long seniorId, Long cardId, FollowupAnswerRequest request) {
        requireEnabled();
        requireSenior(seniorId, false);
        FollowupCard card = ownedCard(seniorId, cardId);
        requireNotSubmitted(card);
        if (request == null || request.q1() == null || request.q2() == null
                || request.deviceSubmittedAtMs() == null || request.deviceSubmittedAtMs() <= 0
                || !card.getQuestionSetVersion().equals(request.questionSetVersion())) {
            throw new BusinessException(ErrorCode.FOLLOWUP_REQUEST_INVALID);
        }
        String q3 = null;
        FollowupQ3Activity q3Activity = null;
        String q4 = null;
        if (card.getQuestionSetVersion().equals("HR_V2")) {
            if (request.q3() != null && !request.q3().isEmpty()) {
                throw new BusinessException(ErrorCode.FOLLOWUP_REQUEST_INVALID);
            }
            q3Activity = request.q3Activity();
            q4 = choices(request.q4(), FollowupQ4.NOTHING_SPECIAL, FollowupQ4.DONT_KNOW);
        } else {
            if (request.q3Activity() != null || (request.q4() != null && !request.q4().isEmpty())) {
                throw new BusinessException(ErrorCode.FOLLOWUP_REQUEST_INVALID);
            }
            q3 = choices(request.q3(), FollowupQ3.DONT_KNOW);
        }
        long receivedAtMs = System.currentTimeMillis();
        claim(card, seniorId, FollowupCardState.ANSWERED, receivedAtMs, request.deviceSubmittedAtMs());
        FollowupCard updated = ownedCard(seniorId, cardId);
        FollowupAnswer saved = answerRepository.save(FollowupAnswer.of(updated, request.q1(), request.q2(), q3,
                q3Activity, q4, request.deviceSubmittedAtMs(), receivedAtMs));
        return FollowupSubmissionResponse.of(updated, saved);
    }

    @Transactional
    public FollowupSubmissionResponse decline(Long seniorId, Long cardId, Long deviceSubmittedAtMs) {
        requireEnabled();
        requireSenior(seniorId, false);
        FollowupCard card = ownedCard(seniorId, cardId);
        requireNotSubmitted(card);
        if (deviceSubmittedAtMs == null || deviceSubmittedAtMs <= 0) {
            throw new BusinessException(ErrorCode.FOLLOWUP_REQUEST_INVALID);
        }
        long receivedAtMs = System.currentTimeMillis();
        claim(card, seniorId, FollowupCardState.DECLINED, receivedAtMs, deviceSubmittedAtMs);
        FollowupCard updated = ownedCard(seniorId, cardId);
        FollowupAnswer saved = answerRepository.save(FollowupAnswer.of(updated, null, null, null,
                null, null, deviceSubmittedAtMs, receivedAtMs));
        return FollowupSubmissionResponse.of(updated, saved);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void expireIfDue(Long cardId, long nowMs) {
        if (!enabled()) {
            return;
        }
        cardRepository.expire(cardId, FollowupCardState.ISSUED, FollowupCardState.EXPIRED_NO_RESPONSE, nowMs);
    }

    private boolean closeAllowed() {
        return sensorProperties.followup().closeAllowed();
    }

    public boolean enabled() {
        return sensorProperties.followup() != null && sensorProperties.followup().enabled();
    }

    private void claim(FollowupCard card, Long seniorId, FollowupCardState target,
            long receivedAtMs, long deviceSubmittedAtMs) {
        requireNotSubmitted(card);
        if (receivedAtMs >= card.getExpiresAtMs() && deviceSubmittedAtMs >= card.getExpiresAtMs()) {
            throw new BusinessException(ErrorCode.FOLLOWUP_EXPIRED);
        }
        int updated = cardRepository.submit(card.getId(), seniorId, FollowupCardState.ISSUED,
                FollowupCardState.EXPIRED_NO_RESPONSE, target, receivedAtMs, deviceSubmittedAtMs);
        if (updated == 0) {
            FollowupCard refreshed = ownedCard(seniorId, card.getId());
            requireNotSubmitted(refreshed);
            throw new BusinessException(ErrorCode.FOLLOWUP_EXPIRED);
        }
        rewardService.rewardIfEnabled(card.getId(), card.getSeniorId());
    }

    private void requireNotSubmitted(FollowupCard card) {
        if (card.getState() == FollowupCardState.ANSWERED || card.getState() == FollowupCardState.DECLINED) {
            throw new BusinessException(ErrorCode.FOLLOWUP_ALREADY_SUBMITTED);
        }
    }

    /** 2개까지 고르는 문항. 같은 값 반복과 null을 막고, {@code aloneOnly} 값은 다른 답과 함께 고를 수 없다. */
    private String choices(List<? extends Enum<?>> values, Enum<?>... aloneOnly) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        if (values.size() > 2 || new HashSet<>(values).size() != values.size()
                || values.stream().anyMatch(Objects::isNull)
                || (values.size() > 1 && values.stream().anyMatch(Arrays.asList(aloneOnly)::contains))) {
            throw new BusinessException(ErrorCode.FOLLOWUP_REQUEST_INVALID);
        }
        return String.join(",", values.stream().map(Enum::name).toList());
    }

    private FollowupCard ownedCard(Long seniorId, Long cardId) {
        return cardRepository.findById(cardId)
                .filter(card -> card.getSeniorId().equals(seniorId))
                .orElseThrow(() -> new BusinessException(ErrorCode.FOLLOWUP_NOT_FOUND));
    }

    private void requireSenior(Long seniorId, boolean forUpdate) {
        Member member;
        if (forUpdate) {
            member = memberRepository.findByIdForUpdate(seniorId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.FOLLOWUP_NOT_FOUND));
        } else {
            member = memberRepository.findById(seniorId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.FOLLOWUP_NOT_FOUND));
        }
        if (member.getType() != MemberType.SENIOR) {
            throw new BusinessException(ErrorCode.FOLLOWUP_NOT_FOUND);
        }
    }

    private String normalizeVisitKey(String visitKey) {
        try {
            if (visitKey == null || visitKey.length() != 36) {
                throw new BusinessException(ErrorCode.FOLLOWUP_REQUEST_INVALID);
            }
            return UUID.fromString(visitKey).toString();
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.FOLLOWUP_REQUEST_INVALID);
        }
    }

    private void requireEnabled() {
        if (!enabled()) {
            throw new BusinessException(ErrorCode.FOLLOWUP_NOT_FOUND);
        }
    }
}
