package com.soloproject.backend.maintenance;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;

import com.soloproject.backend.support.MutableClock;
import com.soloproject.backend.support.PostgresIntegrationTest;

/** 유지보수 작업 통합 테스트 공통 (테스트 전용 DB, 직접 만든 가짜 행만) */
@Import(MutableClock.Config.class)
abstract class MaintenanceTestSupport extends PostgresIntegrationTest {

    static final Instant T0 = Instant.parse("2026-11-27T19:00:00Z");   // 04:00 KST

    @Autowired protected MutableClock clock;
    @Autowired protected PlatformTransactionManager transactionManager;

    @BeforeEach
    void resetClock() {
        clock.set(T0);
    }

    protected long user(String email) {
        return jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES (?, 'x', 'ROLE_USER') RETURNING id", Long.class,
                email);
    }

    protected void profile(long userId, String asOf) {
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday)
                VALUES (?, 1000000, ?, 'MONTHLY', 3000000, 25)""", userId, LocalDate.parse(asOf));
    }

    /** 2019 전체 수집 기간 */
    protected void coverage(long userId) {
        jdbcTemplate.update("""
                INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status,
                    period_start, period_end, exchange_rate)
                VALUES (?, 'KAGGLE_SAMPLE', 'f.csv', ?, 'f.csv', 'COMPLETED', DATE '2019-01-01', DATE '2019-12-31', 1345)""",
                userId, UUID.randomUUID().toString().replace("-", "").repeat(2));
    }

    /** 대상 월 스냅샷 (V4 값 포함). versions = 지금 버전이면 최신 */
    protected void snapshot(long userId, String month, String asOf, long ledger, long analysis, long profile,
                            Instant generated, boolean v4, String schedule) {
        jdbcTemplate.update("""
                INSERT INTO monthly_pattern_snapshots (user_id, target_month, as_of_date, ledger_version, analysis_version,
                    profile_version, fixed_monthly_total, variable_daily_average, predicted_monthly_expense, fixed_schedule,
                    anomaly_total, basis_months, observed_days, low_confidence, analytics_version, generated_at,
                    long_term_monthly_expense, coverage_ratio)
                VALUES (?, ?, ?, ?, ?, ?, 0, 10.00, 310, ?::jsonb, 0, 3, 92, FALSE, 'rules-v4.1', ?, ?, ?)""",
                userId, LocalDate.parse(month + "-01"), LocalDate.parse(asOf), ledger, analysis, profile, schedule,
                Timestamp.from(generated), v4 ? 305L : null, v4 ? new java.math.BigDecimal("1.00") : null);
    }

    protected void snapshot(long userId, String month, String asOf, Instant generated) {
        snapshot(userId, month, asOf, 0, 0, 0, generated, true, "[]");
    }

    protected UUID event(long userId, String type, String status, String payload) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status,
                    claim_token, locked_until, last_error, published_at, created_at, next_retry_at)
                VALUES (?, 'TRANSACTION', 1, ?, ?, ?::jsonb, ?, CASE WHEN ? = 'PROCESSING' THEN gen_random_uuid() END,
                    CASE WHEN ? = 'PROCESSING' THEN ?::timestamptz END, CASE WHEN ? = 'DEAD' THEN 'SERVER_ERROR:500' END,
                    CASE WHEN ? = 'PUBLISHED' THEN ?::timestamptz END, ?, ?)""",
                id, userId, type, payload, status, status, status, Timestamp.from(T0.plusSeconds(120)), status, status,
                Timestamp.from(clock.instant()), Timestamp.from(clock.instant()), Timestamp.from(clock.instant()));
        return id;
    }

    protected int count(String sql, Object... args) {
        return jdbcTemplate.queryForObject(sql, Integer.class, args);
    }
}
