package com.soloproject.backend.importbatch;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 통합 테스트 (PY Y3, 설계 §7.2 #15·#16·#17, SPEC §11.4): CSV 적재와 회원 탈퇴의 실제 경쟁.
 * <ul>
 *   <li>#15 적재 트랜잭션 진행 중(운영 확장 지점 {@link ImportLoadHook}에서 정지): 탈퇴는 ⓪ import 행 잠금에서 5초 대기 후
 *       {@code 503 RESOURCE_BUSY}·{@code Retry-After: 5}, 사용자·데이터·파일·감사 불변, 적재는 영향 없이 커밋. 대기는
 *       {@code pg_blocking_pids}로 확인한다. 풀린 뒤 탈퇴는 적재 결과까지 모두 지운다.</li>
 *   <li>#16 PENDING 업로드: 탈퇴가 행·파일을 지우고 워커가 선점할 것이 없다.</li>
 *   <li>#17 선점 뒤 읽기 전 탈퇴: 워커의 읽기가 실패해도 실패 기록 0행(로그만), 재시도 대상 없음, 데이터 재생성 없음.</li>
 * </ul>
 */
@Import(WithdrawalImportRaceY3IntegrationTest.PauseConfig.class)
class WithdrawalImportRaceY3IntegrationTest extends ImportTestSupport {

    private static final String PW = "Passw0rd!y3csv";

    static volatile boolean armed;
    static final AtomicLong LOADER_PID = new AtomicLong();
    static volatile CountDownLatch paused = new CountDownLatch(1);
    static volatile CountDownLatch release = new CountDownLatch(1);

    @TestConfiguration
    static class PauseConfig {
        @Bean
        ImportLoadHook pauseInsideLoadTransactionY3(JdbcTemplate jdbc) {
            return importId -> {
                if (!armed) {
                    return;
                }
                LOADER_PID.set(jdbc.queryForObject("SELECT pg_backend_pid()", Long.class));
                paused.countDown();
                try {
                    if (!release.await(60, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("release signal did not arrive");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            };
        }
    }

    private CompletableFuture<Integer> loader;

    @BeforeEach
    void arm() {
        armed = false;
        LOADER_PID.set(0);
        paused = new CountDownLatch(1);
        release = new CountDownLatch(1);
    }

    @AfterEach
    void disarm() throws Exception {
        armed = false;
        release.countDown();
        if (loader != null) {
            loader.get(30, TimeUnit.SECONDS);
        }
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                + "AND wait_event_type = 'Lock'", Long.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                + "AND state LIKE 'idle in transaction%' AND pid <> pg_backend_pid()", Long.class)).isZero();
    }

    private String verifiedToken(String email) {
        return signupVerifiedAndLogin(email, PW);
    }

    private Res withdraw(String token) {
        return postJson("/api/v1/me/withdrawal", json("currentPassword", PW), "Authorization", bearer(token));
    }

    private Map<String, Object> userRow(long id) {
        return jdbcTemplate.queryForMap("SELECT token_version, ledger_version, password_hash FROM users WHERE id = ?", id);
    }

    @Test
    void scenario15WithdrawalDuringACsvLoadIsResourceBusyAndChangesNothing() throws Exception {
        String email = "y3-load@example.com";
        String token = verifiedToken(email);
        long id = userId(email);
        Res r = uploadKaggle(token, UUID.randomUUID().toString(), "y3.csv",
                kaggle("1/1/2019,A,10,debit,Shopping,X", "1/2/2019,B,20,debit,Shopping,X"), "1345");
        assertThat(r.status()).isEqualTo(202);
        String file = jdbcTemplate.queryForObject("SELECT file_path FROM import_batches WHERE user_id = ?", String.class, id);
        armed = true;
        loader = CompletableFuture.supplyAsync(this::drain);
        assertThat(paused.await(30, TimeUnit.SECONDS)).isTrue();
        Map<String, Object> before = userRow(id);

        CompletableFuture<Res> busyF = CompletableFuture.supplyAsync(() -> withdraw(token));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (jdbcTemplate.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                + "AND wait_event_type = 'Lock' AND ?::int = ANY (pg_blocking_pids(pid))", Long.class, LOADER_PID.get()) < 1) {
            assertThat(System.nanoTime()).as("withdrawal should wait on the load transaction").isLessThan(deadline);
            Thread.onSpinWait();
        }
        Res busy = busyF.get(30, TimeUnit.SECONDS);

        assertThat(busy.status()).as(busy.body()).isEqualTo(503);
        assertThat(busy.json().get("code").asString()).isEqualTo("RESOURCE_BUSY");
        assertThat(busy.header("Retry-After")).isEqualTo("5");
        assertThat(userRow(id)).isEqualTo(before);
        assertThat(storage.exists(file)).isTrue();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM admin_audit_logs", Long.class)).isZero();

        release.countDown();
        assertThat(loader.get(30, TimeUnit.SECONDS)).isEqualTo(1);                 // 적재는 영향 없이 커밋
        loader = null;
        assertThat(txCount(id)).isEqualTo(2);
        assertThat(withdraw(token).status()).isEqualTo(204);                        // 풀린 뒤에는 적재 결과까지 삭제
        assertThat(txCount(id)).isZero();
        assertThat(outboxCount(id)).isZero();
        assertThat(storage.exists(file)).isFalse();
    }

    @Test
    void scenario16PendingUploadIsRemovedAndTheWorkerFindsNothing() {
        String email = "y3-pending@example.com";
        String token = verifiedToken(email);
        long id = userId(email);
        Res r = uploadKaggle(token, UUID.randomUUID().toString(), "y3.csv", kaggle("1/1/2019,A,10,debit,Shopping,X"), "1345");
        assertThat(r.status()).isEqualTo(202);
        String file = jdbcTemplate.queryForObject("SELECT file_path FROM import_batches WHERE user_id = ?", String.class, id);

        assertThat(withdraw(token).status()).isEqualTo(204);

        assertThat(storage.exists(file)).isFalse();
        assertThat(worker.claim()).isEmpty();
        assertThat(drain()).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions", Long.class)).isZero();
    }

    @Test
    void scenario17AClaimedImportWhoseOwnerWithdrewFailsQuietlyWithoutRetryOrRecreatedData() {
        String email = "y3-claimed@example.com";
        String token = verifiedToken(email);
        long id = userId(email);
        Res r = uploadKaggle(token, UUID.randomUUID().toString(), "y3.csv", kaggle("1/1/2019,A,10,debit,Shopping,X"), "1345");
        assertThat(r.status()).isEqualTo(202);
        Optional<ImportBatchRepository.Claimed> claimed = worker.claim();            // 선점 트랜잭션은 바로 커밋
        assertThat(claimed).isPresent();

        assertThat(withdraw(token).status()).isEqualTo(204);                        // ⓪ 행 잠금이 비어 있어 바로 진행, 행·파일 삭제

        worker.process(claimed.get());                                              // 파일 읽기 실패 → 실패 기록 0행 → 로그만
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM import_batches", Long.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions", Long.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events", Long.class)).isZero();
        assertThat(worker.claim()).isEmpty();                                       // 재시도 대상 없음
        assertThat(userExists(id)).isFalse();
    }

    private boolean userExists(long id) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject("SELECT EXISTS(SELECT 1 FROM users WHERE id = ?)", Boolean.class, id));
    }
}
