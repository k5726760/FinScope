package com.soloproject.backend.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.support.PostgresIntegrationTest;

/**
 * 관측 일수 정의(SPEC §3.B, SCHEMA §3)와 기준 기간 경계 (P8-D). 기대값은 날짜를 하나씩 모으는 독립 계산이다.
 */
class ObservedDaysIntegrationTest extends PostgresIntegrationTest {

    private static final LocalDate START = LocalDate.of(2026, 7, 1);
    private static final LocalDate END = LocalDate.of(2026, 9, 30);

    @Autowired
    private LedgerQueries ledger;

    private long userId;
    private long otherUserId;

    @BeforeEach
    void users() {
        userId = user("observed-a@example.com");
        otherUserId = user("observed-b@example.com");
    }

    private long user(String email) {
        return jdbcTemplate.queryForObject("INSERT INTO users (email, password_hash, role) "
                + "VALUES (?, '$2a$10$x', 'ROLE_USER') RETURNING id", Long.class, email);
    }

    private void tx(long user, String source, LocalDate day, boolean income, boolean deleted) {
        jdbcTemplate.update("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, is_excluded, exclusion_reason, deleted_at,
                    row_fingerprint)
                VALUES (?, ?, ?, 'x', 'x', 1000, ?, ?, ?, ?, ?, ?, ?, ?)""", user, source, day,
                income ? "INCOME" : "EXPENSE", income ? "Paycheck" : "Groceries", income ? null : "VARIABLE",
                income ? null : "DEFAULT", deleted, deleted ? "MANUAL_DELETED" : null,
                deleted ? Timestamp.from(Instant.parse("2026-10-01T00:00:00Z")) : null, hash());
    }

    private void manual(LocalDate day) {
        tx(userId, "MANUAL", day, false, false);
    }

    private void coverage(long user, String status, LocalDate from, LocalDate to) {
        jdbcTemplate.update("""
                INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status,
                    period_start, period_end) VALUES (?, 'DOMESTIC_CARD', 'f.csv', ?, 'f.csv', ?, ?, ?)""",
                user, hash(), status, from, to);
    }

    private static String hash() {
        return UUID.randomUUID().toString().replace("-", "").repeat(2);
    }

    private int observed() {
        return ledger.observedDays(userId, START, END);
    }

    @Test
    void firstAndLastDayCountButNeighborsOutsideDoNot() {
        manual(START.minusDays(1));
        manual(END.plusDays(1));
        assertThat(observed()).isZero();

        manual(START);
        assertThat(observed()).isEqualTo(1);
        manual(END);
        assertThat(observed()).isEqualTo(2);
        manual(END);                                                    // 같은 날은 한 번
        assertThat(observed()).isEqualTo(2);
        assertThat(ledger.observedDays(userId, START, START)).isEqualTo(1);
        assertThat(ledger.observedDays(userId, START.plusDays(1), END.minusDays(1))).isZero();
    }

    @Test
    void incomeCountsButDeletedCsvRowsAndOtherUsersDoNot() {
        tx(userId, "MANUAL", START.plusDays(3), true, false);           // 수입도 관측한 날이다
        tx(userId, "MANUAL", START.plusDays(4), false, true);           // 삭제
        tx(userId, "CSV", START.plusDays(5), false, false);             // CSV 거래일은 수집 기간으로만 센다
        tx(otherUserId, "MANUAL", START.plusDays(6), false, false);
        coverage(otherUserId, "COMPLETED", START, END);
        assertThat(observed()).isEqualTo(1);
    }

    @Test
    void importPeriodsAcrossBothBoundsAreClippedAndOverlapsCountOnce() {
        coverage(userId, "COMPLETED", START.minusMonths(1), START.plusDays(9));    // 기간 안은 10일
        coverage(userId, "COMPLETED", START.plusDays(5), START.plusDays(14));      // 겹침 5일 + 새 5일
        coverage(userId, "COMPLETED", END.minusDays(2), END.plusMonths(1));        // 기간 안은 3일
        coverage(userId, "FAILED", START.plusDays(20), START.plusDays(40));
        manual(START.plusDays(7));                                                 // 이미 수집 기간 안
        manual(START.plusDays(15));                                                // 수집 기간 바로 다음 날
        manual(START.minusDays(3));
        assertThat(observed()).isEqualTo(10 + 5 + 3 + 1);
    }

    @Test
    void noLedgerDataIsZeroAndCoverageCheckStillSeesAllManualDays() {
        assertThat(observed()).isZero();
        manual(START.minusYears(2));
        assertThat(observed()).isZero();
        // 수집 기간 확대 판단은 기준 기간과 무관하게 모든 수동 거래일을 본다
        LocalDate old = START.minusYears(2);
        assertThat(ledger.coverageExpandedBy(userId, old, old)).isFalse();
        assertThat(ledger.coverageExpandedBy(userId, old, old.plusDays(1))).isTrue();
    }

    @Test
    void randomLedgersMatchDayByDayCount() {
        Random rng = new Random(20261229);
        List<String> mismatches = new ArrayList<>();
        for (int round = 0; round < 20; round++) {
            long u = user("observed-r" + round + "@example.com");
            Set<LocalDate> days = new TreeSet<>();
            for (int i = 0; i < 40; i++) {
                LocalDate day = START.minusDays(60).plusDays(rng.nextInt(220));
                boolean deleted = rng.nextInt(5) == 0;
                tx(u, "MANUAL", day, rng.nextBoolean(), deleted);
                if (!deleted) {
                    days.add(day);
                }
            }
            for (int i = rng.nextInt(4); i > 0; i--) {
                LocalDate from = START.minusDays(60).plusDays(rng.nextInt(200));
                LocalDate to = from.plusDays(rng.nextInt(30));
                coverage(u, "COMPLETED", from, to);
                from.datesUntil(to.plusDays(1)).forEach(days::add);
            }
            for (int i = 0; i < 10; i++) {
                LocalDate from = START.minusDays(40).plusDays(rng.nextInt(120));
                LocalDate to = from.plusDays(rng.nextInt(60));
                long expected = days.stream().filter(d -> !d.isBefore(from) && !d.isAfter(to)).count();
                int actual = ledger.observedDays(u, from, to);
                if (actual != expected) {
                    mismatches.add(round + " " + from + "~" + to + " " + actual + "/" + expected);
                }
            }
        }
        assertThat(mismatches).isEmpty();
    }
}
