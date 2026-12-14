package com.widyu.location.realtime.application;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;

import jakarta.validation.Validator;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * 단위 테스트에서 수신 조율자를 조립한다. 판정 빈은 실제 트랜잭션 인터셉터로 감싸 {@code @Transactional}이 붙은 메서드의
 * 시작, 커밋, 롤백이 대역 트랜잭션 관리자에 그대로 찍히게 한다(어노테이션이 빠지면 커밋 순서 테스트가 깨진다).
 * 실제 프록시와 커넥션 반납은 통합 테스트(LocationIngestTransactionBoundaryTest)가 본다.
 */
final class LocationServiceFixture {

    private LocationServiceFixture() {
    }

    static LocationIngestService ingest(Validator validator,
                                        MemberLocationSequencer sequencer, LocationJudgeService judgeService,
                                        LocationProjectionService projectionService,
                                        PlatformTransactionManager transactionManager) {
        return new LocationIngestService(validator, sequencer,
                transactional(judgeService, transactionManager), projectionService, null, null,
                stage0SampleBuffer());
    }

    /** 비동기 수신 경로(submit) 조립. 우편함과 응답 전송기를 받는다(LLD-0144). */
    static LocationIngestService ingest(Validator validator, MemberLocationSequencer sequencer,
                                        LocationJudgeService judgeService, LocationProjectionService projectionService,
                                        PlatformTransactionManager transactionManager, MemberLocationMailbox mailbox,
                                        com.widyu.global.websocket.WebSocketWorkDispatcher workDispatcher) {
        return new LocationIngestService(validator, sequencer, transactional(judgeService, transactionManager),
                projectionService, mailbox, workDispatcher, stage0SampleBuffer());
    }

    /** 주소가 비어 있어 아무것도 넣지 않는 ver3 버퍼(LLD-0220). 위치 처리 테스트가 ver3 전송에 영향을 받지 않게 한다. */
    static com.widyu.heart.application.Stage0SampleBuffer stage0SampleBuffer() {
        return new com.widyu.heart.application.Stage0SampleBuffer(
                new com.widyu.global.properties.Stage0Properties(null, null, null),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    }

    @SuppressWarnings("unchecked")
    private static <T> T transactional(T target, PlatformTransactionManager transactionManager) {
        lenient().doReturn(new SimpleTransactionStatus()).when(transactionManager).getTransaction(any());
        ProxyFactory proxyFactory = new ProxyFactory(target);
        proxyFactory.setProxyTargetClass(true);
        proxyFactory.addAdvice(new TransactionInterceptor(transactionManager, new AnnotationTransactionAttributeSource()));
        return (T) proxyFactory.getProxy();
    }
}
