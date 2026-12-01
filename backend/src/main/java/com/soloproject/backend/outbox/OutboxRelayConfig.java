package com.soloproject.backend.outbox;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * relay 구성 (P5 5-3). 처리기({@link StageHandler} 빈)는 5-4~5-6에서 추가한다. 지금은 없으므로 relay는 어떤 이벤트도 선점하지 않는다.
 */
@Configuration
@EnableConfigurationProperties(OutboxProperties.class)
public class OutboxRelayConfig {

    @Bean
    public OutboxFailurePolicy outboxFailurePolicy(OutboxProperties properties) {
        return new OutboxFailurePolicy(properties);
    }

    @Bean
    public OutboxRelay outboxRelay(OutboxRepository repository, OutboxEventRecorder recorder,
                                   OutboxFailurePolicy policy, OutboxProperties properties,
                                   ObjectProvider<StageHandler<?, ?>> handlers,
                                   PlatformTransactionManager transactionManager, RecoveryOutcomeSink recoverySink) {
        // 운영 구성은 반드시 실제 복구 기록기(5-8 RecoveryOutcomeRecorder)를 받는다. NONE은 기존 테스트의 직접 생성용이다
        if (recoverySink == RecoveryOutcomeSink.NONE) {
            throw new IllegalStateException("production relay must record recovery outcomes");
        }
        return new OutboxRelay(repository, recorder, policy, properties, handlers.orderedStream().toList(),
                transactionManager, recoverySink);
    }

    /**
     * 자동 실행은 enabled=true일 때만. 전용 실행기는 스케줄러가 소유한다(앱 전체 Executor 빈으로 등록하지 않아
     * Spring Boot 기본 applicationTaskExecutor 구성을 바꾸지 않는다). 꺼져 있으면 실행기도 만들지 않는다.
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "app.outbox.relay.enabled", havingValue = "true")
    public OutboxRelayScheduler outboxRelayScheduler(OutboxRelay relay, OutboxProperties properties) {
        return new OutboxRelayScheduler(relay::runOnce, relayExecutor(properties), properties.workers());
    }

    /**
     * relay 전용 실행기: workers개 스레드, 대기 큐 0(넘치면 거절 → 다음 polling). 종료 때 실행 중인 작업을 shutdownTimeout까지
     * 기다린 뒤 남은 작업을 인터럽트한다. 끝나지 못한 이벤트는 PROCESSING으로 남아 선점 만료 후 다시 처리된다.
     */
    static ThreadPoolTaskExecutor relayExecutor(OutboxProperties properties) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(properties.workers());
        executor.setMaxPoolSize(properties.workers());
        executor.setQueueCapacity(0);
        executor.setThreadNamePrefix("outbox-relay-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationMillis(properties.shutdownTimeout().toMillis());
        executor.initialize();
        return executor;
    }
}
