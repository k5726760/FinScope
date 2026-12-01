package com.soloproject.backend.analysis.forecast;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.ServerSocket;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.AnalyticsException;
import com.soloproject.backend.analytics.client.AnalyticsFailureKind;
import com.soloproject.backend.analytics.client.AnalyticsProperties;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.outbox.OutboxEventType;

import tools.jackson.databind.JsonNode;

/**
 * {@link ForecastProvider} 테스트 공통 (테스트 전용 DB + WireMock 가짜 예측기, P5 5-7).
 */
abstract class ForecastProviderTestSupport extends ForecastTestSupport {

    @Autowired protected ForecastFallbackReader fallbackReader;
    @Autowired protected com.soloproject.backend.recovery.AnalysisIntegrityReader integrityReader;

    protected ForecastProvider provider(AnalyticsClient c, ForecastConfig.Limits limits) {
        return new ForecastProvider(reader, fallbackReader, pending, c, limits, jsonMapper, clock, transactionManager,
                integrityReader);
    }

    protected ForecastProvider provider(AnalyticsClient c) {
        return provider(c, new ForecastConfig.Limits(20000, 8_000_000));
    }

    protected ForecastProvider provider() {
        return provider(client);
    }

    protected static ForecastView available(ForecastOutcome o) {
        assertThat(o).isInstanceOf(ForecastOutcome.Available.class);
        return ((ForecastOutcome.Available) o).view();
    }

    protected static ForecastOutcome.UnavailableReason unavailable(ForecastOutcome o) {
        assertThat(o).isInstanceOf(ForecastOutcome.Unavailable.class);
        return ((ForecastOutcome.Unavailable) o).reason();
    }

    protected static ErrorCode apiError(Runnable r) {
        try {
            r.run();
        } catch (ApiException e) {
            return e.errorCode();
        }
        throw new AssertionError("expected ApiException");
    }

    /** 기본 사용자: 2019-10-15 기준, 07~09 수집 */
    protected long basicUser(String email) {
        long u = user(email);
        profile(u, "2019-10-15");
        coverage(u, "2019-07-01", "2019-09-30");
        row(u, "2019-07-05", "Rent", 500_000, "FIXED", false);
        row(u, "2019-09-05", "Rent", 520_000, "FIXED", false);
        row(u, "2019-08-10", "Food", 12_345, "VARIABLE", false);
        row(u, "2019-08-11", "Party", 900_000, "VARIABLE", true);
        row(u, "2019-09-20", "Misc", 5_000, "UNCLASSIFIED", false);
        return u;
    }

    protected long snapshotRow(long u, String month, String asOf, long[] versions, Instant generated, boolean v4,
                               String schedule) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO monthly_pattern_snapshots (user_id, target_month, as_of_date, ledger_version, analysis_version,
                    profile_version, fixed_monthly_total, variable_daily_average, predicted_monthly_expense, fixed_schedule,
                    anomaly_total, basis_months, observed_days, low_confidence, analytics_version, generated_at,
                    long_term_monthly_expense, coverage_ratio)
                VALUES (?, ?, ?, ?, ?, ?, 520000, 189.67, 525880, ?::jsonb, 900000, 3, 92, FALSE, 'rules-v4.1', ?, ?, ?)
                RETURNING id""", Long.class, u, LocalDate.parse(month + "-01"), LocalDate.parse(asOf), versions[0],
                versions[1], versions[2], schedule, Timestamp.from(generated), v4 ? 525_774L : null,
                v4 ? new BigDecimal("1.00") : null);
    }

    protected long snapshotRow(long u, String month, Instant generated) {
        return snapshotRow(u, month, month + "-10", new long[] {0, 0, 0}, generated, true,
                "[{\"name\":\"Rent\",\"amount\":520000,\"billing_day\":5}]");
    }

    protected void openCircuit(HttpAnalyticsClient c) {
        c.circuitBreaker().transitionToOpenState();
    }

    /** 조회 부작용 검사용: 바뀔 수 있는 모든 테이블의 행 전체 */
    protected String dump() {
        StringBuilder b = new StringBuilder();
        for (String t : List.of("users", "financial_profiles", "transactions", "monthly_pattern_snapshots", "alerts",
                "outbox_events", "import_batches", "idempotency_keys")) {
            b.append(t).append(jdbcTemplate.queryForList("SELECT * FROM " + t + " ORDER BY 1")).append('\n');
        }
        return b.toString();
    }

    protected long analysisEvent(long u, OutboxEventType type) {
        UUID id = tx.execute(s -> recorder.record(u, "TRANSACTION", u, type, Map.of("trigger", "MANUAL_CREATED")));
        return jdbcTemplate.queryForObject("SELECT id FROM outbox_events WHERE event_id = ?", Long.class, id);
    }

}
