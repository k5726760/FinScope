package com.soloproject.backend.analysis.forecast;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.soloproject.backend.analysis.anomaly.AnomalyAlertWriter;

/**
 * 기존 이상 지출의 누락 알림 보강 (P5 5-6 F8·F10, SPEC §3.0 프로필 등록 전 / §3.C 알림 범위).
 * 현재 상태만 보고 HTTP·예측 결과와 무관하다: 지금 {@code is_anomaly = true}인 판정 대상 VARIABLE 거래 중 거래일이
 * [기준일 − 6일, 기준일](7개 달력 날짜)이고 아직 이상 지출 알림이 없는 것. {@link AnomalyAlertWriter}로 넣으므로 거래당 1건이다.
 * 기존 알림은 지우거나 바꾸지 않는다.
 * <p>
 * 부르는 쪽: 프로필 최초 등록·기준일 변경 트랜잭션(ProfileService), FORECAST apply. 둘 다 users를 잠근 뒤,
 * 끝나지 않은 분석 단계가 없을 때만 부른다({@link PendingAnalysis}) — 오래된 판정으로 알림을 만들지 않기 위해서다.
 */
@Component
public class AnomalyAlertBackfill {

    static final int DAYS_BEFORE = 6;

    private final JdbcTemplate jdbc;
    private final AnomalyAlertWriter alerts;

    public AnomalyAlertBackfill(JdbcTemplate jdbc, AnomalyAlertWriter alerts) {
        this.jdbc = jdbc;
        this.alerts = alerts;
    }

    private record Candidate(long id, LocalDate date, String category, long amount, BigDecimal score) {
    }

    /** @return 새로 만든 알림 수 */
    public int fill(long userId, LocalDate asOf, Instant now) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("AnomalyAlertBackfill.fill needs a transaction");
        }
        List<Candidate> list = jdbc.query("""
                SELECT t.id, t.transacted_on, t.category, t.amount_krw, t.anomaly_score FROM transactions t
                 WHERE t.user_id = ? AND t.is_anomaly AND t.tx_type = 'EXPENSE' AND t.entry_kind = 'NORMAL'
                   AND t.is_excluded = FALSE AND t.deleted_at IS NULL AND t.expense_type = 'VARIABLE'
                   AND t.transacted_on BETWEEN ? AND ?
                   AND NOT EXISTS (SELECT 1 FROM alerts a WHERE a.transaction_id = t.id AND a.alert_type = 'ANOMALY_DETECTED')
                 ORDER BY t.id""", (rs, n) -> new Candidate(rs.getLong(1), rs.getObject(2, LocalDate.class),
                rs.getString(3), rs.getLong(4), rs.getBigDecimal(5)), userId,
                Date.valueOf(asOf.minusDays(DAYS_BEFORE)), Date.valueOf(asOf));
        int created = 0;
        for (Candidate c : list) {
            created += alerts.insert(new AnomalyAlertWriter.Alert(userId, c.id(), c.date(), c.category(), c.amount(),
                    c.score()), now);
        }
        return created;
    }
}
