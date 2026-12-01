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
import org.springframework.test.context.TestPropertySource;

import com.soloproject.backend.support.PostgresIntegrationTest;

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
    @TestPropertySource(properties = {"app.outbox.relay.enabled=true", "app.outbox.relay.poll-interval=1h"})
    class Enabled extends PostgresIntegrationTest {

        @Autowired
        private OutboxRelayScheduler scheduler;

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
            assertThat(scheduler.submitIdleWorkers()).isLessThanOrEqualTo(1);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (scheduler.activeWorkers() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(jdbcTemplate.queryForObject("SELECT status FROM outbox_events", String.class))
                    .isEqualTo("PUBLISHED");   // 프로필 없음: HTTP 없이 Skipped
            assertThat(jdbcTemplate.queryForObject("SELECT count(*)::int FROM monthly_pattern_snapshots", Integer.class))
                    .isZero();
        }
    }
}
