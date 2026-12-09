package com.soloproject.backend.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.TaskExecutionOutcome;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import com.soloproject.backend.support.ScheduledTaskProbe;

/**
 * relay 자동 polling의 첫 실행 지연 (P6-7d 40P01 개선 A안, 2026-12-08). DB·Spring Boot 없이 최소 Spring 컨텍스트로 확인한다.
 * <ul>
 *   <li>어노테이션 문자열 확인: fixedDelay 키는 그대로이고 initial-delay 기본값은 0s다.</li>
 *   <li>실제 스케줄링 확인: 속성이 없으면(운영·local 설정과 같음) 등록된 작업의 첫 실행 지연이 0이고 컨텍스트 시작 직후 실제로 한 번 실행된다
 *       (속성을 두기 전과 같은 동작). 속성을 1h로 두면(테스트 컨텍스트 설정) 지연 1h로 등록되고 자동 실행이 없다.
 *       명시적 {@link OutboxRelayScheduler#submitIdleWorkers()} 호출 경로는 지연과 관계없이 그대로 처리한다.</li>
 * </ul>
 */
class OutboxRelaySchedulerInitialDelayUnitTest {

    static final AtomicInteger RUNS = new AtomicInteger();
    static volatile CountDownLatch ran = new CountDownLatch(1);

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    static class Ctx {
        @Bean(destroyMethod = "close")
        OutboxRelayScheduler outboxRelayScheduler() {
            ThreadPoolTaskExecutor executor = OutboxRelayConfig.relayExecutor(OutboxProperties.defaults());
            return new OutboxRelayScheduler(() -> {
                RUNS.incrementAndGet();
                ran.countDown();
            }, executor, 1);
        }
    }

    private static AnnotationConfigApplicationContext start(Map<String, Object> properties) {
        RUNS.set(0);
        ran = new CountDownLatch(1);
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", properties));
        ctx.register(Ctx.class);
        ctx.refresh();
        return ctx;
    }

    @Test
    void annotationKeepsTheFixedDelayKeyAndDefaultsTheInitialDelayToZero() throws Exception {
        Method tick = OutboxRelayScheduler.class.getMethod("tick");
        Scheduled s = tick.getAnnotation(Scheduled.class);
        assertThat(s.fixedDelayString()).isEqualTo("${app.outbox.relay.poll-interval:5s}");
        assertThat(s.initialDelayString()).isEqualTo("${app.outbox.relay.initial-delay:0s}");
        assertThat(s.fixedDelay()).isEqualTo(-1);
        assertThat(s.initialDelay()).isEqualTo(-1);
        assertThat(s.fixedRateString()).isEmpty();
        assertThat(s.cron()).isEmpty();
    }

    /** 운영 기본 동작: 키가 없으면 첫 실행 지연 0, 시작 직후 실제 자동 실행 1회 */
    @Test
    void withoutThePropertyTheFirstTickRunsRightAfterStartupAsBefore() throws Exception {
        try (AnnotationConfigApplicationContext ctx = start(Map.of("app.outbox.relay.poll-interval", "1h"))) {
            FixedDelayTask task = ScheduledTaskProbe.fixedDelayTask(ctx, OutboxRelayScheduler.class, "tick");
            assertThat(task.getInitialDelayDuration()).isEqualTo(Duration.ZERO);
            assertThat(task.getIntervalDuration()).isEqualTo(Duration.ofHours(1));
            assertThat(ran.await(10, TimeUnit.SECONDS)).as("automatic first tick").isTrue();
            assertThat(RUNS.get()).isEqualTo(1);
            assertThat(task.getLastExecutionOutcome().executionTime()).isNotNull();
        }
    }

    /** 운영 poll-interval 기본값(5s)일 때도 첫 실행 지연은 0이다 (키 없음) */
    @Test
    void productionDefaultsRegisterFiveSecondsWithZeroInitialDelay() {
        try (AnnotationConfigApplicationContext ctx = start(Map.of())) {
            FixedDelayTask task = ScheduledTaskProbe.fixedDelayTask(ctx, OutboxRelayScheduler.class, "tick");
            assertThat(task.getInitialDelayDuration()).isEqualTo(Duration.ZERO);
            assertThat(task.getIntervalDuration()).isEqualTo(Duration.ofSeconds(5));
        }
    }

    /** 테스트 컨텍스트 설정: 지연 1h로 등록되고 자동 실행은 없다. 명시적 polling은 그대로 처리한다 */
    @Test
    void testInitialDelaySuppressesOnlyTheAutomaticStartupTick() throws Exception {
        try (AnnotationConfigApplicationContext ctx = start(Map.of("app.outbox.relay.poll-interval", "1h",
                "app.outbox.relay.initial-delay", "1h"))) {
            FixedDelayTask task = ScheduledTaskProbe.fixedDelayTask(ctx, OutboxRelayScheduler.class, "tick");
            assertThat(task.getInitialDelayDuration()).isEqualTo(Duration.ofHours(1));
            assertThat(task.getIntervalDuration()).isEqualTo(Duration.ofHours(1));
            assertThat(task.getLastExecutionOutcome().status()).isEqualTo(TaskExecutionOutcome.Status.NONE);
            assertThat(task.getLastExecutionOutcome().executionTime()).isNull();
            assertThat(RUNS.get()).isZero();

            OutboxRelayScheduler scheduler = ctx.getBean(OutboxRelayScheduler.class);
            assertThat(scheduler.submitIdleWorkers()).isEqualTo(1);   // 명시적 polling 경로
            assertThat(ran.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(RUNS.get()).isEqualTo(1);
            // 명시적 호출은 스케줄된 작업의 실행 기록을 바꾸지 않는다(자동 실행 없음 유지)
            assertThat(task.getLastExecutionOutcome().executionTime()).isNull();
        }
    }
}
