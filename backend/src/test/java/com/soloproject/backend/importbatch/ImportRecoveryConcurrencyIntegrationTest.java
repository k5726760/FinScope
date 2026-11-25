package com.soloproject.backend.importbatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import com.soloproject.backend.ingestion.IngestionNormalizer;
import com.soloproject.backend.ingestion.KaggleSampleCsvAdapter;
import com.soloproject.backend.ingestion.NormalizedImport;

import tools.jackson.databind.JsonNode;

/**
 * 장애 복구·선점·동시성 (SPEC §2.5 ④, §2.6, AGENTS §2, §9.3). 강제 종료는 적재 트랜잭션 안에서 예외를 던져 재현한다
 * (예외 주입 방식, 2026-11-25 승인). 동시성 테스트이므로 @Transactional 롤백 테스트를 쓰지 않는다.
 */
@Import(ImportRecoveryConcurrencyIntegrationTest.FaultConfig.class)
class ImportRecoveryConcurrencyIntegrationTest extends ImportTestSupport {

    /** 남은 횟수만큼 COMPLETED 직전에 예외를 던진다 (-1이면 계속) */
    static final AtomicInteger FAILURES_LEFT = new AtomicInteger();
    static final AtomicInteger HOOK_CALLS = new AtomicInteger();

    @TestConfiguration
    static class FaultConfig {
        @Bean
        ImportLoadHook faultInjectingHook() {
            return importId -> {
                HOOK_CALLS.incrementAndGet();
                int left = FAILURES_LEFT.get();
                if (left != 0) {
                    if (left > 0) {
                        FAILURES_LEFT.decrementAndGet();
                    }
                    throw new IllegalStateException("injected crash before COMPLETED");
                }
            };
        }
    }

    @Autowired
    private ImportLoader loader;

    @Autowired
    private ImportProperties properties;

    @AfterEach
    void resetFaults() {
        FAILURES_LEFT.set(0);
        HOOK_CALLS.set(0);
    }

    private Map3 state(long importId) {
        return jdbcTemplate.queryForObject("SELECT status, attempt_count, claim_token IS NOT NULL FROM import_batches "
                + "WHERE id = ?", (rs, n) -> new Map3(rs.getString(1), rs.getInt(2), rs.getBoolean(3)), importId);
    }

    private record Map3(String status, int attempts, boolean claimed) {
    }

    private long upload(String token, byte[] file) {
        Res r = uploadCard(token, UUID.randomUUID().toString(), "f.csv", file);
        assertThat(r.status()).isEqualTo(202);
        return r.json().get("importId").asLong();
    }

    private Duration pastLease() {
        return properties.lease().plusSeconds(1);
    }

    @Test
    void crashMidLoadLeavesNothingAndLeaseExpiryReloadsFromScratch() {
        String token = login("r@example.com");
        long userId = userId("r@example.com");
        JsonNode earlier = processCard(token, card("2026-11-10,카드A,가게,-7000,일반음식점,Y"));   // 미매칭 경고 1건
        long version = ledgerVersion(userId);
        int events = outboxCount(userId);
        int txs = txCount(userId);

        FAILURES_LEFT.set(1);
        long id = upload(token, card("2026-11-02,카드A,가게,7000,일반음식점,N", "2026-11-03,카드A,다른가게,500,주유소,N"));
        assertThat(worker.processNext()).isTrue();
        // 전부 롤백: 거래·환불 연결·버전·이벤트·다른 import의 경고 그대로, import는 PROCESSING (강제 종료와 같은 상태)
        assertThat(txCount(userId)).isEqualTo(txs);
        assertThat(ledgerVersion(userId)).isEqualTo(version);
        assertThat(outboxCount(userId)).isEqualTo(events);
        assertThat(view(token, earlier.get("importId").asLong()).get("warnings")).hasSize(1);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions WHERE user_id = ? "
                + "AND exclusion_reason = 'REFUND_MATCHED'", Long.class, userId)).isZero();
        assertThat(state(id)).isEqualTo(new Map3("PROCESSING", 1, true));

        assertThat(worker.processNext()).isFalse();                 // 선점 만료 전에는 아무도 가져가지 않는다
        clock.advance(pastLease());
        assertThat(worker.processNext()).isTrue();                  // 다른 워커(같은 코드)가 처음부터 다시 적재
        assertThat(state(id)).isEqualTo(new Map3("COMPLETED", 2, false));
        assertThat(txCount(userId)).isEqualTo(txs + 2);
        assertThat(view(token, earlier.get("importId").asLong()).get("warnings").isEmpty()).isTrue();
        assertThat(ledgerVersion(userId)).isEqualTo(version + 1);
        assertThat(outboxCount(userId)).isEqualTo(events + 1);
    }

    @Test
    void lateWorkerThatLostItsClaimWritesNothing() {
        String token = login("r@example.com");
        long userId = userId("r@example.com");
        long id = upload(token, card("2026-11-02,카드A,가게,7000,일반음식점,N"));
        ImportBatchRepository.Claimed stale = worker.claim().orElseThrow();   // 워커 A가 선점하고 멈춤
        clock.advance(pastLease());
        assertThat(worker.processNext()).isTrue();                            // 워커 B가 다시 선점해 완료
        assertThat(state(id).status()).isEqualTo("COMPLETED");
        long version = ledgerVersion(userId);
        int events = outboxCount(userId);

        worker.process(stale);                                                // A가 늦게 적재 시도
        NormalizedImport n = IngestionNormalizer.normalize(userId, new KaggleSampleCsvAdapter().parse(
                kaggle("1/1/2018,Late,1,debit,Shopping,X")), new java.math.BigDecimal("1345"),
                java.time.LocalDate.of(2026, 11, 25));
        assertThatThrownBy(() -> loader.load(stale, n)).isInstanceOf(LostClaimException.class);
        assertThat(txCount(userId)).isEqualTo(1);
        assertThat(ledgerVersion(userId)).isEqualTo(version);
        assertThat(outboxCount(userId)).isEqualTo(events);
        assertThat(state(id)).isEqualTo(new Map3("COMPLETED", 2, false));
    }

    @Test
    void thirdAttemptStillLoadsFourthClaimFailsWithMaxAttempts() {
        String token = login("r@example.com");
        long id = upload(token, card("2026-11-02,카드A,가게,7000,일반음식점,N"));
        FAILURES_LEFT.set(-1);
        for (int attempt = 1; attempt <= properties.maxAttempts(); attempt++) {
            assertThat(worker.processNext()).isTrue();
            assertThat(state(id)).isEqualTo(new Map3("PROCESSING", attempt, true));
            clock.advance(pastLease());
        }
        assertThat(HOOK_CALLS.get()).isEqualTo(3);                   // 1·2·3번째 선점은 실제로 적재를 시도
        assertThat(worker.processNext()).isTrue();                   // 4번째 선점
        assertThat(HOOK_CALLS.get()).isEqualTo(3);                   // 적재하지 않음
        JsonNode v = view(token, id);
        assertThat(v.get("status").asString()).isEqualTo("FAILED");
        assertThat(v.get("errorMessage").asString()).isEqualTo("MAX_ATTEMPTS_EXCEEDED");
        assertThat(state(id)).isEqualTo(new Map3("FAILED", 4, false));
        assertThat(txCount(userId("r@example.com"))).isZero();
    }

    @Test
    void tenConcurrentUploadsAcceptOnlyOne() {
        String token = login("c@example.com");
        List<Integer> statuses = concurrently(10, i -> uploadCard(token, UUID.randomUUID().toString(), "f" + i + ".csv",
                card("2026-11-0" + (i % 9 + 1) + ",카드A,가게" + i + ",1000,주유소,N")).status());
        assertThat(statuses).filteredOn(s -> s == 202).hasSize(1);
        assertThat(statuses).filteredOn(s -> s == 409).hasSize(9);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM import_batches", Long.class)).isEqualTo(1);
        java.io.File[] files = java.nio.file.Path.of(properties.storageDir()).toFile().listFiles();
        assertThat(files).isNotNull();
        long referenced = java.util.Arrays.stream(files).filter(f -> jdbcTemplate.queryForObject(
                "SELECT count(*) FROM import_batches WHERE file_path = ?", Long.class, f.getName()) > 0).count();
        assertThat(referenced).isEqualTo(1);
        assertThat(files.length - referenced).as("거부된 업로드의 파일은 남지 않음").isZero();
    }

    @Test
    void sameKeyConcurrentUploadsGetSameImport() {
        String token = login("c@example.com");
        String key = UUID.randomUUID().toString();
        byte[] file = card("2026-11-01,카드A,가게,1000,주유소,N");
        List<Res> results = concurrently(2, i -> uploadCard(token, key, "f.csv", file));
        assertThat(results).extracting(Res::status).containsOnly(202);
        assertThat(results).extracting(r -> r.json().get("importId").asLong()).containsOnly(
                results.getFirst().json().get("importId").asLong());
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM import_batches", Long.class)).isEqualTo(1);
    }

    @Test
    void concurrentWorkersLoadEachImportOnce() {
        String[] users = {"w1@example.com", "w2@example.com", "w3@example.com", "w4@example.com"};
        for (String u : users) {
            upload(login(u), card("2026-11-01,카드A,가게,1000,주유소,N", "2026-11-02,카드A,가게,2000,주유소,N"));
        }
        concurrently(3, i -> worker.drain());
        for (String u : users) {
            long uid = userId(u);
            assertThat(txCount(uid)).as(u).isEqualTo(2);
            assertThat(outboxCount(uid)).as(u).isEqualTo(1);
            assertThat(ledgerVersion(uid)).as(u).isEqualTo(1);
        }
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM import_batches WHERE status = 'COMPLETED' "
                + "AND attempt_count = 1", Long.class)).isEqualTo(users.length);
    }

    /**
     * P3 적재 트랜잭션(⓪ import 행 → ① users FOR NO KEY UPDATE)과 P2 쓰기(수동 등록 1건, 수동 수정 1건)를 같은 사용자에 대해
     * 동시에 반복해도 교착 상태가 없다. 게이트로 겹침을 보장하는 회귀 테스트와 같은 사용자의 수동 등록 동시 요청은
     * UserLockConcurrencyIntegrationTest가 맡는다 (FK KEY SHARE → users 잠금 승격 교착 수정, 2026-11-25).
     */
    @Test
    void importLoadAndP2WritesForSameUserDoNotDeadlock() {
        String token = login("d@example.com");
        long userId = userId("d@example.com");
        Res seed = postJson("/api/v1/me/transactions", json("transactedOn", "2026-11-01", "description", "수정 대상",
                "amount", 1000, "txType", "EXPENSE", "category", "Groceries"), "Authorization", bearer(token),
                "Idempotency-Key", UUID.randomUUID().toString());
        long editId = seed.json().get("transaction").get("id").asLong();
        Long deadlocksBefore = jdbcTemplate.queryForObject(
                "SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()", Long.class);
        for (int round = 0; round < 20; round++) {
            List<String> rows = new java.util.ArrayList<>();
            for (int i = 0; i < 200; i++) {
                rows.add("2026-10-" + String.format("%02d", i % 28 + 1) + ",카드A,가게" + round + "_" + i + ",1000,주유소,N");
            }
            upload(token, card(rows.toArray(String[]::new)));
            long version = get("/api/v1/me/transactions/" + editId, "Authorization", bearer(token)).json()
                    .get("version").asLong();
            int r = round;
            List<Integer> results = concurrently(3, i -> switch (i) {
                case 0 -> {
                    worker.drain();
                    yield 0;
                }
                case 1 -> postJson("/api/v1/me/transactions", json("transactedOn", "2026-11-01", "description",
                        "현금" + r, "amount", 1000, "txType", "EXPENSE", "category", "Groceries"),
                        "Authorization", bearer(token), "Idempotency-Key", UUID.randomUUID().toString()).status();
                default -> patchJson("/api/v1/me/transactions/" + editId, json("amount", 2000 + r),
                        "Authorization", bearer(token), "If-Match", "\"" + version + "\"").status();
            });
            assertThat(results.get(1)).as("create round " + r).isEqualTo(201);
            assertThat(results.get(2)).as("patch round " + r).isEqualTo(200);
        }
        assertThat(txCount(userId)).isEqualTo(1 + 20 * 200 + 20);
        assertThat(ledgerVersion(userId)).isEqualTo(1 + 20 * 3);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM import_batches WHERE status = 'COMPLETED' "
                + "AND attempt_count = 1", Long.class)).isEqualTo(20);
        Long deadlocksAfter = jdbcTemplate.queryForObject(
                "SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()", Long.class);
        assertThat(deadlocksAfter).isEqualTo(deadlocksBefore);
    }
}
