package com.widyu.heart.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;

import com.widyu.global.config.JpaAuditingConfig;
import com.widyu.heart.HeartBaseline;
import com.widyu.heart.dto.request.AiHeartBaseline;
import com.widyu.heart.repository.HeartBaselineRepository;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.ActiveProfiles;

/** 회원별 낮, 밤 본인 기준의 저장과 조회(LLD-0208 7절). 실제 JPA와 H2로 돈다. */
@DataJpaTest
@ActiveProfiles("test")
@Import(JpaAuditingConfig.class)
@DisplayName("HeartBaselineService 테스트")
class HeartBaselineServiceTest {

    private static final Long MEMBER_ID = 1023L;

    @Autowired private HeartBaselineRepository repository;

    @Test
    @DisplayName("AI가 처음 준 기준을 저장하면 다음 조회에서 같은 값을 돌려준다")
    void AI가_처음_준_기준을_저장하면_다음_조회에서_같은_값을_돌려준다() {
        // given: AI가 재시작 전에 낮, 밤 기준을 돌려줬다
        HeartBaselineService service = new HeartBaselineService(repository);
        Map<String, AiHeartBaseline> fromAi = Map.of(
                "DAY", new AiHeartBaseline(68.5, 4.0, "2026-11-20"),
                "NIGHT", new AiHeartBaseline(58.0, 3.5, null));

        // when
        service.save(MEMBER_ID, Map.of(), fromAi);

        // then: 재시작한 AI가 다음 요청에서 받는 값이 같다
        assertThat(service.find(MEMBER_ID)).isEqualTo(fromAi);
        assertThat(service.find(9999L)).isEmpty();
    }

    @Test
    @DisplayName("바뀐 기준을 받으면 구간마다 한 행을 덮어쓴다")
    void 바뀐_기준을_받으면_구간마다_한_행을_덮어쓴다() {
        // given
        HeartBaselineService service = new HeartBaselineService(repository);
        AiHeartBaseline before = new AiHeartBaseline(68.5, 4.0, null);
        service.save(MEMBER_ID, Map.of(), Map.of("DAY", before));

        // when
        service.save(MEMBER_ID, Map.of("DAY", before), Map.of("DAY", new AiHeartBaseline(70.0, 4.5, "2026-11-21")));

        // then
        assertThat(repository.findAll()).hasSize(1);
        HeartBaseline day = repository.findByMemberIdAndPeriod(MEMBER_ID, HeartBaseline.Period.DAY).orElseThrow();
        assertThat(day.getUsualBpm()).isEqualTo(70.0);
        assertThat(day.getSpreadBpm()).isEqualTo(4.5);
        assertThat(day.getEstablishedOn()).isEqualTo(LocalDate.of(2026, 11, 21));
    }

    @Test
    @DisplayName("늦게 도착한 옛 응답은 그 사이 저장된 새 기준을 덮지 않는다")
    void 늦게_도착한_옛_응답은_그_사이_저장된_새_기준을_덮지_않는다() {
        // given: 두 요청이 같은 기준 X를 싣고 나갔고, 나중에 계산된 응답 Z가 먼저 저장됐다
        HeartBaselineService service = new HeartBaselineService(repository);
        AiHeartBaseline sent = new AiHeartBaseline(68.5, 4.0, "2026-11-20");
        service.save(MEMBER_ID, Map.of(), Map.of("DAY", sent));
        AiHeartBaseline newer = new AiHeartBaseline(70.0, 4.5, "2026-11-20");
        service.save(MEMBER_ID, Map.of("DAY", sent), Map.of("DAY", newer));

        // when: 먼저 계산된 응답 Y가 늦게 도착한다
        service.save(MEMBER_ID, Map.of("DAY", sent), Map.of("DAY", new AiHeartBaseline(69.0, 4.2, "2026-11-20")));

        // then
        assertThat(service.find(MEMBER_ID)).containsEntry("DAY", newer);
    }

    @Test
    @DisplayName("모르는 구간, 값이 빠진 항목, 날짜 형식이 틀린 항목은 버리고 나머지는 저장한다")
    void 형식이_틀린_항목은_버리고_나머지는_저장한다() {
        // given
        HeartBaselineService service = new HeartBaselineService(repository);
        Map<String, AiHeartBaseline> fromAi = new HashMap<>();
        fromAi.put("EVENING", new AiHeartBaseline(60.0, 3.0, null));
        fromAi.put("NIGHT", new AiHeartBaseline(null, 3.0, null));
        fromAi.put("DAY", new AiHeartBaseline(68.5, 4.0, "11/20"));

        // when
        service.save(MEMBER_ID, Map.of(), fromAi);
        service.save(MEMBER_ID, Map.of(), Map.of("NIGHT", new AiHeartBaseline(58.0, 3.5, null)));

        // then
        assertThat(service.find(MEMBER_ID)).containsOnlyKeys("NIGHT");
    }

    @Test
    @DisplayName("보낸 기준과 같은 값이 돌아오면 쓰지 않는다")
    void 보낸_기준과_같은_값이_돌아오면_쓰지_않는다() {
        // given
        HeartBaselineRepository mockRepository = mock(HeartBaselineRepository.class);
        HeartBaselineService service = new HeartBaselineService(mockRepository);
        Map<String, AiHeartBaseline> same = Map.of("DAY", new AiHeartBaseline(68.5, 4.0, "2026-11-20"));

        // when
        service.save(MEMBER_ID, same, same);

        // then
        then(mockRepository).should(never()).save(any());
    }

    @Test
    @DisplayName("기준을 읽거나 쓰다 DB가 실패해도 예외를 던지지 않고 빈 기준으로 판정을 잇는다")
    void 기준을_읽거나_쓰다_DB가_실패해도_예외를_던지지_않는다() {
        // given
        HeartBaselineRepository mockRepository = mock(HeartBaselineRepository.class);
        given(mockRepository.findByMemberId(anyLong())).willThrow(new DataAccessResourceFailureException("down"));
        given(mockRepository.save(any())).willThrow(new DataAccessResourceFailureException("down"));
        HeartBaselineService service = new HeartBaselineService(mockRepository);

        // when & then
        assertThat(service.find(MEMBER_ID)).isEmpty();
        assertThatCode(() -> service.save(MEMBER_ID, Map.of(),
                Map.of("DAY", new AiHeartBaseline(68.5, 4.0, null)))).doesNotThrowAnyException();
    }
}
