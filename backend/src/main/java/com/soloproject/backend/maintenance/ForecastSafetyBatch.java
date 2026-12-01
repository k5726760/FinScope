package com.soloproject.backend.maintenance;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.analysis.forecast.AnomalyAlertBackfill;
import com.soloproject.backend.analysis.forecast.ForecastFallbackReader;
import com.soloproject.backend.analysis.forecast.ForecastInput;
import com.soloproject.backend.analysis.forecast.ForecastView;
import com.soloproject.backend.analysis.forecast.PendingAnalysis;
import com.soloproject.backend.analysis.forecast.SnapshotSelector;
import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.ledger.LedgerQueries;
import com.soloproject.backend.outbox.OutboxEventRecorder;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.recovery.AnalysisIntegrityReader;
import com.soloproject.backend.user.UserRepository;

/**
 * 매일 04:00 KST 안전 배치 (SPEC §4, P5 5-8 M7·M8·N5) + 이상 지출 알림 보강(5-8 §11). HTTP를 부르지 않는다.
 * <h2>안전 배치 대상 (상태 기준)</h2>
 * 프로필이 있고, 현재 대상 월 스냅샷이 없거나·무효(V4 이전 NULL 포함)·세 버전 불일치·기준일 불일치·생성 후 28일 이상이며,
 * 관측 30일 이상, 같은 사용자의 PENDING·PROCESSING 이벤트 없음, 미완료 복구 행·미발견 DEAD 없음(분석 미해결·FORECAST 실패를
 * 안전 배치로 우회하지 않는다), 같은 대상 월·기준일·세 버전의 SAFETY_BATCH를 최근 28일 안에 만들지 않은 사용자.
 * 기존 35일 폴백 유효기간은 바꾸지 않는다. 놓친 실행은 다시 재생하지 않고 다음 실행이 현재 상태로 판단한다.
 * <h2>기아 방지</h2>
 * 커서를 저장하지 않고 실행 날짜로 정한 시작 user_id부터 user_id keyset으로 페이지를 읽어 한 바퀴 돈다(검사 상한까지).
 * 제외 조건은 가능한 한 SQL(LIMIT 이전)에 넣고, 개별 검사(관측 일수·반복 방지)에서 빠지면 다음 후보로 계속 간다.
 * 앞쪽 사용자가 계속 제외돼도 시작점이 날마다 바뀌므로 뒤쪽 사용자가 영구히 빠지지 않는다.
 * <h2>재검증 (5-8 보완 B)</h2>
 * SQL 열만으로 최신·유효해 보이는 스냅샷도 고정비 일정 JSON·값 범위 때문에 5-7 선택기에서 무효일 수 있다. 이런 사용자는
 * 별도 후보 목록({@link #REVALIDATION_CANDIDATES})으로 검사 상한의 1/4까지 먼저 돌며 {@link SnapshotSelector} 판정을 그대로 쓴다.
 * 남은 상한은 1차 후보가 쓴다. 두 목록 모두 같은 날짜 기반 순환 시작점·keyset을 쓰고, 생성 상한은 합쳐서 지킨다.
 * <h2>잠금</h2>
 * 사용자별 짧은 트랜잭션: ① users {@code FOR NO KEY UPDATE}(다른 안전 배치·원장 변경·프로필 트랜잭션과 하나씩) → ② 프로필
 * {@code FOR SHARE} → 조건 재확인 → ④ 알림·이벤트 INSERT.
 */
@Component
public class ForecastSafetyBatch {

    private static final Logger log = LoggerFactory.getLogger(ForecastSafetyBatch.class);
    public static final Duration AGED = Duration.ofDays(28);
    public static final Duration REPEAT_WINDOW = Duration.ofDays(28);
    static final int MIN_OBSERVED_DAYS = 30;

    public record Limits(int inspect, int create, int page) {
    }

    public record RunResult(int inspected, int created, int skipped, int backfillUsers, int alertsCreated) {
    }

    private final JdbcTemplate jdbc;
    private final UserRepository users;
    private final OutboxEventRecorder recorder;
    private final AnalysisIntegrityReader integrity;
    private final PendingAnalysis pending;
    private final ForecastFallbackReader snapshots;
    private final LedgerQueries ledger;
    private final AnomalyAlertBackfill backfill;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final TransactionTemplate readOnly;

    public ForecastSafetyBatch(JdbcTemplate jdbc, UserRepository users, OutboxEventRecorder recorder,
                               AnalysisIntegrityReader integrity, PendingAnalysis pending, ForecastFallbackReader snapshots,
                               LedgerQueries ledger, AnomalyAlertBackfill backfill, Clock clock,
                               PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.users = users;
        this.recorder = recorder;
        this.integrity = integrity;
        this.pending = pending;
        this.snapshots = snapshots;
        this.ledger = ledger;
        this.backfill = backfill;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactionManager);
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
        this.readOnly.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /** 알림 보강 → 안전 배치 순서로 한 번 실행 */
    public RunResult runOnce(Limits limits, int backfillUserLimit, BooleanSupplier timeLeft) {
        int[] alerts = backfillAlerts(backfillUserLimit, limits.page(), timeLeft);
        int[] c = safetyBatch(limits, timeLeft);
        RunResult r = new RunResult(c[0], c[1], c[2], alerts[0], alerts[1]);
        log.info("safety batch inspected={} created={} skipped={} backfillUsers={} alertsCreated={}", r.inspected(),
                r.created(), r.skipped(), r.backfillUsers(), r.alertsCreated());
        return r;
    }

    /** 실행 날짜로 정한 시작점 (커서 저장 없이 날마다 다른 곳에서 시작한다) */
    long rotationStart(String table) {
        Long max = jdbc.queryForObject("SELECT COALESCE(max(user_id), 0) FROM " + table, Long.class);
        long day = LocalDate.ofInstant(clock.instant(), ZoneId.of(TimeConfig.BUSINESS_ZONE.getId())).toEpochDay();
        return max == null || max == 0 ? 0 : Math.floorMod(day * 2_654_435_761L, max + 1);
    }

    /** [start, ∞) 다음 [0, start) 순서로 keyset 페이지 (한 바퀴, 상한까지) */
    private List<Long> rotatingPage(String sql, long start, long after, boolean wrapped, int page, Object... args) {
        List<Object> params = new ArrayList<>(List.of(args));
        params.add(after);
        params.add(wrapped ? start : Long.MAX_VALUE);
        params.add(page);
        return jdbc.queryForList(sql + " AND x.user_id > ? AND x.user_id < ? ORDER BY x.user_id LIMIT ?", Long.class,
                params.toArray());
    }

    private interface Visitor {
        /** @return 0 = 건너뜀, 1 = 처리 */
        int visit(long userId);
    }

    private int[] scan(String table, String candidateSql, Object[] args, int inspectLimit, int doLimit, int page,
                       BooleanSupplier timeLeft, Visitor visitor) {
        long start = rotationStart(table);
        int inspected = 0;
        int done = 0;
        int skipped = 0;
        for (boolean wrapped : new boolean[] {false, true}) {
            long after = wrapped ? -1 : start - 1;
            while (inspected < inspectLimit && done < doLimit && timeLeft.getAsBoolean()) {
                List<Long> ids = rotatingPage(candidateSql, start, after, wrapped, page, args);
                if (ids.isEmpty()) {
                    break;
                }
                for (long id : ids) {
                    if (inspected >= inspectLimit || done >= doLimit || !timeLeft.getAsBoolean()) {
                        break;
                    }
                    inspected++;
                    after = id;
                    int r;
                    try {
                        r = visitor.visit(id);
                    } catch (RuntimeException e) {
                        log.warn("maintenance user step failed table={} type={}", table, e.getClass().getSimpleName());
                        r = 0;
                    }
                    if (r > 0) {
                        done += r;
                    } else {
                        skipped++;
                    }
                }
            }
        }
        return new int[] {inspected, done, skipped};
    }

    // ================================================================== 이상 지출 알림 보강

    static final String BACKFILL_CANDIDATES = """
            SELECT DISTINCT x.user_id FROM transactions x JOIN financial_profiles p ON p.user_id = x.user_id
             WHERE x.is_anomaly AND x.tx_type = 'EXPENSE' AND x.entry_kind = 'NORMAL' AND x.is_excluded = FALSE
               AND x.deleted_at IS NULL AND x.expense_type = 'VARIABLE'
               AND x.transacted_on BETWEEN p.balance_as_of - 6 AND p.balance_as_of
               AND NOT EXISTS (SELECT 1 FROM alerts a WHERE a.transaction_id = x.id AND a.alert_type = 'ANOMALY_DETECTED')
               AND NOT EXISTS (SELECT 1 FROM outbox_events e WHERE e.user_id = x.user_id
                                AND e.event_type IN ('ClassificationRequested', 'AnomalyCheckRequested')
                                AND e.status IN ('PENDING', 'PROCESSING'))""";

    /** @return [처리한 사용자 수, 새 알림 수] */
    int[] backfillAlerts(int userLimit, int page, BooleanSupplier timeLeft) {
        int[] alerts = {0};
        int[] c = scan("financial_profiles", BACKFILL_CANDIDATES, new Object[0], userLimit * 4, userLimit, page, timeLeft,
                userId -> {
                    Integer n = tx.execute(s -> {
                        users.lockForLedgerUpdate(userId).orElseThrow();                                           // ①
                        LocalDate asOf = jdbc.query("SELECT balance_as_of FROM financial_profiles WHERE user_id = ? "
                                + "FOR SHARE", (rs, i) -> rs.getObject(1, LocalDate.class), userId)
                                .stream().findFirst().orElse(null);                                                 // ②
                        // 분석 대기·미해결이면 과거 판정으로 알림을 만들지 않는다. FORECAST만 실패한 경우는 보강한다
                        if (asOf == null || pending.exists(userId) || integrity.state(userId).analysisUnresolved()) {
                            return -1;
                        }
                        return backfill.fill(userId, asOf, now());                                                  // ④
                    });
                    if (n == null || n < 0) {
                        return 0;
                    }
                    alerts[0] += n;
                    return 1;
                });
        return new int[] {c[1], alerts[0]};
    }

    // ================================================================== 안전 배치

    /** 공통 사전 제외(LIMIT 이전): 진행 중 이벤트, 미완료 복구, 미발견 DEAD */
    static final String SAFETY_BASE = "SELECT x.user_id FROM financial_profiles x JOIN users u ON u.id = x.user_id"
            + " WHERE NOT EXISTS (SELECT 1 FROM outbox_events e WHERE e.user_id = x.user_id"
            + "                    AND e.status IN ('PENDING', 'PROCESSING'))"
            + " AND NOT EXISTS (SELECT 1 FROM outbox_recoveries r WHERE r.user_id = x.user_id AND r.status <> 'COMPLETED')"
            + " AND NOT EXISTS (SELECT 1 FROM outbox_events d WHERE d.user_id = x.user_id AND "
            + AnalysisIntegrityReader.UNLINKED_DEAD + ")";

    /** SQL로 볼 수 있는 열만으로는 최신·유효해 보이는 현재 대상 월 스냅샷 (JSON 일정·값 범위는 보지 않는다) */
    static final String SNAPSHOT_LOOKS_CURRENT = "SELECT 1 FROM monthly_pattern_snapshots s WHERE s.user_id = x.user_id"
            + "   AND s.target_month = date_trunc('month', x.balance_as_of)::date AND s.as_of_date = x.balance_as_of"
            + "   AND s.ledger_version = u.ledger_version AND s.analysis_version = u.analysis_version"
            + "   AND s.profile_version = x.version AND s.long_term_monthly_expense IS NOT NULL"
            + "   AND s.coverage_ratio IS NOT NULL AND s.generated_at > ? AND s.generated_at <= ?";

    /** 1차 후보: SQL만으로 갱신 필요가 보이는 사용자 (스냅샷 없음·NULL·버전·기준일·28일) */
    static final String SAFETY_CANDIDATES = SAFETY_BASE + " AND NOT EXISTS (" + SNAPSHOT_LOOKS_CURRENT + ")";

    /**
     * 재검증 후보(5-8 보완 B): SQL로는 최신·유효해 보이지만 고정비 일정 JSON·값 범위 등 5-7 선택기만 보는 규칙으로 무효일 수 있는
     * 사용자. 잠금 없이 {@link #refreshReason}(= {@link SnapshotSelector})으로 먼저 보고, 갱신이 필요할 때만 잠금 트랜잭션에서
     * {@link #safetyUser}가 모든 조건을 다시 확인한다.
     */
    static final String REVALIDATION_CANDIDATES = SAFETY_BASE + " AND EXISTS (" + SNAPSHOT_LOOKS_CURRENT + ")";

    /** 재검증 몫: 검사 상한의 1/4(최소 1). 재검증 후보가 없으면 1차 후보가 상한 전체를 쓴다 */
    static int revalidationShare(int inspect) {
        return inspect <= 0 ? 0 : Math.max(1, inspect / 4);
    }

    private int[] safetyBatch(Limits limits, BooleanSupplier timeLeft) {
        Instant now = now();
        Object[] window = {Timestamp.from(now.minus(AGED)), Timestamp.from(now)};
        // 재검증을 먼저, 몫만큼만 돈다. 1차 후보가 많아도 재검증 후보가 굶지 않고, 재검증 후보가 없으면 1차 상한은 그대로다.
        int[] re = scan("financial_profiles", REVALIDATION_CANDIDATES, window, revalidationShare(limits.inspect()),
                limits.create(), limits.page(), timeLeft, userId -> {
                    if (!Boolean.TRUE.equals(readOnly.execute(s -> needsRefreshUnlocked(userId)))) {
                        return 0;   // 실제로 유효한 스냅샷: 잠그지 않고 넘어간다
                    }
                    return Boolean.TRUE.equals(tx.execute(s -> safetyUser(userId))) ? 1 : 0;
                });
        int[] first = scan("financial_profiles", SAFETY_CANDIDATES, window, limits.inspect() - re[0],
                limits.create() - re[1], limits.page(), timeLeft,
                userId -> Boolean.TRUE.equals(tx.execute(s -> safetyUser(userId))) ? 1 : 0);
        return new int[] {re[0] + first[0], re[1] + first[1], re[2] + first[2]};
    }

    /** 잠금 없는 사전 판단 (읽기 전용 REPEATABLE READ). 잘못 판단해도 {@link #safetyUser}가 잠금 뒤 다시 본다 */
    Boolean needsRefreshUnlocked(long userId) {
        Profile profile = jdbc.query("SELECT version, balance_as_of FROM financial_profiles WHERE user_id = ?",
                (rs, i) -> new Profile(rs.getLong(1), rs.getObject(2, LocalDate.class)), userId)
                .stream().findFirst().orElse(null);
        if (profile == null) {
            return false;
        }
        long[] v = jdbc.queryForObject("SELECT ledger_version, analysis_version FROM users WHERE id = ?",
                (rs, i) -> new long[] {rs.getLong(1), rs.getLong(2)}, userId);
        return refreshReason(userId, profile, new ForecastView.DataVersions(v[0], v[1], profile.version()), now()) != null;
    }

    private record Profile(long version, LocalDate balanceAsOf) {
    }

    /** 사용자 하나: 잠금 뒤 모든 조건을 다시 확인하고 필요하면 SAFETY_BATCH를 기록한다 */
    Boolean safetyUser(long userId) {
        users.lockForLedgerUpdate(userId).orElseThrow();                                                         // ①
        Profile profile = jdbc.query("SELECT version, balance_as_of FROM financial_profiles WHERE user_id = ? FOR SHARE",
                (rs, i) -> new Profile(rs.getLong(1), rs.getObject(2, LocalDate.class)), userId)
                .stream().findFirst().orElse(null);                                                              // ②
        if (profile == null || queued(userId) || recoveryOpen(userId)) {
            return false;
        }
        AnalysisIntegrityReader.State state = integrity.state(userId);
        if (state.analysisUnresolved() || state.forecastRecoveryOpen()) {
            return false;   // 미해결 분석·FORECAST 복구(미발견 DEAD 포함)를 안전 배치로 우회하지 않는다
        }
        ForecastInput.Period basis = ForecastInput.Period.of(profile.balanceAsOf(), 0);
        if (ledger.observedDays(userId, basis.basisStart(), basis.basisEnd()) < MIN_OBSERVED_DAYS) {
            return false;   // 매일 Skipped 이벤트를 만들지 않는다
        }
        long[] v = jdbc.queryForObject("SELECT ledger_version, analysis_version FROM users WHERE id = ?",
                (rs, i) -> new long[] {rs.getLong(1), rs.getLong(2)}, userId);
        ForecastView.DataVersions current = new ForecastView.DataVersions(v[0], v[1], profile.version());
        Instant now = now();
        String reason = refreshReason(userId, profile, current, now);
        if (reason == null) {
            return false;
        }
        YearMonth month = YearMonth.from(profile.balanceAsOf());
        if (recentlyRequested(userId, month, profile.balanceAsOf(), current, now)) {
            return false;   // 같은 상태로 28일 안에 이미 요청했다 (끝없이 반복하지 않는다)
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("trigger", "SAFETY_BATCH");
        payload.put("reason", reason);
        payload.put("target_month", month.toString());
        payload.put("as_of_date", profile.balanceAsOf().toString());
        payload.put("ledger_version", current.ledger());
        payload.put("analysis_version", current.analysis());
        payload.put("profile_version", current.profile());
        recorder.record(userId, "FINANCIAL_PROFILE", userId, OutboxEventType.ForecastRequested, payload);          // ④
        return true;
    }

    /** 현재 대상 월 스냅샷이 갱신이 필요한 이유 (필요 없으면 null). 5-7 선택기의 유효성 규칙을 그대로 쓴다 */
    String refreshReason(long userId, Profile profile, ForecastView.DataVersions current, Instant now) {
        YearMonth month = YearMonth.from(profile.balanceAsOf());
        SnapshotSelector.Candidate row = null;
        for (SnapshotSelector.Candidate c : snapshots.snapshots(userId, month)) {
            if (YearMonth.from(c.targetMonth()).equals(month)) {
                row = c;
            }
        }
        if (row == null) {
            return "SNAPSHOT_MISSING";
        }
        SnapshotSelector.Selection sel = SnapshotSelector.select(List.of(row), month, current, now);
        if (sel.chosen() == null) {   // JSON 일정·값 범위·V4 이전 NULL·35일 등 5-7 유효성 (재검증 후보도 여기서 걸린다)
            SnapshotSelector.Rejection why = sel.rejected().get(month);
            return why == SnapshotSelector.Rejection.EXPIRED ? "SNAPSHOT_AGED" : "SNAPSHOT_INVALID";
        }
        if (row.ledgerVersion() != current.ledger() || row.analysisVersion() != current.analysis()
                || row.profileVersion() != current.profile()) {
            return "VERSION_MISMATCH";
        }
        if (!row.asOfDate().equals(profile.balanceAsOf())) {
            return "AS_OF_CHANGED";
        }
        if (!row.generatedAt().isAfter(now.minus(AGED))) {
            return "SNAPSHOT_AGED";
        }
        return null;
    }

    private boolean queued(long userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM outbox_events WHERE user_id = ? "
                + "AND status IN ('PENDING', 'PROCESSING'))", Boolean.class, userId));
    }

    private boolean recoveryOpen(long userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM outbox_recoveries WHERE user_id = ? "
                + "AND status <> 'COMPLETED')", Boolean.class, userId));
    }

    /** 같은 대상 월·기준일·세 버전의 SAFETY_BATCH를 최근 28일 안에 만들었는가 (PUBLISHED 보관 30일 안이라 근거가 남는다) */
    private boolean recentlyRequested(long userId, YearMonth month, LocalDate asOf, ForecastView.DataVersions v,
                                      Instant now) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM outbox_events e WHERE e.user_id = ? AND e.event_type = 'ForecastRequested'
                   AND e.payload ->> 'trigger' = 'SAFETY_BATCH' AND e.payload ->> 'target_month' = ?
                   AND e.payload ->> 'as_of_date' = ? AND e.payload ->> 'ledger_version' = ?
                   AND e.payload ->> 'analysis_version' = ? AND e.payload ->> 'profile_version' = ?
                   AND e.created_at > ?)""", Boolean.class, userId, month.toString(), asOf.toString(),
                Long.toString(v.ledger()), Long.toString(v.analysis()), Long.toString(v.profile()),
                Timestamp.from(now.minus(REPEAT_WINDOW))));
    }
}
