package com.soloproject.backend.analysis.anomaly;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.soloproject.backend.analysis.anomaly.AnomalyInput.Row;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionResponse;
import com.soloproject.backend.outbox.ClaimedEvent;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.StageOutcome;
import com.soloproject.backend.user.UserRepository;

/**
 * ANOMALY 결과 저장 (P5 5-5, SPEC §3.0 결과별 저장 조건·잠금 순서, §3.C). relay 저장 트랜잭션 안에서 outbox 행의 소유를 확인한
 * <b>뒤에만</b> 부른다(⓪은 relay).
 * <ol>
 *   <li>① users {@code FOR NO KEY UPDATE} → ledger_version이 prepare 때와 같아야 한다.</li>
 *   <li>③ 대상 거래의 존재·소유·version·적격 여부를 읽는다(일반 SELECT, K8). 하나라도 다르면 아무것도 저장하지 않고
 *       {@link StageOutcome.Reschedule}. 거래를 바꾸는 모든 경로(수동 등록·수정·삭제·확정, CSV 적재·환불, CLASSIFY·ANOMALY 저장)가
 *       users를 먼저 같은 강도로 잠그므로, 이 잠금을 쥔 동안 그 사용자의 거래 행은 바뀌지 않는다. 그래도 UPDATE 조건에서
 *       소유·version·적격을 다시 검사한다.</li>
 *   <li>판정 필드(is_anomaly·anomaly_reason·anomaly_score, 점수는 값 비교)가 저장값과 다른 행만 {@code unnest} 일괄 UPDATE
 *       (K4): anomaly_checked_at = now, version + 1. {@code RETURNING id} 집합이 예정한 id 집합과 정확히 같지 않으면 예외로 전체 롤백.
 *       같으면 쓰지 않는다(K2: anomaly_checked_at은 마지막으로 판정 결과가 바뀐 시각).</li>
 *   <li>바뀐 행이 있으면 analysis_version +1 (이벤트당 1회, K1). ledger_version·프로필 버전은 바꾸지 않는다.</li>
 *   <li>④ 이번 저장에서 정상 → 이상이 된 거래 중 거래일이 [balance_as_of − 6일, balance_as_of]이면 알림(프로필이 있을 때만, K9).</li>
 *   <li>항상 다음 단계 {@code ForecastRequested}를 돌려준다(결과가 같거나 대상이 없어도). 재예약·실패면 기록하지 않는다.</li>
 * </ol>
 * 이 트랜잭션에서는 JPA 엔티티를 읽지 않으므로 영속성 컨텍스트와 어긋날 행이 없다.
 */
@Component
public class AnomalyWriter {

    private static final Logger log = LoggerFactory.getLogger(AnomalyWriter.class);
    static final String BASELINE_TOO_LARGE = "BASELINE_TOO_LARGE";
    /** 한 UPDATE 문장에 넣는 최대 행 수 (모두 같은 트랜잭션) */
    static final int UPDATE_CHUNK = 10_000;
    static final int ALERT_DAYS_BEFORE = 6;

    private final JdbcTemplate jdbc;
    private final UserRepository users;
    private final AnomalyAlertWriter alerts;
    private final Clock clock;

    public AnomalyWriter(JdbcTemplate jdbc, UserRepository users, AnomalyAlertWriter alerts, Clock clock) {
        this.jdbc = jdbc;
        this.users = users;
        this.alerts = alerts;
        this.clock = clock;
    }

    /** 저장할 판정 한 건 */
    record Change(long id, long expectedVersion, boolean anomaly, String reason, BigDecimal score) {
    }

    /** 지금 저장된 값 */
    record Current(long version, boolean eligible, boolean anomaly, String reason, BigDecimal score) {
    }

    /** 새 판정이 저장값과 다른가 (점수는 compareTo, null 안전) */
    static boolean differs(boolean curAnomaly, String curReason, BigDecimal curScore, boolean anomaly, String reason,
                           BigDecimal score) {
        if (curAnomaly != anomaly || !Objects.equals(curReason, reason)) {
            return true;
        }
        if (curScore == null || score == null) {
            return curScore != score;
        }
        return curScore.compareTo(score) != 0;
    }

    StageOutcome apply(ClaimedEvent event, AnomalyInput input, AnomalyResults results) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("AnomalyWriter.apply needs the relay save transaction");
        }
        long userId = event.userId();
        users.lockForLedgerUpdate(userId).orElseThrow(() -> new IllegalStateException("user missing"));      // ①
        if (users.ledgerVersion(userId) != input.ledgerVersion()) {
            return new StageOutcome.Reschedule("LEDGER_VERSION_CHANGED");
        }
        Map<Long, Current> now = input.targets().isEmpty() ? Map.of() : current(userId, input.targets());    // ③
        for (Row t : input.targets()) {
            Current c = now.get(t.id());
            if (c == null || c.version() != t.version() || !c.eligible()) {
                return new StageOutcome.Reschedule("TRANSACTION_VERSION_CHANGED");
            }
        }
        for (Row t : input.targets()) {
            boolean big = input.tooLarge().contains(t.id());
            if (big == results.byId().containsKey(t.id())) {
                throw new IllegalStateException("anomaly results do not cover the targets");
            }
        }
        if (results.byId().size() != input.targets().size() - input.tooLarge().size()) {
            throw new IllegalStateException("anomaly results contain unexpected transactions");
        }

        List<Change> changes = new ArrayList<>();
        List<Row> newlyAnomalous = new ArrayList<>();
        Map<Long, BigDecimal> scores = new HashMap<>();
        for (Row t : input.targets()) {
            Current c = now.get(t.id());
            boolean anomaly;
            String reason;
            BigDecimal score;
            if (input.tooLarge().contains(t.id())) {
                anomaly = false;
                reason = BASELINE_TOO_LARGE;
                score = null;
            } else {
                AnomalyDetectionResponse.Result r = results.byId().get(t.id());
                anomaly = r.isAnomaly();
                reason = r.anomalyReason();
                score = r.anomalyScore();
            }
            if (differs(c.anomaly(), c.reason(), c.score(), anomaly, reason, score)) {
                changes.add(new Change(t.id(), t.version(), anomaly, reason, score));
                if (anomaly && !c.anomaly()) {
                    newlyAnomalous.add(t);
                    scores.put(t.id(), score);
                }
            }
        }
        Instant at = clock.instant().truncatedTo(ChronoUnit.MICROS);
        long analysisAfter = input.analysisVersion();
        if (!changes.isEmpty()) {
            updateExactly(userId, changes, at);
            if (users.incrementAnalysisVersion(userId) != 1) {
                throw new IllegalStateException("analysis_version update failed");
            }
        }
        analysisAfter = users.analysisVersion(userId);
        int created = newlyAnomalous.isEmpty() ? 0 : alerts(userId, newlyAnomalous, scores, at);               // ④
        if (!input.tooLarge().isEmpty()) {
            log.warn("anomaly baseline too large eventId={} userId={} count={}", event.eventId(), userId,
                    input.tooLarge().size());
        }
        log.info("anomaly saved eventId={} targets={} changed={} newlyAnomalous={} alerts={}", event.eventId(),
                input.targets().size(), changes.size(), newlyAnomalous.size(), created);
        return StageOutcome.completedWith(next(event, input, changes.size(), analysisAfter));
    }

    private Map<Long, Current> current(long userId, List<Row> targets) {
        Long[] ids = targets.stream().map(Row::id).toArray(Long[]::new);
        Map<Long, Current> out = new HashMap<>();
        jdbc.query(con -> {
            PreparedStatement ps = con.prepareStatement("SELECT t.id, t.version, (" + AnomalyInputReader.ELIGIBLE
                    + ") AS ok, t.is_anomaly, t.anomaly_reason, t.anomaly_score FROM transactions t "
                    + "WHERE t.user_id = ? AND t.id = ANY(?)");
            ps.setLong(1, userId);
            ps.setArray(2, con.createArrayOf("bigint", ids));
            return ps;
        }, rs -> {
            out.put(rs.getLong(1), new Current(rs.getLong(2), rs.getBoolean(3), rs.getBoolean(4), rs.getString(5),
                    rs.getBigDecimal(6)));
        });
        return out;
    }

    /**
     * unnest 일괄 UPDATE (K4). 바뀌는 행만 받는다. 배열 길이가 같고 id가 겹치지 않아야 하며, 실제로 바뀐 id 집합
     * ({@code RETURNING id})이 예정한 집합과 정확히 같지 않으면 예외(호출한 저장 트랜잭션 전체 롤백). 여러 문장이 되어도 한 트랜잭션이다.
     */
    void updateExactly(long userId, List<Change> changes, Instant at) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("updateExactly needs a transaction");
        }
        Set<Long> expected = new HashSet<>();
        for (Change c : changes) {
            if (!expected.add(c.id())) {
                throw new IllegalArgumentException("duplicate transaction id in anomaly update");
            }
            if (c.anomaly() != "Z_SCORE".equals(c.reason())) {
                throw new IllegalArgumentException("is_anomaly must match anomaly_reason Z_SCORE");
            }
        }
        Set<Long> returned = new HashSet<>();
        Timestamp ts = Timestamp.from(at);
        for (int from = 0; from < changes.size(); from += UPDATE_CHUNK) {
            List<Change> part = changes.subList(from, Math.min(changes.size(), from + UPDATE_CHUNK));
            int n = part.size();
            Long[] ids = new Long[n];
            Long[] versions = new Long[n];
            Boolean[] flags = new Boolean[n];
            String[] reasons = new String[n];
            BigDecimal[] scores = new BigDecimal[n];
            for (int i = 0; i < n; i++) {
                Change c = part.get(i);
                ids[i] = c.id();
                versions[i] = c.expectedVersion();
                flags[i] = c.anomaly();
                reasons[i] = c.reason();
                scores[i] = c.score();
            }
            if (ids.length != versions.length || ids.length != flags.length || ids.length != reasons.length
                    || ids.length != scores.length) {
                throw new IllegalStateException("anomaly update arrays differ in length");
            }
            jdbc.query(con -> {
                PreparedStatement ps = con.prepareStatement("""
                        UPDATE transactions t
                           SET is_anomaly = u.is_anomaly, anomaly_reason = u.reason, anomaly_score = u.score,
                               anomaly_checked_at = ?, version = t.version + 1, updated_at = ?
                          FROM unnest(?::bigint[], ?::bigint[], ?::boolean[], ?::text[], ?::numeric[])
                               AS u(id, version, is_anomaly, reason, score)
                         WHERE t.id = u.id AND t.user_id = ? AND t.version = u.version AND\s""" + AnomalyInputReader.ELIGIBLE
                        + " RETURNING t.id");
                ps.setTimestamp(1, ts);
                ps.setTimestamp(2, ts);
                ps.setArray(3, con.createArrayOf("bigint", ids));
                ps.setArray(4, con.createArrayOf("bigint", versions));
                ps.setArray(5, con.createArrayOf("boolean", flags));
                ps.setArray(6, con.createArrayOf("text", reasons));
                ps.setArray(7, con.createArrayOf("numeric", scores));
                ps.setLong(8, userId);
                return ps;
            }, rs -> {
                if (!returned.add(rs.getLong(1))) {
                    throw new IllegalStateException("anomaly update returned a row twice");
                }
            });
        }
        if (!returned.equals(expected)) {
            throw new IllegalStateException("anomaly update changed " + returned.size() + " of " + expected.size()
                    + " rows");
        }
    }

    /** 새 이상 지출 알림 (프로필이 없으면 기준일이 없으므로 만들지 않는다, SPEC §3.0 프로필 등록 전) */
    private int alerts(long userId, List<Row> newlyAnomalous, Map<Long, BigDecimal> scores, Instant at) {
        // ② 프로필: users를 잠근 뒤 읽는다. 프로필 생성·수정은 users FOR SHARE를 먼저 잡으므로 이 트랜잭션이 끝날 때까지 바뀌지 않는다
        List<LocalDate> asOf = jdbc.queryForList("SELECT balance_as_of FROM financial_profiles WHERE user_id = ?",
                LocalDate.class, userId);
        if (asOf.isEmpty()) {
            return 0;
        }
        LocalDate end = asOf.getFirst();
        LocalDate start = end.minusDays(ALERT_DAYS_BEFORE);
        int created = 0;
        for (Row t : newlyAnomalous) {
            if (!t.transactedOn().isBefore(start) && !t.transactedOn().isAfter(end)) {
                created += alerts.insert(new AnomalyAlertWriter.Alert(userId, t.id(), t.transactedOn(), t.category(),
                        t.amountKrw(), scores.get(t.id())), at);
            }
        }
        return created;
    }

    /** 다음 단계 이벤트. 진단용 버전은 다음 처리기가 현재 값으로 다시 읽는다 */
    private StageOutcome.NextEvent next(ClaimedEvent event, AnomalyInput input, int changed, long analysisAfter) {
        AnomalyInput.Source src = input.source();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("trigger", "ANOMALY_CHECKED");
        payload.put("source_trigger", src.sourceTrigger());
        payload.put("source_event_id", src.sourceEventId() != null ? src.sourceEventId() : event.eventId().toString());
        if (src.importId() != null) {
            payload.put("import_id", src.importId());
        }
        for (String k : List.of("coverage_expanded", "period_start", "period_end")) {
            if (src.csv().containsKey(k)) {
                payload.put(k, src.csv().get(k));
            }
        }
        payload.put("analyzed_ledger_version", input.ledgerVersion());
        payload.put("analysis_version_after", analysisAfter);
        payload.put("changed_count", changed);
        return new StageOutcome.NextEvent(OutboxEventType.ForecastRequested, event.aggregateType(), event.aggregateId(),
                payload);
    }
}
