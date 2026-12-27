package com.widyu.global.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "sensor")
public record SensorProperties(
        int maxPayloadBytes,
        Config config,
        Export export,
        FallAi fallAi,
        HeartAi heartAi,
        Incident incident,
        Followup followup,
        Activity activity
) {

    /**
     * 워치에 내려보내는 수집 설정(지시서 B12, 정책 1.6.4).
     * 참가자별 값이 아니라 실증 프로토콜 단위 운영값이다.
     *
     * <p>{@code defaultCollectionMode}는 열린 회차가 없을 때의 수집 모드다(#989). 운영은 {@code product},
     * 시험을 늘 실험 모드로 하는 개발 서버는 {@code research}로 둔다. 다른 값이면 기동하지 않는다.
     */
    public record Config(
            String gyroMode,
            int accFsHz,
            int batchSec,
            double impactThresholdG,
            int backfillBeforeSec,
            int backfillAfterSec,
            int hrUploadSec,
            int locationMoveSec,
            int locationKeepaliveSec,
            int heartbeatSec,
            int refreshSec,
            String defaultCollectionMode,
            // 기압 수집 여부와 표본율(LLD-0212). 묶음 주기는 가속도와 같은 batchSec다.
            boolean baroEnabled,
            int baroFsHz
    ) {

        public Config {
            if (defaultCollectionMode == null) {
                defaultCollectionMode = "product";
            }
            if (!"product".equals(defaultCollectionMode) && !"research".equals(defaultCollectionMode)) {
                throw new IllegalArgumentException(
                        "sensor.config.default-collection-mode는 product 또는 research여야 합니다: "
                                + defaultCollectionMode);
            }
        }
    }

    /** 내보내기 설정(LLD-0050 4절). 값 집합이 미정인 상수(X1·X8·X9)를 여기에 모은다. */
    public record Export(
            long pollDelayMs,
            long runningTimeoutMs,
            int presignMinutes,
            String serverBuild,
            java.util.Map<String, Long> expectedPeriodMs,
            java.util.Map<String, Long> gapThresholdMs,
            Clock clock,
            String absentReasonRoleMissing,
            String absentReasonNoData
    ) {

        public record Clock(
                String sourceDomain,
                String targetDomain,
                String transform,
                String evidenceMethod
        ) {}
    }

    /**
     * 낙상 판정 입구(LLD-0221 3.3). 기본값 false면 충격을 찾지도 판정 스레드를 만들지도 않는다.
     *
     * <p>{@code url}이 비어 있으면 심박 판정과 같은 {@code ai.server.url}로 부른다. 넘어짐 판정을 ver3 서버로 옮길 때 이 값만 준다.
     * 창은 {@code [충격 첫 초 - windowBeforeSec, 가장 센 초 + windowAfterSec]}이고, 가장 센 초 + {@code windowAfterSec} 뒤에
     * 충격 뒤 10초 가속이 저장돼 있으면 바로, 아니면 가장 센 초 + {@code waitMaxSec}에 부른다. 가장 센 초 + {@code lateSec}을
     * 넘겨서야 부를 수 있는 사건은 부르지 않는다. 세 값의 순서가 어긋나면 모든 사건이 기다림 없이 불리거나 늦음 처리되므로 기동하지 않는다.
     */
    public record FallAi(
            boolean enabled,
            String url,
            String path,
            int windowBeforeSec,
            int windowAfterSec,
            int waitMaxSec,
            int lateSec,
            String serverDeciderId,
            String serverDeciderVersion
    ) {

        public FallAi {
            if (windowBeforeSec < 0 || windowAfterSec < 0 || windowAfterSec > waitMaxSec || waitMaxSec >= lateSec) {
                throw new IllegalArgumentException(
                        "sensor.fall-ai는 0 <= window-after-sec <= wait-max-sec < late-sec, window-before-sec >= 0이어야 합니다: "
                                + windowAfterSec + ", " + waitMaxSec + ", " + lateSec + ", " + windowBeforeSec);
            }
        }
    }

    /**
     * 심박 판정기의 이름과 판. AI 응답에 판정기 식별자가 없어 설정값으로 적는다(ADR-0035 부정 1).
     * AI 이미지 태그를 올릴 때 손으로 맞춰야 한다.
     *
     * <p>{@code wearGateEnabled}는 착용이 확실하지 않은 심박을 판정하지 않는 스위치다(LLD-0126). 워치가 다시 찬 뒤에도
     * 미착용을 보내는 문제(앱 #109)가 실기기에서 확인되기 전에는 꺼 둔다. 먼저 켜면 정상 착용 심박까지 판정에서 빠진다.
     *
     * <p>{@code activityContextEnabled}는 손목 움직임으로 정한 활동 상태를 AI {@code context}로 보내는 스위치다(LLD-0138).
     * 꺼져 있으면 지금처럼 {@code UNKNOWN}을 보낸다. 지금 AI는 {@code REST}가 오면 고정 기준(40 이하, 150 이상)을 끄므로,
     * AI가 「고정 기준은 어떤 상태에서도 유지」(노션 3-1)를 배포하고 ADR-0042 결정 4의 검증을 마치기 전에는 켜지 않는다.
     */
    public record HeartAi(
            String deciderId,
            String deciderVersion,
            boolean wearGateEnabled,
            boolean activityContextEnabled
    ) {}

    /** 본인확인 마감·순서 전환·상황 창(LLD-0070), 확인 화면 수신 대기(LLD-0085). */
    public record Incident(
            int selfCheckSec,
            long timeoutPollMs,
            boolean selfCheckFirst,
            int situationWindowMin,
            int promptWaitSec
    ) {}

    /**
     * 종료 뒤 카드와 첫 제출 보상. 각각 활성화 전 기본값 false(LLD-0073·0075).
     *
     * <p>{@code closeAllowed}는 어르신이 설문을 닫을 수 있는지다. 실증 기간에는 닫지 못하게 false, 정식 배포 때 true로 바꾼다.
     * 앱은 카드의 같은 이름 값을 보고 닫기 버튼을 보이거나 숨기므로 앱을 다시 배포하지 않아도 된다(LLD-0209).
     */
    public record Followup(boolean enabled, boolean rewardEnabled, boolean closeAllowed) {}

    /**
     * 손목 움직임 활동 상태(LLD-0138, ADR-0042 결정 6). 숫자는 연구팀 후보 값이라 규칙 문서가 오면 바꾼다.
     * 움직임 크기는 구간 안 (가속도 벡터 크기 - 1g)의 표준편차(g)다. {@code restMaxG} 미만이면 REST,
     * {@code activeMinG} 이상이면 ACTIVE, 그 사이는 LOW. 샘플이 {@code minWindowSamples}보다 적은 구간은 상태를 정하지 않는다.
     */
    public record Activity(
            int windowSec,
            int minWindowSamples,
            double restMaxG,
            double activeMinG,
            int recoverySec,
            double vehicleSpeedKmh,
            int vehicleSec,
            double vehicleMaxAccuracyM
    ) {}
}
