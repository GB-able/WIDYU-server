package com.widyu.heart.application;

import com.widyu.heart.HeartBaseline;
import com.widyu.heart.dto.request.AiHeartBaseline;
import com.widyu.heart.repository.HeartBaselineRepository;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
                upsert(memberId, HeartBaseline.Period.valueOf(entry.getKey()), value);
            } catch (IllegalArgumentException | DateTimeParseException e) {
                log.warn("심박 본인 기준 응답 형식 오류: memberId={}, errorType={}",
                        memberId, e.getClass().getSimpleName());
            } catch (DataIntegrityViolationException e) {
                // 같은 회원의 다른 배치가 같은 구간 첫 행을 방금 넣었다. 둘 다 같은 AI가 준 값이라 다음 응답이 맞춘다.
                log.info("심박 본인 기준 동시 저장 건너뜀: memberId={}", memberId);
            } catch (Exception e) {
                log.warn("심박 본인 기준 저장 실패: memberId={}, errorType={}", memberId, e.getClass().getSimpleName());
            }
        }
    }

    private void upsert(Long memberId, HeartBaseline.Period period, AiHeartBaseline value) {
        LocalDate establishedOn = null;
        if (value.establishedOn() != null) {
            establishedOn = LocalDate.parse(value.establishedOn());
        }
        HeartBaseline baseline = heartBaselineRepository.findByMemberIdAndPeriod(memberId, period).orElse(null);
        if (baseline == null) {
            heartBaselineRepository.save(
                    HeartBaseline.of(memberId, period, value.usualBpm(), value.spreadBpm(), establishedOn));
            return;
        }
        baseline.update(value.usualBpm(), value.spreadBpm(), establishedOn);
        heartBaselineRepository.save(baseline);
    }
}
