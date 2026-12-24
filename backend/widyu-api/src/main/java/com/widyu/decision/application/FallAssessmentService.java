package com.widyu.decision.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.decision.DecisionRecord;
import com.widyu.decision.FallImpact;
import com.widyu.decision.repository.FallImpactRepository;
import com.widyu.device.DeviceEvent;
import com.widyu.device.repository.DeviceEventRepository;
import com.widyu.global.properties.SensorProperties;
import com.widyu.heart.HeartRateEvent;
import com.widyu.heart.repository.HeartRateEventRepository;
import com.widyu.incident.IncidentKind;
import com.widyu.incident.application.IncidentService;
import com.widyu.member.repository.MemberRepository;
import com.widyu.sensor.SensorBatch;
import com.widyu.sensor.application.SensorRawReader;
import com.widyu.sensor.dto.request.SensorBatchRequest;
import com.widyu.sensor.repository.SensorBatchRepository;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;

/**
 * 서버가 워치 가속에서 충격을 찾아 한 사건에 넘어짐 판정을 한 번 부른다(LLD-0221).
 *
 * <p>충격 찾기({@link #detect})는 수신 스레드에서 묶음 저장 직후 돌고, 판정은 스위치가 켜져 있을 때만 만드는 전용 단일 스레드가
 * 1초마다 대기 사건을 보고 부른다({@link #pollDue}). 공용 {@code @Scheduled} 스레드에서는 FCM 발송이 1초마다 도는데, 판정 한 번은
 * S3 원문 읽기와 판정 서버 호출(최대 10초) 동안 스레드를 쥔다. 대기 사건은 {@code fall_impact} 행이라 재시작에도 남는다.
 *
 * <p>로그에는 가속, 기압, 심박 값과 판정 서버 응답 본문을 남기지 않는다(#639, 정책 1.6.7).
 */
@Slf4j
@Service
public class FallAssessmentService {

    public static final String ASSESS_METRIC = "sensor.fall.assess";
    private static final String STREAM_WATCH = "imu_watch";
    private static final List<String> INPUT_STREAMS = List.of(STREAM_WATCH);
    private static final String ABSTAIN = "ABSTAIN_INSUFFICIENT_INPUT";
    private static final String ALERT = "ALERT";
    private static final List<String> DECISIONS = List.of(ALERT, "NO_ALERT", ABSTAIN);
    private static final String FAILED = "FAILED";
    private static final String LATE = "LATE";
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    /** 판정 서버의 사건 묶기 간격({@code stage0_impact.MERGE_S}). 넘은 초 사이가 이 이하면 한 사건이다. */
    static final long MERGE_MS = 60_000L;
    /** 판정 서버의 뒤 10초 움직임 칸({@code POST10 = (1, 11, 8)})이 가장 센 초 칸 시작에서 11초 뒤까지 본다. */
    static final long POST_READY_MS = 11_000L;
    /** 묶음 한 축 최대 1,000표본(검증기 상한) × 50 Hz 간격. 묶음 측정 시작 하한에 쓴다. */
    static final long MAX_BATCH_SPAN_MS = 20_000L;
    private static final long POLL_INTERVAL_MS = 1_000L;
    private static final long MILLIS_PER_SECOND = 1_000L;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final double MG_PER_G = 1_000.0;
    private static final String TRIGGER_KIND = "SERVER_ACC";
    private static final String SOURCE_WATCH = "watch";
    private static final String SCREEN_ON = "SCREEN_ON";
    private static final String SCREEN_OFF = "SCREEN_OFF";

    private final SensorProperties sensorProperties;
    private final SensorBatchRepository sensorBatchRepository;
    private final HeartRateEventRepository heartRateEventRepository;
    private final DeviceEventRepository deviceEventRepository;
    private final FallImpactRepository fallImpactRepository;
    private final MemberRepository memberRepository;
    private final FallAssessmentClient fallAssessmentClient;
    private final DecisionRecordPersistenceService decisionRecordPersistenceService;
    private final IncidentService incidentService;
    private final SensorRawReader sensorRawReader;
    private final ObjectMapper objectMapper;
    private final PlatformTransactionManager transactionManager;
    private final MeterRegistry meterRegistry;
    private final Clock clock;
    private ScheduledExecutorService executor;

    @Autowired
    public FallAssessmentService(
            SensorProperties sensorProperties, SensorBatchRepository sensorBatchRepository,
            HeartRateEventRepository heartRateEventRepository, DeviceEventRepository deviceEventRepository,
            FallImpactRepository fallImpactRepository, MemberRepository memberRepository,
            FallAssessmentClient fallAssessmentClient, DecisionRecordPersistenceService decisionRecordPersistenceService,
            IncidentService incidentService, SensorRawReader sensorRawReader, ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager, MeterRegistry meterRegistry) {
        this(sensorProperties, sensorBatchRepository, heartRateEventRepository, deviceEventRepository,
                fallImpactRepository, memberRepository, fallAssessmentClient, decisionRecordPersistenceService,
                incidentService, sensorRawReader, objectMapper, transactionManager, meterRegistry, Clock.systemUTC());
    }

    FallAssessmentService(
            SensorProperties sensorProperties, SensorBatchRepository sensorBatchRepository,
            HeartRateEventRepository heartRateEventRepository, DeviceEventRepository deviceEventRepository,
            FallImpactRepository fallImpactRepository, MemberRepository memberRepository,
            FallAssessmentClient fallAssessmentClient, DecisionRecordPersistenceService decisionRecordPersistenceService,
            IncidentService incidentService, SensorRawReader sensorRawReader, ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager, MeterRegistry meterRegistry, Clock clock) {
        this.sensorProperties = sensorProperties;
        this.sensorBatchRepository = sensorBatchRepository;
        this.heartRateEventRepository = heartRateEventRepository;
        this.deviceEventRepository = deviceEventRepository;
        this.fallImpactRepository = fallImpactRepository;
        this.memberRepository = memberRepository;
        this.fallAssessmentClient = fallAssessmentClient;
        this.decisionRecordPersistenceService = decisionRecordPersistenceService;
        this.incidentService = incidentService;
        this.sensorRawReader = sensorRawReader;
        this.objectMapper = objectMapper;
        this.transactionManager = transactionManager;
        this.meterRegistry = meterRegistry;
        this.clock = clock;
    }

    @PostConstruct
    void start() {
        if (!sensorProperties.fallAi().enabled()) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "fall-assess");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(this::pollDue, POLL_INTERVAL_MS, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    /** 판정 스레드를 만들었는지. 스위치가 꺼져 있으면 false다. */
    boolean running() {
        return executor != null && !executor.isShutdown();
    }

    /**
     * 저장된 워치 묶음에서 충격 초를 찾아 사건에 더한다(LLD-0221 5.1, 5.2). 수신 시 파싱한 가속을 그대로 쓰고 S3 원문을 읽지 않는다.
     * 넘은 칸이 없으면 DB를 건드리지 않는다. 옛 워치 앱의 충격 표시({@code trigger})는 보지 않는다.
     */
    public void detect(SensorBatch saved, SensorBatchRequest.Clock deviceClock, SensorBatchRequest.Axis acc) {
        if (!sensorProperties.fallAi().enabled() || !STREAM_WATCH.equals(saved.getStream())
                || acc == null || acc.mg() == null) {
            return;
        }
        ImpactSeconds found = impactSeconds(deviceClock, acc);
        if (found == null) {
            return;
        }
        Long memberId = saved.getMember().getId();
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.executeWithoutResult(status -> mergeImpact(memberId, saved.getBatchId(), found));
    }

    /** 판정 서버와 같은 정의: 1초 칸(UTC 정수 초) 최대 크기가 문턱 이상이면 충격 초. 같은 크기면 이른 칸이 가장 센 초다. */
    private ImpactSeconds impactSeconds(SensorBatchRequest.Clock deviceClock, SensorBatchRequest.Axis acc) {
        long thresholdMg = Math.round(sensorProperties.config().impactThresholdG() * MG_PER_G);
        double thresholdSquare = (double) thresholdMg * thresholdMg;
        long anchorElapsedNs = Long.parseLong(deviceClock.anchorElapsedNs());
        long elapsedNs = Long.parseLong(acc.t0ElapsedNs());
        Long firstMs = null;
        long lastMs = 0L;
        long peakMs = 0L;
        double peakSquare = -1.0;
        for (int i = 0; i < acc.mg().size(); i++) {
            if (i > 0) {
                elapsedNs += acc.dtNs().get(i - 1);
            }
            List<Integer> mg = acc.mg().get(i);
            double x = mg.get(0);
            double y = mg.get(1);
            double z = mg.get(2);
            // int 축 셋의 제곱합은 long을 넘칠 수 있어 double로 계산한다(ActivityStateService와 같음).
            double square = x * x + y * y + z * z;
            if (square < thresholdSquare) {
                continue;
            }
            long epochMs = deviceClock.anchorEpochMs() + Math.floorDiv(elapsedNs - anchorElapsedNs, NANOS_PER_MILLI);
            long secondMs = Math.floorDiv(epochMs, MILLIS_PER_SECOND) * MILLIS_PER_SECOND;
            if (firstMs == null || secondMs < firstMs) {
                firstMs = secondMs;
            }
            lastMs = Math.max(lastMs, secondMs);
            if (square > peakSquare) {
                peakSquare = square;
                peakMs = secondMs;
            }
        }
        if (firstMs == null) {
            return null;
        }
        long peakMg = Math.min(Math.round(Math.sqrt(peakSquare)), Integer.MAX_VALUE);
        return new ImpactSeconds(firstMs, lastMs, peakMs, (int) peakMg);
    }

    /**
     * 회원 행을 잠가 같은 회원의 묶기를 줄 세운다. 없는 {@code fall_impact} 행을 잠금 조회하면 빈자리 잠금끼리 INSERT에서 교착할 수
     * 있다(#1093). 60초 안에 겹치는 사건이 있으면 넓히고, 없으면 새 사건을 연다.
     */
    private void mergeImpact(Long memberId, String batchId, ImpactSeconds found) {
        if (memberRepository.findByIdForUpdate(memberId).isEmpty()) {
            return;
        }
        List<FallImpact> overlapping = fallImpactRepository.findOverlapping(
                memberId, found.firstMs() - MERGE_MS, found.lastMs() + MERGE_MS);
        if (!overlapping.isEmpty()) {
            overlapping.get(0).merge(found.firstMs(), found.lastMs(), found.peakMs(), found.peakMg());
            return;
        }
        FallImpact.Status status = FallImpact.Status.PENDING;
        if (clock.millis() - found.peakMs() > lateMs()) {
            status = FallImpact.Status.LATE;
            count(LATE);
        }
        FallImpact impact = fallImpactRepository.save(FallImpact.open(memberId, batchId, found.firstMs(),
                found.lastMs(), found.peakMs(), found.peakMg(), status));
        log.info("낙상 충격 사건: memberId={}, impactId={}, batchId={}, status={}",
                memberId, impact.getId(), batchId, status);
    }

    /**
     * 가장 센 초 + 15초가 지난 대기 사건을 부르거나 늦음으로 둔다(LLD-0221 5.3). 예외를 밖으로 내지 않는다. 예약 실행기는 작업이
     * 예외로 끝나면 다음 실행을 멈춘다.
     */
    void pollDue() {
        try {
            long dueBefore = clock.millis() - sensorProperties.fallAi().windowAfterSec() * MILLIS_PER_SECOND;
            List<FallImpact> due = fallImpactRepository.findByStatusAndPeakMsLessThanEqualOrderByPeakMsAsc(
                    FallImpact.Status.PENDING, dueBefore);
            for (FallImpact impact : due) {
                try {
                    handle(impact);
                } catch (RuntimeException e) {
                    count(FAILED);
                    log.warn("낙상 판정 실패: memberId={}, impactId={}, errorType={}",
                            impact.getMemberId(), impact.getId(), e.getClass().getSimpleName());
                }
            }
        } catch (RuntimeException e) {
            log.warn("낙상 판정 폴링 실패: errorType={}", e.getClass().getSimpleName());
        }
    }

    private void handle(FallImpact impact) {
        long nowMs = clock.millis();
        long peakMs = impact.getPeakMs();
        if (nowMs - peakMs > lateMs()) {
            if (fallImpactRepository.markLate(impact.getId(), peakMs, LocalDateTime.now()) == 1) {
                count(LATE);
                log.info("낙상 판정 늦음: memberId={}, impactId={}", impact.getMemberId(), impact.getId());
            }
            return;
        }
        boolean ready = sensorBatchRepository.existsFallPostAcc(
                impact.getMemberId(), STREAM_WATCH, peakMs - MAX_BATCH_SPAN_MS, peakMs + POST_READY_MS);
        long waitMaxMs = sensorProperties.fallAi().waitMaxSec() * MILLIS_PER_SECOND;
        if (!ready && nowMs < peakMs + waitMaxMs) {
            return;
        }
        // 부르기 전에 잡는다. 판정 도중 서버가 죽으면 이 사건은 판정 없이 CALLED로 남는다(두 번 띄우지 않는다).
        // 읽은 뒤 더 센 충격이 합쳐졌으면 잡히지 않는다. 옛 창으로 부르지 않고 다음 폴링이 다시 본다.
        if (fallImpactRepository.markCalled(impact.getId(), impact, nowMs, ready, LocalDateTime.now()) != 1) {
            return;
        }
        assess(impact, ready);
    }

    /** 창을 조립해 판정 서버를 부르고 판정을 기록한다(LLD-0221 5.4). 트랜잭션 없음. */
    private void assess(FallImpact impact, boolean ready) {
        long startedAtMs = clock.millis();
        SensorBatch trigger = sensorBatchRepository.findByBatchId(impact.getTriggerBatchId())
                .orElseThrow(() -> new IllegalStateException("fall trigger batch is missing"));
        Long memberId = impact.getMemberId();
        long inputCutoffMs = clock.millis();
        long windowStartMs = Math.max(impact.getFirstOverMs(), impact.getPeakMs() - MERGE_MS)
                - sensorProperties.fallAi().windowBeforeSec() * MILLIS_PER_SECOND;
        long windowEndMs = impact.getPeakMs() + sensorProperties.fallAi().windowAfterSec() * MILLIS_PER_SECOND;
        List<SensorBatch> inputs = sensorBatchRepository.findFallInputBatches(memberId, INPUT_STREAMS,
                windowStartMs - MAX_BATCH_SPAN_MS, windowStartMs, windowEndMs, inputCutoffMs);
        Window window = readWindow(inputs, windowStartMs, windowEndMs);
        Assessment assessment = new Assessment(impact, trigger, inputs, inputCutoffMs, windowStartMs, windowEndMs, ready);
        if (window.acc() == null) {
            save(assessment, ABSTAIN, sensorProperties.fallAi().serverDeciderId(),
                    sensorProperties.fallAi().serverDeciderVersion(), null, null, 0, clock.millis() - startedAtMs);
            return;
        }
        Map<String, Object> request = request(assessment, window);
        // 조립 시간은 판정 서버를 부르기 전에 끊는다. 응답 대기가 섞이면 S3 읽기와 조립이 느린지 가릴 수 없다.
        long assembleMs = clock.millis() - startedAtMs;
        FallAssessmentClient.Result result;
        try {
            result = fallAssessmentClient.assess(request);
        } catch (RestClientException | IllegalArgumentException e) {
            count(FAILED);
            log.warn("낙상 AI 호출 실패: memberId={}, impactId={}, errorType={}, status={}",
                    memberId, impact.getId(), e.getClass().getSimpleName(), statusOf(e));
            return;
        }
        if (!DECISIONS.contains(result.decision())) {
            count(FAILED);
            log.warn("낙상 AI 응답 거부: memberId={}, impactId={}, errorType={}",
                    memberId, impact.getId(), "InvalidDecision");
            return;
        }
        save(assessment, result.decision(), result.deciderId(), result.deciderVersion(),
                result.severity(), result.triggerPath(), window.accSamples(), assembleMs);
    }

    private Map<String, Object> request(Assessment assessment, Window window) {
        FallImpact impact = assessment.impact();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("user_id", String.valueOf(impact.getMemberId()));
        body.put("run_id", assessment.trigger().getRunId());
        body.put("window", Map.of("start_ms", assessment.windowStartMs(), "end_ms", assessment.windowEndMs()));
        body.put("acc", window.acc());
        if (window.baro() != null) {
            body.put("baro", window.baro());
        }
        body.put("hr", heartRates(impact.getMemberId(), assessment.windowStartMs(), assessment.windowEndMs()));
        List<Map<String, Object>> screen =
                screenEvents(impact.getMemberId(), assessment.windowStartMs(), assessment.windowEndMs());
        if (!screen.isEmpty()) {
            body.put("screen", screen);
        }
        body.put("local_offset_s", SEOUL.getRules().getOffset(Instant.ofEpochMilli(impact.getPeakMs())).getTotalSeconds());
        body.put("wear_state", assessment.trigger().getWearState());
        Map<String, Object> trigger = new LinkedHashMap<>();
        trigger.put("kind", TRIGGER_KIND);
        trigger.put("ts_ms", impact.getPeakMs());
        trigger.put("smv_g", impact.getPeakMg() / MG_PER_G);
        body.put("trigger", trigger);
        body.put("input_cutoff_ms", assessment.inputCutoffMs());
        return body;
    }

    /** 창과 겹치는 묶음의 원문을 한 번에 읽어 창 안의 가속과 기압을 시각순으로 잇는다. 같은 시각 표본(재전송 계보)은 처음 하나만 둔다. */
    private Window readWindow(List<SensorBatch> inputs, long windowStartMs, long windowEndMs) {
        List<TimedValue> acc = new ArrayList<>();
        List<TimedValue> baro = new ArrayList<>();
        Double requestedFrequency = null;
        List<SensorBatch> accInputs = inputs.stream().filter(input -> input.getAccN() != null).toList();
        List<byte[]> payloads = sensorRawReader.read(accInputs, Runnable::run);
        for (int index = 0; index < accInputs.size(); index++) {
            SensorBatch input = accInputs.get(index);
            JsonNode root = parse(payloads.get(index));
            JsonNode accAxis = root.get("acc");
            if (accAxis == null || accAxis.isNull()) {
                continue;
            }
            if (requestedFrequency == null && accAxis.hasNonNull("fs_hz_requested")) {
                requestedFrequency = accAxis.get("fs_hz_requested").asDouble();
            }
            collect(input, accAxis, "mg", windowStartMs, windowEndMs, acc);
            JsonNode baroAxis = root.get("baro");
            if (baroAxis != null && !baroAxis.isNull()) {
                collect(input, baroAxis, "hpa", windowStartMs, windowEndMs, baro);
            }
        }
        Map<String, Object> accBody = series(acc, "mg");
        if (accBody != null) {
            accBody.put("fs_hz_requested", requestedFrequency);
        }
        return new Window(accBody, series(baro, "hpa"), uniqueCount(acc));
    }

    private JsonNode parse(byte[] payload) {
        try {
            return objectMapper.readTree(payload);
        } catch (IOException e) {
            throw new IllegalStateException("fall input payload is invalid", e);
        }
    }

    private void collect(SensorBatch input, JsonNode axis, String valuesName, long windowStartMs, long windowEndMs,
                         List<TimedValue> out) {
        long elapsedNs = Long.parseLong(axis.get("t0_elapsed_ns").asText());
        JsonNode values = axis.get(valuesName);
        JsonNode dtNs = axis.get("dt_ns");
        for (int index = 0; index < values.size(); index++) {
            if (index > 0) {
                elapsedNs += dtNs.get(index - 1).asLong();
            }
            long epochMs = input.getAnchorEpochMs()
                    + Math.floorDiv(elapsedNs - input.getAnchorElapsedNs(), NANOS_PER_MILLI);
            if (epochMs < windowStartMs || epochMs > windowEndMs) {
                continue;
            }
            out.add(new TimedValue(epochMs, values.get(index)));
        }
    }

    /** {@code {t0_ms, dt_ms, <값>}}. 표본이 없으면 null이다. */
    private Map<String, Object> series(List<TimedValue> timed, String valuesName) {
        if (timed.isEmpty()) {
            return null;
        }
        timed.sort(Comparator.comparingLong(TimedValue::timestampMs));
        List<Long> dtMs = new ArrayList<>();
        List<JsonNode> values = new ArrayList<>();
        long previousMs = timed.get(0).timestampMs();
        values.add(timed.get(0).value());
        for (int index = 1; index < timed.size(); index++) {
            TimedValue value = timed.get(index);
            if (value.timestampMs() == previousMs) {
                continue;
            }
            dtMs.add(value.timestampMs() - previousMs);
            values.add(value.value());
            previousMs = value.timestampMs();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("t0_ms", timed.get(0).timestampMs());
        result.put("dt_ms", dtMs);
        result.put(valuesName, values);
        return result;
    }

    private int uniqueCount(List<TimedValue> timed) {
        int count = 0;
        Long previousMs = null;
        for (TimedValue value : timed) {
            if (previousMs == null || value.timestampMs() != previousMs) {
                count++;
            }
            previousMs = value.timestampMs();
        }
        return count;
    }

    private List<Map<String, Object>> heartRates(Long memberId, long windowStartMs, long windowEndMs) {
        LocalDateTime start = LocalDateTime.ofInstant(Instant.ofEpochMilli(windowStartMs), SEOUL);
        LocalDateTime end = LocalDateTime.ofInstant(Instant.ofEpochMilli(windowEndMs), SEOUL);
        return heartRateEventRepository.findByMemberIdAndMeasuredAtBetweenOrderByMeasuredAtAsc(memberId, start, end)
                .stream().map(this::heartRate).toList();
    }

    private Map<String, Object> heartRate(HeartRateEvent event) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("bpm", event.getHeartRate());
        result.put("ts_ms", event.getMeasuredAt().atZone(SEOUL).toInstant().toEpochMilli());
        result.put("accuracy", event.getAccuracy());
        return result;
    }

    /** 워치 화면 켜짐과 꺼짐만(LLD-0129). 판정 서버는 판정 기록 칸에만 쓴다. */
    private List<Map<String, Object>> screenEvents(Long memberId, long windowStartMs, long windowEndMs) {
        List<Map<String, Object>> screen = new ArrayList<>();
        for (DeviceEvent event : deviceEventRepository.findByMemberIdAndOccurredAtMsBetweenOrderByOccurredAtMsAsc(
                memberId, windowStartMs, windowEndMs)) {
            boolean screenKind = SCREEN_ON.equals(event.getKind()) || SCREEN_OFF.equals(event.getKind());
            if (!SOURCE_WATCH.equals(event.getSource()) || !screenKind) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ts_ms", event.getOccurredAtMs());
            row.put("on", SCREEN_ON.equals(event.getKind()));
            screen.add(row);
        }
        return screen;
    }

    private void save(Assessment assessment, String output, String deciderId, String deciderVersion, String severity,
                      String triggerPath, int accSamples, long assembleMs) {
        long decisionAtMs = clock.millis();
        long modelAvailableMaxMs = assessment.inputs().stream()
                .mapToLong(SensorBatch::getModelAvailableAtServerMs).max().orElse(0L);
        if (assessment.windowEndMs() > assessment.inputCutoffMs() || assessment.inputCutoffMs() > decisionAtMs
                || modelAvailableMaxMs > decisionAtMs) {
            throw new IllegalStateException("fall decision causality violated");
        }
        FallImpact impact = assessment.impact();
        DecisionRecord record = DecisionRecord.builder()
                .decisionId("dec-" + UUID.randomUUID().toString().replace("-", ""))
                .memberId(impact.getMemberId())
                .runId(assessment.trigger().getRunId())
                .streamIdsUsed(streamIds(assessment.inputs()))
                .decisionAtMs(decisionAtMs)
                .decisionOutput(output)
                .deciderId(deciderId)
                .deciderVersion(deciderVersion)
                .inputCutoffMs(assessment.inputCutoffMs())
                .featureSupportEndMs(assessment.windowEndMs())
                .modelAvailableAtServerMaxMs(modelAvailableMaxMs)
                .windowStartMs(assessment.windowStartMs())
                .windowEndMs(assessment.windowEndMs())
                .severity(severity)
                .triggerPath(triggerPath)
                .triggerBatchId(impact.getTriggerBatchId())
                .fallPeakMs(impact.getPeakMs())
                .fallPostReady(assessment.ready())
                .build();
        decisionRecordPersistenceService.save(record);
        count(output);
        log.info("낙상 판정 기록: memberId={}, decisionId={}, output={}, batchCount={}, accSamples={}, waitedMs={},"
                        + " postReady={}, assembleMs={}",
                record.getMemberId(), record.getDecisionId(), output, assessment.inputs().size(), accSamples,
                assessment.inputCutoffMs() - impact.getPeakMs(), assessment.ready(), assembleMs);
        openIncident(record, impact.getTriggerBatchId());
    }

    /**
     * 위급 판정 하나가 본인확인 사건 하나를 연다(LLD-0054 5.1).
     *
     * <p>사건을 못 열어도 판정 기록과 기존 흐름은 그대로 둔다. 본인확인은 판정에 얹는 절차다.
     */
    private void openIncident(DecisionRecord record, String batchId) {
        if (!ALERT.equals(record.getDecisionOutput())) {
            return;
        }
        try {
            incidentService.openForAlert(record, IncidentKind.FALL_SUSPECTED);
        } catch (Exception e) {
            log.warn("인시던트 열기 실패: memberId={}, batchId={}, errorType={}",
                    record.getMemberId(), batchId, e.getClass().getSimpleName());
        }
    }

    private String streamIds(List<SensorBatch> inputs) {
        try {
            return objectMapper.writeValueAsString(inputs.stream().map(SensorBatch::getBatchId).toList());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("decision stream ids serialization failed", e);
        }
    }

    private long lateMs() {
        return sensorProperties.fallAi().lateSec() * MILLIS_PER_SECOND;
    }

    private void count(String result) {
        meterRegistry.counter(ASSESS_METRIC, "result", result.toLowerCase(Locale.ROOT)).increment();
    }

    private static Integer statusOf(Exception e) {
        if (e instanceof HttpStatusCodeException statusException) {
            return statusException.getStatusCode().value();
        }
        return null;
    }

    private record ImpactSeconds(long firstMs, long lastMs, long peakMs, int peakMg) {}

    private record TimedValue(long timestampMs, JsonNode value) {}

    private record Window(Map<String, Object> acc, Map<String, Object> baro, int accSamples) {}

    private record Assessment(FallImpact impact, SensorBatch trigger, List<SensorBatch> inputs, long inputCutoffMs,
                              long windowStartMs, long windowEndMs, boolean ready) {}
}
