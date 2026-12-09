package com.soloproject.backend.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.TaskExecutionOutcome;
import org.springframework.test.context.TestPropertySource;

import com.soloproject.backend.support.PostgresIntegrationTest;
import com.soloproject.backend.support.ScheduledTaskProbe;

/** relay 설정: 프로필별 기본 비활성, 값 바인딩, 스케줄러 풀 4, 켜졌을 때만 스케줄러·전용 실행기 생성 */
class OutboxRelayConfigTest {

    @Configuration(proxyBeanMethods = false)
    static class Empty {
    }

    /** 실제 application*.yml로 값만 확인한다(DB 접속 없음, OS 환경 변수 무시) */
    private static Environment resolve(String profile) {
        StandardEnvironment env = new StandardEnvironment() {
            @Override
            public Map<String, Object> getSystemEnvironment() {
                return new HashMap<>();
            }
        };
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(Empty.class).web(WebApplicationType.NONE)
                .environment(env).logStartupInfo(false).run("--spring.profiles.active=" + profile);
        try {
            return ctx.getEnvironment();
        } finally {
            ctx.close();
        }
    }

    @Test
    void relayIsDisabledInBaseLocalAndTestProfiles() {
        for (String profile : new String[] {"default", "local", "test"}) {
            Environment e = resolve(profile);
            assertThat(e.getProperty("app.outbox.relay.enabled", Boolean.class)).as(profile).isFalse();
            assertThat(e.getProperty("spring.task.scheduling.pool.size", Integer.class)).as(profile).isEqualTo(4);
        }
        Environment base = resolve("default");
        assertThat(base.getProperty("app.outbox.relay.poll-interval")).isEqualTo("5s");
        assertThat(base.getProperty("app.outbox.relay.max-per-tick", Integer.class)).isEqualTo(10);
        assertThat(base.getProperty("app.outbox.relay.lease")).isEqualTo("120s");
        assertThat(base.getProperty("app.outbox.relay.lease-cap")).isEqualTo("15m");
        assertThat(base.getProperty("app.outbox.relay.workers", Integer.class)).isEqualTo(1);
    }

    /**
     * 첫 자동 polling 지연(2026-12-08 A안): 저장소 설정 파일(base·local·test)에는 키가 없어 어노테이션 기본값 0s가 쓰인다.
     * 1h는 relay를 켜는 테스트 클래스의 {@code @TestPropertySource}에만 있다.
     */
    @Test
    void initialDelayIsNotConfiguredInAnyProfileSoTheZeroDefaultApplies() {
        for (String profile : new String[] {"default", "local", "test"}) {
            assertThat(resolve(profile).getProperty("app.outbox.relay.initial-delay")).as(profile).isNull();
        }
    }

    /** 테스트 컨텍스트(꺼짐): 스케줄러 없음, 처리기 없음, 값 바인딩, @Scheduled 스레드 4개 */
    @Nested
    class Disabled extends PostgresIntegrationTest {

        @Autowired
        private ApplicationContext context;

        @Autowired
        private OutboxProperties properties;

        @Autowired
        private OutboxRelay relay;

        @Test
        void noSchedulerNoHandlersAndBoundDefaults() {
            assertThat(context.getBeansOfType(OutboxRelayScheduler.class)).isEmpty();
            // 5-6부터 운영 처리기는 CLASSIFY·ANOMALY·FORECAST 세 종류 (미지원 종류를 선점하지 않는 공통 규칙은
            // OutboxRelayIntegrationTest·OutboxRepositoryIntegrationTest가 제한된 처리기 목록으로 따로 검증한다)
            assertThat(relay.supportedTypes()).containsExactlyInAnyOrder(OutboxEventType.ClassificationRequested,
                    OutboxEventType.AnomalyCheckRequested, OutboxEventType.ForecastRequested);
            assertThat(properties.enabled()).isFalse();
            assertThat(properties.pollInterval()).isEqualTo(Duration.ofSeconds(5));
            assertThat(properties.maxPerTick()).isEqualTo(10);
            assertThat(properties.lease()).isEqualTo(Duration.ofSeconds(120));
            assertThat(properties.leaseCap()).isEqualTo(Duration.ofMinutes(15));
            assertThat(properties.workers()).isEqualTo(1);
            assertThat(properties.maxFailures()).isEqualTo(5);
            assertThat(properties.maxReschedules()).isEqualTo(5);
            assertThat(properties.backoffBase()).isEqualTo(Duration.ofSeconds(10));
            assertThat(properties.backoffMax()).isEqualTo(Duration.ofSeconds(600));
            assertThat(properties.circuitOpenDelay()).isEqualTo(Duration.ofSeconds(30));
            assertThat(properties.circuitOpenJitter()).isEqualTo(Duration.ofSeconds(5));
            ThreadPoolTaskScheduler scheduler = context.getBean(ThreadPoolTaskScheduler.class);
            assertThat(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(4);
        }
    }

    /**
     * 켜진 경우(테스트 전용 설정): 스케줄러와 전용 실행기(작업자 1개)가 만들어지고 운영 처리기로 이벤트를 처리한다.
     * 5-6 전에는 처리기가 없던 FORECAST가 PENDING으로 남는지를 봤지만, 이제 세 종류 모두 운영 처리기가 있으므로
     * 프로필 없는 사용자의 FORECAST가 HTTP 없이 Skipped(PUBLISHED)되는지로 확인한다.
     */
    @Nested
    @TestPropertySource(properties = {"app.outbox.relay.enabled=true", "app.outbox.relay.poll-interval=1h",
            "app.outbox.relay.initial-delay=1h"})
    class Enabled extends PostgresIntegrationTest {

        @Autowired
        private OutboxRelayScheduler scheduler;

        @Autowired
        private ApplicationContext context;

        /** 실제 등록 정보: 운영과 같은 tick 작업 1개, 간격 1h, 첫 실행 지연 1h(테스트 설정), 자동 실행 기록 없음 */
        @Test
        void automaticTickIsRegisteredOnceWithTheTestInitialDelayAndHasNotRun() {
            FixedDelayTask task = ScheduledTaskProbe.fixedDelayTask(context, OutboxRelayScheduler.class, "tick");
            assertThat(task.getIntervalDuration()).isEqualTo(Duration.ofHours(1));
            assertThat(task.getInitialDelayDuration()).isEqualTo(Duration.ofHours(1));
            assertThat(task.getLastExecutionOutcome().executionTime()).isNull();
            assertThat(task.getLastExecutionOutcome().status()).isEqualTo(TaskExecutionOutcome.Status.NONE);
        }

        @Test
        void schedulerExistsWithOneWorkerAndProcessesWithTheProductionHandlers() throws Exception {
            assertThat(scheduler).isNotNull();
            long u = jdbcTemplate.queryForObject(
                    "INSERT INTO users (email, password_hash, role) VALUES ('en@example.com', 'x', 'ROLE_USER') RETURNING id",
                    Long.class);
            jdbcTemplate.update("""
                    INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload)
                    VALUES (gen_random_uuid(), 'TEST', 1, ?, 'ForecastRequested',
                            '{"trigger":"PROFILE_UPDATED","profile_version":0}'::jsonb)""", u);
            // 타이밍 (2026-12-02 P6-6b 후속 안정화, 2026-12-08 정정): 당시에는 컨텍스트가 시작되면 @Scheduled tick이 곧바로 한 번
            // 실행되어 작업자가 빈 outbox를 선점하러 갔다(테스트 본문보다 약 0.1~0.6초 앞). 지금은 initial-delay=1h라 자동 tick이 없고
            // 아래 polling이 유일한 제출 경로다. 아래 설명은 앞 polling의 작업자에도 그대로 해당한다: 그 작업자가 이벤트 INSERT 전에 빈 선점을 마치고
            // ① 아직 실행 중이면 제출은 0(칸 사용 중), ② 칸은 비웠지만 스레드가 실행기로 돌아가기 전이면 제출은 거절되어 0이다.
            // 운영 계약은 둘 다 "다음 polling에서 다시 시도"다(이벤트는 DB에 남음). 그래서 "한 번 제출하면 처리된다"가 아니라
            // polling(제출)을 반복해 제한 시간 안에 처리되는지를 본다. 매 polling마다 작업자 수 상한(1)은 그대로 확인한다.
            long deadline = System.nanoTime() + 10_000_000_000L;
            int accepted = 0;
            int notAccepted = 0;
            String status;
            while (true) {
                int submitted = scheduler.submitIdleWorkers();
                assertThat(submitted).isLessThanOrEqualTo(1);
                assertThat(scheduler.activeWorkers()).isLessThanOrEqualTo(1);
                if (submitted == 1) {
                    accepted++;
                } else {
                    notAccepted++;
                }
                while (scheduler.activeWorkers() > 0 && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                status = jdbcTemplate.queryForObject("SELECT status FROM outbox_events", String.class);
                if ("PUBLISHED".equals(status) || System.nanoTime() >= deadline) {
                    break;
                }
                Thread.sleep(10);   // 다음 polling
            }
            assertThat(status).as("accepted=%d notAccepted=%d", accepted, notAccepted)
                    .isEqualTo("PUBLISHED");   // 프로필 없음: HTTP 없이 Skipped
            assertThat(scheduler.activeWorkers()).isZero();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*)::int FROM outbox_events WHERE retry_count = 0 AND last_error IS NULL "
                            + "AND published_at IS NOT NULL AND claim_token IS NULL", Integer.class)).isOne();
            assertThat(jdbcTemplate.queryForObject("SELECT count(*)::int FROM monthly_pattern_snapshots", Integer.class))
                    .isZero();
        }
    }
}
