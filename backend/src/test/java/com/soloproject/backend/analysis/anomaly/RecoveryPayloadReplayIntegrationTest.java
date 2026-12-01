package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongConsumer;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxRelay;

/**
 * 오래된 업무 payload를 그대로 다시 실행해도 안전한가 (P5 5-8 M3, 구현 전 확보 승인 항목). 처리기는 현재 원장을 다시 읽으므로
 * 삭제·수정·추가 적재·새 정상 이벤트·늦은 복구에서도 복구 체인이 오류 없이 끝나고, 원래 영향 범위는 줄어들지 않는다.
 */
class RecoveryPayloadReplayIntegrationTest extends RecoveryTestSupport {

    private long manualRow(long u, String date, String category, long amount) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, row_fingerprint)
                VALUES (?, 'MANUAL', ?, 'Cafe', 'cafe', ?, 'EXPENSE', ?, 'VARIABLE', 'DEFAULT', ?) RETURNING id""", Long.class,
                u, LocalDate.parse(date), amount, category, UUID.randomUUID().toString().replace("-", "").repeat(2));
    }

    /** 수동 거래의 CLASSIFY가 DEAD가 된 뒤 데이터를 바꾸고 복구를 끝까지 돌린다 */
    private UUID replay(long u, long tx, LongConsumer change, OutboxRelay relay) {
        long e0 = classifyEvent(u, tx);
        sw.failClassify = true;
        runUntilDead(relay, e0);
        sw.failClassify = false;
        UUID root = eventId(e0);
        sweepOnce();
        change.accept(tx);
        clock.set(row(root).nextAttemptAt().plus(Duration.ofMinutes(1)));
        assertThat(sweepOnce().started()).isEqualTo(1);
        drainAll(relay);
        assertThat(row(root).status()).as("root status").isEqualTo("COMPLETED");
        for (long id : chain(root)) {
            assertThat(status(id)).as("chain event %d", id).isEqualTo("PUBLISHED");
        }
        return root;
    }

    @Test
    void deletedEditedMovedTransactionsAndLaterImportsReplaySafely() {
        OutboxRelay relay = fullRelay();
        long u1 = analysedUser("d@example.com");
        long t1 = manualRow(u1, "2019-08-20", "Food", 3000);
        replay(u1, t1, tx -> jdbcTemplate.update("""
                UPDATE transactions SET deleted_at = now(), is_excluded = TRUE, exclusion_reason = 'MANUAL_DELETED',
                       version = version + 1 WHERE id = ?""", tx), relay);                // 원래 거래 삭제
        long u2 = analysedUser("m@example.com");
        long t2 = manualRow(u2, "2019-08-20", "Food", 3000);
        replay(u2, t2, tx -> jdbcTemplate.update("UPDATE transactions SET amount_krw = 999999, version = version + 1 "
                + "WHERE id = ?", tx), relay);                                            // 금액 수정
        long u3 = analysedUser("c@example.com");
        long t3 = manualRow(u3, "2019-08-20", "Food", 3000);
        replay(u3, t3, tx -> jdbcTemplate.update("UPDATE transactions SET transacted_on = DATE '2019-09-03', "
                + "category = 'Travel', version = version + 1 WHERE id = ?", tx), relay); // 날짜·카테고리 변경
        long u4 = analysedUser("i@example.com");
        long t4 = manualRow(u4, "2019-08-20", "Food", 3000);
        replay(u4, t4, tx -> {
            long imp = importBatch(u4);
            row(u4, "2019-08-21", "Food", 4000, "VARIABLE", imp);                        // 이후 추가 CSV
        }, relay);
    }

    @Test
    void aNewerNormalEventForTheSameTransactionAndALateRecoveryAfterCompletedAnalysisAreHarmless() {
        OutboxRelay relay = fullRelay();
        long u = analysedUser("n@example.com");
        long t = manualRow(u, "2019-08-20", "Food", 3000);
        replay(u, t, tx -> {
            classifyEvent(u, tx);                                                        // 같은 거래의 새 정상 이벤트
            drainAll(relay);                                                             // 분석이 먼저 끝난 뒤 늦은 복구
        }, relay);
        assertThat(count("SELECT count(*) FROM outbox_events WHERE status = 'DEAD' AND user_id = ?", u)).isEqualTo(1);
    }

    @Test
    void theOriginalAffectedScopeIsStillRecomputedByTheReplayedAnomalyStage() {
        OutboxRelay relay = fullRelay();
        long u = analysedUser("a@example.com");
        List<Long> travel = series(u, "2019-05-01", 12, "Travel");                       // 다른 카테고리 영향 키
        long e0 = record(u, OutboxEventType.AnomalyCheckRequested, java.util.Map.of("trigger", "USER_OVERRIDE",
                "transaction_ids", List.of(), "affected", List.of(affected("Travel", "2019-05-03"))));
        sw.failAnomaly = true;
        runUntilDead(relay, e0);
        sw.failAnomaly = false;
        UUID root = eventId(e0);
        sweepOnce();
        clock.set(row(root).nextAttemptAt());
        sweepOnce();
        DETECTOR.requests.clear();
        drainAll(relay);
        Set<Long> targets = new HashSet<>();
        DETECTOR.requests.forEach(r -> r.get("targets").forEach(x -> targets.add(x.get("transaction_id").longValue())));
        assertThat(targets).isNotEmpty().isSubsetOf(travel);                             // 원래 영향 범위를 줄이지 않고 다시 판정
        assertThat(targets).containsAll(travel.subList(3, travel.size()));   // 영향 키 날짜 이후 같은 카테고리 (§3.C)
        assertThat(row(root).status()).isEqualTo("COMPLETED");
    }
}
