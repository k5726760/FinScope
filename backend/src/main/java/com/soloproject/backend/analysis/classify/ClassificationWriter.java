package com.soloproject.backend.analysis.classify;

import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.soloproject.backend.analysis.classify.ClassificationInput.Row;
import com.soloproject.backend.analytics.client.dto.ClassificationResponse;
import com.soloproject.backend.outbox.ClaimedEvent;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.StageOutcome;
import com.soloproject.backend.user.UserRepository;

/**
 * CLASSIFY 결과 저장 (P5 5-4, SPEC §3.0 결과별 저장 조건). relay의 저장 트랜잭션 안에서, outbox 행의 소유를 확인한 뒤에만 부른다.
 * <ol>
 *   <li>① users {@code FOR NO KEY UPDATE} → ledger_version이 prepare 때와 같아야 한다.</li>
 *   <li>③ 대상 거래를 id 순으로 {@code FOR UPDATE} → 존재·소유·version·적격·삭제·확정 여부가 prepare 때와 같아야 한다.</li>
 *   <li>하나라도 다르면 아무것도 저장하지 않고 {@link StageOutcome.Reschedule} (부분 저장 없음).</li>
 *   <li>결과가 저장값과 다른 행만 JDBC batch UPDATE({@code WHERE version = ? AND is_user_overridden = FALSE}). 하나라도 1건이 아니면
 *       예외로 전체 롤백.</li>
 *   <li>바뀐 행이 있으면 ledger_version +1 (이벤트당 1회). analysis_version·프로필 버전은 바꾸지 않는다.</li>
 *   <li>항상 다음 단계 {@code AnomalyCheckRequested}를 돌려준다 (결과가 같거나 대상이 없어도).</li>
 * </ol>
 * 이 트랜잭션에서는 JPA 엔티티를 읽지 않으므로 영속성 컨텍스트와 어긋날 행이 없다.
 */
@Component
public class ClassificationWriter {

    private final JdbcTemplate jdbc;
    private final UserRepository users;
    private final Clock clock;

    public ClassificationWriter(JdbcTemplate jdbc, UserRepository users, Clock clock) {
        this.jdbc = jdbc;
        this.users = users;
        this.clock = clock;
    }

    /** 저장할 변경 한 건 */
    record Change(Row before, ClassificationResponse.Result result, boolean clearAnomaly) {
    }

    StageOutcome apply(ClaimedEvent event, ClassificationInput input, ClassificationResults results) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("ClassificationWriter.apply needs the relay save transaction");
        }
        long userId = event.userId();
        users.lockForLedgerUpdate(userId).orElseThrow(() -> new IllegalStateException("user missing"));      // ①
        if (users.ledgerVersion(userId) != input.snapshotLedgerVersion()) {
            return new StageOutcome.Reschedule("LEDGER_VERSION_CHANGED");
        }
        if (!input.targets().isEmpty() && !sameAsSnapshot(userId, input.targets())) {                        // ③
            return new StageOutcome.Reschedule("TRANSACTION_VERSION_CHANGED");
        }
        if (results.byId().size() != input.targets().size()
                || !input.targets().stream().allMatch(t -> results.byId().containsKey(t.id()))) {
            throw new IllegalStateException("classification results do not cover the targets");
        }

        List<Change> changes = new ArrayList<>();
        for (Row t : input.targets()) {
            ClassificationResponse.Result r = results.byId().get(t.id());
            boolean clearAnomaly = !"VARIABLE".equals(r.expenseType()) && (t.anomaly() || t.anomalyResultPresent());
            boolean same = r.expenseType().equals(t.expenseType())
                    && r.classificationReason().equals(t.classificationReason())
                    && Objects.equals(r.billingDay(), t.billingDay());
            if (!same || clearAnomaly) {
                changes.add(new Change(t, r, clearAnomaly));
            }
        }
        long ledgerAfter = input.snapshotLedgerVersion();
        if (!changes.isEmpty()) {
            update(userId, changes);
            users.incrementLedgerVersion(userId);
            ledgerAfter++;
        }
        return StageOutcome.completedWith(next(event, input, changes, ledgerAfter));
    }

    /** 대상 행을 id 순으로 잠그고 prepare 스냅샷과 같은지 확인한다 */
    private boolean sameAsSnapshot(long userId, List<Row> targets) {
        Long[] ids = targets.stream().map(Row::id).sorted().toArray(Long[]::new);
        Map<Long, long[]> now = new HashMap<>();
        jdbc.query(con -> {
            PreparedStatement ps = con.prepareStatement("SELECT t.id, t.version, t.is_user_overridden, "
                    + "(" + ClassificationInputReader.CLASSIFIABLE + ") AS ok FROM transactions t "
                    + "WHERE t.user_id = ? AND t.id = ANY(?) ORDER BY t.id FOR UPDATE");
            ps.setLong(1, userId);
            Array arr = con.createArrayOf("bigint", ids);
            ps.setArray(2, arr);
            return ps;
        }, rs -> {
            now.put(rs.getLong(1), new long[] {rs.getLong(2), rs.getBoolean(3) ? 1 : 0, rs.getBoolean(4) ? 1 : 0});
        });
        for (Row t : targets) {
            long[] v = now.get(t.id());
            if (v == null || v[0] != t.version() || v[1] != 0 || v[2] != 1) {
                return false;   // 없어짐·다른 사용자·버전 변경·확정됨·삭제 또는 부적격
            }
        }
        return true;
    }

    private void update(long userId, List<Change> changes) {
        Timestamp now = Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS));
        List<Object[]> args = new ArrayList<>();
        for (Change c : changes) {
            args.add(new Object[] {c.result().expenseType(), c.result().classificationReason(), c.result().billingDay(),
                    c.clearAnomaly(), c.clearAnomaly(), c.clearAnomaly(), now, c.before().id(), userId,
                    c.before().version()});
        }
        int[] counts = jdbc.batchUpdate("""
                UPDATE transactions
                   SET expense_type = ?, classification_reason = ?, billing_day = ?,
                       is_anomaly = CASE WHEN ? THEN FALSE ELSE is_anomaly END,
                       anomaly_reason = CASE WHEN ? THEN NULL ELSE anomaly_reason END,
                       anomaly_score = CASE WHEN ? THEN NULL ELSE anomaly_score END,
                       version = version + 1, updated_at = ?
                 WHERE id = ? AND user_id = ? AND version = ? AND is_user_overridden = FALSE AND deleted_at IS NULL
                """, args);
        boolean unknown = false;
        for (int n : counts) {
            if (n == java.sql.Statement.SUCCESS_NO_INFO) {
                unknown = true;
            } else if (n != 1) {
                throw new IllegalStateException("classification update affected " + n + " rows");
            }
        }
        if (unknown) {   // 드라이버가 건수를 주지 않으면 결과 버전으로 다시 센다
            Long[] ids = changes.stream().map(c -> c.before().id()).toArray(Long[]::new);
            Integer updated = jdbc.query(con -> {
                PreparedStatement ps = con.prepareStatement(
                        "SELECT count(*)::int FROM transactions WHERE user_id = ? AND id = ANY(?) AND updated_at = ?");
                ps.setLong(1, userId);
                ps.setArray(2, con.createArrayOf("bigint", ids));
                ps.setTimestamp(3, now);
                return ps;
            }, rs -> rs.next() ? rs.getInt(1) : 0);
            if (updated == null || updated != changes.size()) {
                throw new IllegalStateException("classification update count mismatch");
            }
        }
    }

    /**
     * 다음 단계 이벤트 (D8). 원래 영향 정보를 그대로 넘기고, 분류 때문에 VARIABLE 여부가 바뀐 거래의 (category, date)와 id를 더한다.
     * CSV 새 행의 id는 import_id로 찾으므로 넣지 않는다(수만 건 방지).
     */
    private StageOutcome.NextEvent next(ClaimedEvent event, ClassificationInput input, List<Change> changes,
                                        long ledgerAfter) {
        ClassificationInput.Source src = input.source();
        Set<Long> ids = new TreeSet<>(src.transactionIds());
        Set<Map<String, String>> affected = new LinkedHashSet<>(src.affected());
        for (Change c : changes) {
            boolean wasVariable = "VARIABLE".equals(c.before().expenseType());
            boolean isVariable = "VARIABLE".equals(c.result().expenseType());
            boolean fromThisImport = src.importId() != null && src.importId().equals(c.before().importId());
            if (!fromThisImport) {
                ids.add(c.before().id());
            }
            if (wasVariable != isVariable || c.clearAnomaly()) {
                Map<String, String> m = new LinkedHashMap<>();
                m.put("category", c.before().category());
                m.put("date", c.before().transactedOn().toString());
                affected.add(m);
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("trigger", "CLASSIFIED");
        payload.put("source_trigger", src.trigger());
        payload.put("source_event_id", event.eventId().toString());
        payload.put("transaction_ids", List.copyOf(ids));
        payload.put("affected", List.copyOf(affected));
        if (src.importId() != null) {
            payload.put("import_id", src.importId());
        }
        payload.putAll(src.csv());
        payload.put("classified_ledger_version", ledgerAfter);   // 진단용. 5-5는 현재 버전을 다시 읽는다
        return new StageOutcome.NextEvent(OutboxEventType.AnomalyCheckRequested, event.aggregateType(),
                event.aggregateId(), payload);
    }
}
