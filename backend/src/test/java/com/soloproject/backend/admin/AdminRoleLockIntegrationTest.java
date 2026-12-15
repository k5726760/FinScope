package com.soloproject.backend.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.db.AdvisoryLockKeys;
import com.soloproject.backend.support.TestDatabaseGuard;

/**
 * 통합 테스트 (PX X7, SPEC §10.5·§10.8, AGENTS §9.5 잠금 대기): 잠금을 잡는 쪽은 주입된 테스트 연결 풀의 실제 별도 연결·트랜잭션이다
 * (@Transactional 롤백 방식 아님, sleep으로 순서를 맞추지 않음).
 * <ul>
 *   <li>대상 users 행을 CSV 적재와 같은 강도(FOR NO KEY UPDATE)로 잡고 있으면 약 5초 뒤 503 RESOURCE_BUSY·Retry-After 5, 아무것도 바뀌지 않음</li>
 *   <li>다른 트랜잭션이 ROLE_CHANGE advisory 잠금을 쥐고 있어도 같은 제한으로 503</li>
 *   <li>advisory 잠금을 기다리는 동안 행위자의 권한이 회수되면 잠금 뒤 재확인에서 403 FORBIDDEN, 아무것도 바뀌지 않음</li>
 * </ul>
 */
class AdminRoleLockIntegrationTest extends AdminApiTestSupport {

    private final CountDownLatch releaseHolder = new CountDownLatch(1);

    @AfterEach
    void release() {
        releaseHolder.countDown();
    }

    /** 별도 연결에서 sql을 실행한 채 기다렸다가, 놓기 직전에 afterRelease(있으면)를 실행하고 커밋한다 */
    private CompletableFuture<Void> hold(String sql, Object param, CountDownLatch locked, CountDownLatch release, String afterRelease,
                                         Object afterParam) {
        return CompletableFuture.runAsync(() -> {
            try (Connection c = dataSource.getConnection()) {
                TestDatabaseGuard.verifyConnection(c);
                c.setAutoCommit(false);
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setObject(1, param);
                    try (ResultSet rs = ps.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                    }
                }
                locked.countDown();
                assertThat(release.await(60, TimeUnit.SECONDS)).isTrue();
                if (afterRelease != null) {
                    try (PreparedStatement ps = c.prepareStatement(afterRelease)) {
                        ps.setObject(1, afterParam);
                        assertThat(ps.executeUpdate()).isEqualTo(1);
                    }
                }
                c.commit();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private void assertBusy(Res busy, long elapsedMillis) {
        assertThat(busy.status()).isEqualTo(503);
        assertThat(busy.json().get("code").asString()).isEqualTo("RESOURCE_BUSY");
        assertThat(busy.header("Retry-After")).isEqualTo("5");
        assertThat(busy.json().has("errors")).isFalse();
        assertThat(busy.body()).doesNotContain("55P03", "lock_timeout", "SQL", "advisory");
        assertThat(elapsedMillis).isBetween(4_500L, 30_000L);   // 잠금 대기 제한 5초, 자동 재시도 없음
    }

    @Test
    void lockedTargetRowGives503AndChangesNothing() throws Exception {
        Account admin = admin("x7-admin@example.com");
        Account target = user("x7-target@example.com");
        Map<String, Object> before = state(target.id());
        CountDownLatch locked = new CountDownLatch(1);
        CompletableFuture<Void> holder = hold("SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE", target.id(), locked,
                releaseHolder, "UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?", target.id());
        assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();

        long started = System.nanoTime();
        Res busy = changeRole(admin, target.id(), "ROLE_ADMIN");
        assertBusy(busy, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        assertThat(state(target.id())).isEqualTo(before);
        assertThat(auditCount()).isZero();
        assertThat(tokenWorks(target.jwt())).isTrue();

        releaseHolder.countDown();
        holder.get(30, TimeUnit.SECONDS);   // 잡고 있던 트랜잭션(적재 역할)은 영향 없이 커밋
        assertThat(((Number) state(target.id()).get("ledger_version")).longValue())
                .isEqualTo(((Number) before.get("ledger_version")).longValue() + 1);
        Res ok = changeRole(admin, target.id(), "ROLE_ADMIN");   // 자동 재시도 없음: 다시 보낸 요청만 반영
        assertThat(ok.status()).isEqualTo(200);
        assertThat(auditCount()).isOne();
    }

    @Test
    void heldRoleChangeAdvisoryLockGives503() throws Exception {
        Account admin = admin("x7-admin@example.com");
        Account target = user("x7-target@example.com");
        Map<String, Object> before = state(target.id());
        CountDownLatch locked = new CountDownLatch(1);
        CompletableFuture<Void> holder = hold("SELECT pg_advisory_xact_lock(?) IS NULL", AdvisoryLockKeys.ROLE_CHANGE, locked,
                releaseHolder, null, null);
        assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();

        long started = System.nanoTime();
        Res busy = changeRole(admin, target.id(), "ROLE_ADMIN");
        assertBusy(busy, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        assertThat(state(target.id())).isEqualTo(before);
        assertThat(auditCount()).isZero();
        releaseHolder.countDown();
        holder.get(30, TimeUnit.SECONDS);
    }

    /**
     * 행위자가 인증 필터를 통과한 뒤 advisory 잠금을 기다리는 동안, 잠금을 쥔 다른 트랜잭션이 행위자의 권한을 회수하고 커밋한다
     * (다른 관리자의 회수와 같은 효과: 역할 ROLE_USER + token_version + 1). 잠금 뒤 재확인에서 403이고 대상은 그대로다.
     */
    @Test
    void actorRevokedWhileWaitingIsForbiddenAfterTheLock() throws Exception {
        Account actor = admin("x7-actor@example.com");
        admin("x7-other@example.com");
        Account target = user("x7-target@example.com");
        Map<String, Object> before = state(target.id());
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = hold("SELECT pg_advisory_xact_lock(?) IS NULL", AdvisoryLockKeys.ROLE_CHANGE, locked,
                release, "UPDATE users SET role = 'ROLE_USER', token_version = token_version + 1 WHERE id = ?", actor.id());
        assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();

        CompletableFuture<Res> request = CompletableFuture.supplyAsync(() -> changeRole(actor, target.id(), "ROLE_ADMIN"));
        awaitAdvisoryWaiter();   // 요청이 인증을 통과하고 advisory 잠금 대기에 들어간 것을 DB에서 확인
        release.countDown();
        holder.get(30, TimeUnit.SECONDS);

        Res r = request.get(30, TimeUnit.SECONDS);
        assertThat(r.status()).isEqualTo(403);
        assertThat(r.json().get("code").asString()).isEqualTo("FORBIDDEN");
        assertThat(r.json().get("message").asString()).isEqualTo("관리자 권한이 필요한 기능입니다.");   // X13 오류 문구 1-3: 잠금 뒤 서비스 재확인
        assertThat(state(target.id())).isEqualTo(before);
        assertThat(auditCount()).isZero();
    }

    /** pg_locks에서 ROLE_CHANGE advisory 잠금을 기다리는(granted = false) 세션이 생길 때까지 확인한다 (최대 4초, lock_timeout 5초 안) */
    private void awaitAdvisoryWaiter() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        String sql = "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted "
                + "AND ((classid::bigint << 32) | objid::bigint) = ?";
        while (jdbcTemplate.queryForObject(sql, Long.class, AdvisoryLockKeys.ROLE_CHANGE) == 0) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("role change request did not wait on the advisory lock");
            }
            Thread.onSpinWait();
        }
    }
}
