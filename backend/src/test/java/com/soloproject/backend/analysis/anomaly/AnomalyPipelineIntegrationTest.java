package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.importbatch.ImportBatchRepository;
import com.soloproject.backend.importbatch.ImportFileStorage;
import com.soloproject.backend.importbatch.ImportWorker;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.transaction.PatchFields;
import com.soloproject.backend.transaction.dto.CreateTransactionRequest;

/**
 * 실제 원장 변경(수동 등록·수정·삭제·분류 확정, CSV 적재·환불)을 차례로 일으키고 CLASSIFY → ANOMALY를 끝까지 처리한 뒤, 저장된 판정이
 * 현재 원장 전체를 처음부터 다시 계산한 결과와 같은지 본다 (점진 계산 = 전체 재계산). FORECAST 처리기는 없으므로(5-6)
 * {@code ForecastRequested}는 PENDING으로 남는다. 판정은 WireMock 가짜(정확한 정수 연산)이고, 실제 Python 비교는 측정 테스트에서 한다.
 */
class AnomalyPipelineIntegrationTest extends AnomalyTestSupport {

    @Autowired private ImportWorker importWorker;
    @Autowired private ImportFileStorage storage;
    @Autowired private ImportBatchRepository imports;

    private long create(long u, String date, String desc, long amount, String category) {
        return transactionService.create(u, UUID.randomUUID().toString(),
                new CreateTransactionRequest(LocalDate.parse(date), desc, amount, "EXPENSE", category, null)).transactionId();
    }

    private long version(long id) {
        return (Long) tx(id).get("version");
    }

    private void processAll() {
        OutboxRelay relay = relay(classifier(), handler());
        drain(relay);
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type <> 'ForecastRequested' "
                + "AND status <> 'PUBLISHED'")).isZero();
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE status = 'DEAD'")).isZero();
    }

    private void assertEqualsFullRecompute(long u) {
        Map<Long, Judgement> expected = fullRecompute(u);
        assertThat(expected).isNotEmpty();
        for (Map.Entry<Long, Judgement> e : expected.entrySet()) {
            assertThat(stored(e.getKey())).as("tx %d", e.getKey()).isEqualTo(e.getValue().stored());
        }
        // 판정 대상이 아닌 행에 이상 지출이 남아 있지 않다
        assertThat(count("""
                SELECT count(*)::int FROM transactions WHERE user_id = ? AND is_anomaly
                   AND NOT (tx_type = 'EXPENSE' AND entry_kind = 'NORMAL' AND is_excluded = FALSE
                            AND expense_type = 'VARIABLE')""", u)).isZero();
    }

    @Test
    void incrementalPipelineEqualsAFullRecomputeAfterEveryKindOfLedgerChange() throws Exception {
        long u = user("pipe@example.com");
        profile(u, "2026-11-25");
        List<Long> base = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            base.add(create(u, LocalDate.parse("2026-07-01").plusDays(i * 7L).toString(), "shop " + i, 10000 + 700L * (i % 5),
                    "Restaurants"));
        }
        long big = create(u, "2026-11-20", "party", 90000, "Restaurants");
        long utility = create(u, "2026-08-05", "power", 50000, "Utilities");
        processAll();
        assertEqualsFullRecompute(u);
        assertThat(tx(big).get("is_anomaly")).isEqualTo(true);
        assertThat(tx(utility).get("expense_type")).isEqualTo("FIXED");
        assertThat(count("SELECT count(*)::int FROM alerts WHERE transaction_id = ?", big)).isEqualTo(1);
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'ForecastRequested'")).isPositive();

        // 금액 수정: 기준 분포가 바뀌어 이후 거래가 다시 판정된다
        transactionService.update(u, base.get(2), version(base.get(2)),
                PatchFields.parse(jsonMapper.readTree("{\"amount\":200000}")));
        processAll();
        assertEqualsFullRecompute(u);

        // 날짜·카테고리 수정: 변경 전·후 둘 다
        transactionService.update(u, base.get(5), version(base.get(5)),
                PatchFields.parse(jsonMapper.readTree("{\"transactedOn\":\"2026-09-10\",\"category\":\"Groceries\"}")));
        processAll();
        assertEqualsFullRecompute(u);

        // 삭제
        transactionService.delete(u, base.get(8), null);
        processAll();
        assertEqualsFullRecompute(u);

        // 분류 확정: VARIABLE → FIXED, FIXED → VARIABLE
        transactionService.confirmExpenseType(u, base.get(10), version(base.get(10)), "FIXED", false);
        transactionService.confirmExpenseType(u, utility, version(utility), "VARIABLE", false);
        processAll();
        assertEqualsFullRecompute(u);
        assertThat(tx(utility).get("anomaly_checked_at")).isNotNull();   // 확정 VARIABLE도 판정한다

        // CSV 적재 + 같은 파일 안의 전액 취소(환불 매칭 → 원거래 집계 제외)
        StringBuilder csv = new StringBuilder("이용일자,카드명,가맹점명,이용금액,업종,취소여부\n");
        for (int i = 0; i < 6; i++) {
            csv.append("2026-11-").append(String.format("%02d", 1 + i)).append(",카드A,식당").append(i).append(",")
                    .append(11000 + 300 * i).append(",일반음식점,N\n");
        }
        csv.append("2026-11-10,카드A,가게,30000,일반음식점,N\n2026-11-12,카드A,가게,-30000,일반음식점,Y\n");
        String file = storage.write(csv.toString().getBytes(StandardCharsets.UTF_8));
        imports.insertPending(u, "DOMESTIC_CARD", "f.csv", "c".repeat(64), null, file, clock.instant());
        importWorker.drain();
        storage.deleteQuietly(file);
        processAll();
        assertEqualsFullRecompute(u);
        Map<String, Object> original = jdbcTemplate.queryForMap("""
                SELECT is_excluded, exclusion_reason, is_anomaly FROM transactions
                 WHERE user_id = ? AND description = '가게' AND entry_kind = 'NORMAL'""", u);
        assertThat(original).containsEntry("is_excluded", true).containsEntry("exclusion_reason", "REFUND_MATCHED")
                .containsEntry("is_anomaly", false);
        assertThat(count("SELECT count(*)::int FROM transactions WHERE user_id = ? AND source = 'CSV' "
                + "AND expense_type = 'VARIABLE' AND anomaly_checked_at IS NULL AND is_excluded = FALSE", u)).isZero();
        assertThat(count("SELECT count(*)::int FROM alerts WHERE transaction_id = ?", big)).isEqualTo(1);   // 중복 없음
    }
}
