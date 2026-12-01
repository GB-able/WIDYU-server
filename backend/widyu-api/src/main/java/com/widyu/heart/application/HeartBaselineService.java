package com.widyu.heart.application;

import com.widyu.heart.HeartBaseline;
import com.widyu.heart.dto.request.AiHeartBaseline;
import com.widyu.heart.repository.HeartBaselineRepository;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/**
 * 회원별 낮, 밤 평소 심박 기준을 DB에 두고 AI와 주고받는다(LLD-0208).
 *
 * <p>AI가 계산한 기준을 응답으로 받아 저장하고, 다음 요청에 그 회원의 저장된 기준을 싣는다. 그래서 AI가 재시작해도 다음 요청에서
 * 같은 기준을 받는다. 기준은 판정의 부수 입력이라 읽기, 쓰기가 실패해도 예외를 던지지 않고 WARN만 남긴다.
 * 기준 값은 건강정보라 어떤 로그에도 남기지 않는다(#639).
 *
 * <p>트랜잭션을 두지 않는다. 쓰기는 리포지토리 호출마다 자기 트랜잭션이라, 동시 첫 저장의 UK 충돌을 여기서 잡아도
 * 바깥 트랜잭션이 롤백 전용으로 남지 않는다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class HeartBaselineService {

    private static final String MEMBER_PERIOD_UK = "uk_heart_baseline_member_period";

    private final HeartBaselineRepository heartBaselineRepository;

    /** 저장된 기준을 구간 이름({@code DAY}, {@code NIGHT})별로 돌려준다. 없거나 읽기에 실패하면 빈 맵이다. */
    public Map<String, AiHeartBaseline> find(Long memberId) {
        Map<String, AiHeartBaseline> baselines = new HashMap<>();
        try {
            for (HeartBaseline baseline : heartBaselineRepository.findByMemberId(memberId)) {
                baselines.put(baseline.getPeriod().name(), AiHeartBaseline.from(baseline));
            }
        } catch (Exception e) {
            log.warn("심박 본인 기준 조회 실패: memberId={}, errorType={}", memberId, e.getClass().getSimpleName());
            return new HashMap<>();
        }
        return baselines;
    }

    /**
     * AI가 돌려준 기준 가운데 요청에 실어 보낸 것과 다른 구간만 저장한다. 모르는 구간 이름, 값이 빠졌거나 날짜 형식이 틀린
     * 항목은 버린다.
     */
    public void save(Long memberId, Map<String, AiHeartBaseline> sent, Map<String, AiHeartBaseline> received) {
        if (received == null) {
            return;
        }
        for (Map.Entry<String, AiHeartBaseline> entry : received.entrySet()) {
            AiHeartBaseline value = entry.getValue();
            if (Objects.equals(value, sent.get(entry.getKey()))) {
                continue;
            }
            if (value == null || value.usualBpm() == null || value.spreadBpm() == null) {
                log.warn("심박 본인 기준 응답 값 누락: memberId={}", memberId);
                continue;
            }
            try {
                upsert(memberId, HeartBaseline.Period.valueOf(entry.getKey()), value, sent.get(entry.getKey()));
            } catch (IllegalArgumentException | DateTimeParseException e) {
                log.warn("심박 본인 기준 응답 형식 오류: memberId={}, errorType={}",
                        memberId, e.getClass().getSimpleName());
            } catch (DataIntegrityViolationException e) {
                if (!violatesMemberPeriodUk(e)) {
                    log.warn("심박 본인 기준 저장 실패: memberId={}, errorType={}",
                            memberId, e.getClass().getSimpleName());
                    continue;
                }
                // 같은 회원의 다른 요청이 같은 구간 첫 행을 방금 넣었다. 다음 응답이 값을 맞춘다.
                log.info("심박 본인 기준 동시 저장 건너뜀: memberId={}", memberId);
            } catch (Exception e) {
                log.warn("심박 본인 기준 저장 실패: memberId={}, errorType={}", memberId, e.getClass().getSimpleName());
            }
        }
    }

    /**
     * 요청 때 행이 없었으면 넣고, 있었으면 그 행이 보낸 값 그대로일 때만 바꾼다. 같은 회원의 두 요청이 겹쳐 늦게 도착한
     * 옛 응답이 이미 저장된 새 기준을 덮지 않게 한다. 건너뛴 값은 AI 메모리에 남아 다음 응답이 다시 맞춘다.
     */
    private void upsert(Long memberId, HeartBaseline.Period period, AiHeartBaseline value, AiHeartBaseline sent) {
        LocalDate establishedOn = parseDate(value.establishedOn());
        if (sent == null) {
            heartBaselineRepository.save(
                    HeartBaseline.of(memberId, period, value.usualBpm(), value.spreadBpm(), establishedOn));
            return;
        }
        int updated = heartBaselineRepository.updateIfUnchanged(
                memberId, period, sent.usualBpm(), sent.spreadBpm(), parseDate(sent.establishedOn()),
                value.usualBpm(), value.spreadBpm(), establishedOn, LocalDateTime.now());
        if (updated == 0) {
            log.info("심박 본인 기준 동시 갱신 건너뜀: memberId={}", memberId);
        }
    }

    private static LocalDate parseDate(String value) {
        if (value == null) {
            return null;
        }
        return LocalDate.parse(value);
    }

    /** 제약 이름은 DB마다 모양이 달라 포함 여부로 본다(HeartRateBatchService와 같은 방식). */
    private static boolean violatesMemberPeriodUk(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof ConstraintViolationException violation
                    && violation.getConstraintName() != null
                    && violation.getConstraintName().toLowerCase(Locale.ROOT).contains(MEMBER_PERIOD_UK)) {
                return true;
            }
        }
        return false;
    }
}
