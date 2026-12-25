package com.soloproject.backend.account.withdrawal;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.account.AccountTokenCodec;
import com.soloproject.backend.account.profile.image.ProfileImageTestAccess;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.importbatch.ImportFileStorage;
import com.soloproject.backend.support.ProfileImageFixtures;

/**
 * 통합 테스트 (PY Y3, SPEC §11.4, 설계 §7.2 경쟁 시나리오, AGENTS §2 PY 회원 탈퇴 예외·§9.7): 실제 PostgreSQL 별도 연결과 HTTP 요청으로
 * 경쟁을 만든다(@Transactional 롤백 방식 아님). 탈퇴 트랜잭션은 테스트 전용 멈춤 지점({@link WithdrawalTestHooks}, DELETE 뒤 커밋 전)에서
 * 세우고, 상대 요청이 그 트랜잭션의 잠금을 실제로 기다리는지 {@code pg_stat_activity}·{@code pg_blocking_pids}로 확인한 뒤 풀어 준다.
 * <ul>
 *   <li>#22 같은 사용자 탈퇴 2건, #8 마지막 관리자 2명 동시 탈퇴(ROLE_CHANGE 배타 직렬화), #23 같은 이메일 재가입(커밋·롤백 두 순서)</li>
 *   <li>#10 거래 등록이 탈퇴 커밋을 기다린 뒤 23503 → 401, 100회 무작위 경쟁(500 없음·사용자 데이터 0)</li>
 *   <li>#11 거래 수정, #12 재무 프로필, #24 닉네임·사진 변경(새 사진 파일 삭제), #9 공지 쓰기(공유 ROLE_CHANGE → 재확인 403)</li>
 *   <li>순서 고정: #2·#3 비밀번호 변경, #4 재설정 확인 두 순서, #5 모든 기기 로그아웃, #6·#7 역할 변경</li>
 * </ul>
 * 각 테스트 뒤 잠금 대기·미부여 잠금·idle in transaction 세션이 남지 않았는지 확인한다.
 */
class WithdrawalConcurrencyY3IntegrationTest extends WithdrawalTestSupport {

    private final AtomicLong holderPid = new AtomicLong();
    private volatile CountDownLatch held = new CountDownLatch(1);
    private volatile CountDownLatch release = new CountDownLatch(1);
    private final List<CompletableFuture<?>> pending = new ArrayList<>();

    @BeforeEach
    void resetLatches() {
        holderPid.set(0);
        held = new CountDownLatch(1);
        release = new CountDownLatch(1);
    }

    @AfterEach
    void releaseAndCheckSessions() throws Exception {
        release.countDown();
        for (CompletableFuture<?> f : pending) {
            try {
                f.get(30, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // 결과는 각 테스트가 확인했다. 여기서는 남은 스레드만 정리한다
            }
        }
        WithdrawalTestHooks.clear(withdrawalWriter);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                + "AND wait_event_type = 'Lock'", Long.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM pg_locks l JOIN pg_database d ON d.oid = l.database "
                + "WHERE d.datname = current_database() AND NOT l.granted", Long.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                + "AND state LIKE 'idle in transaction%' AND pid <> pg_backend_pid()", Long.class)).isZero();
    }

    // ------------------------------------------------------------------ 도우미

    /** 이 사용자의 탈퇴만 DELETE 뒤 커밋 전에 멈춘다(그 연결의 pid를 기록). rollback이면 풀릴 때 예외로 롤백시킨다 */
    private void pauseAfterDelete(long userId, boolean rollback) {
        WithdrawalTestHooks.install(withdrawalWriter, null, null, id -> {
            if (id != userId) {
                return;
            }
            holderPid.set(jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Long.class));
            held.countDown();
            try {
                if (!release.await(60, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("release signal did not arrive");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            if (rollback) {
                throw new IllegalStateException("injected rollback after delete");
            }
        });
    }

    private <T> CompletableFuture<T> async(Supplier<T> s) {
        CompletableFuture<T> f = CompletableFuture.supplyAsync(s);
        pending.add(f);
        return f;
    }

    private CompletableFuture<Res> startHeldWithdrawal(Account a, boolean rollback) throws InterruptedException {
        pauseAfterDelete(a.id(), rollback);
        CompletableFuture<Res> w = async(() -> withdraw(a, PASSWORD));
        assertThat(held.await(30, TimeUnit.SECONDS)).as("withdrawal did not reach the pause point").isTrue();
        assertThat(holderPid.get()).isPositive();
        return w;
    }

    /** 멈춘 탈퇴 트랜잭션이 막고 있는 Lock 대기 세션이 생길 때까지 기다린다 */
    private void awaitBlockedByWithdrawal() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (jdbcTemplate.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                + "AND wait_event_type = 'Lock' AND ?::int = ANY (pg_blocking_pids(pid))", Long.class, holderPid.get()) < 1) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("the other request did not wait on the withdrawal transaction");
            }
            Thread.onSpinWait();
        }
    }

    /** 탈퇴 세션에 직접 또는 간접(다른 대기자를 거쳐)으로 막혀 Lock 대기 중인 세션과 그 대기 SQL */
    private record Waiter(int pid, boolean direct, String query) {
    }

    private static final String USERS_ROW_LOCK_SQL = "(?is).*\\bfrom\\s+users\\b.*\\bfor\\s+(no\\s+key\\s+update|share)\\b.*";

    /**
     * 탈퇴 세션 pid(holderPid)에서 시작해 {@code pg_blocking_pids}로 이어지는 Lock 대기 사슬만 모은다(재귀). 같은 행의 두 번째 대기자는
     * PostgreSQL 튜플 잠금 큐에서 첫 대기자에게 막히므로 간접 연결도 센다. 사슬에 연결되지 않은 세션은 세지 않는다.
     */
    private List<Waiter> waitersChainedToWithdrawal() {
        return jdbcTemplate.query("""
                WITH RECURSIVE chain(pid, direct) AS (
                    SELECT a.pid, true FROM pg_stat_activity a
                    WHERE a.datname = current_database() AND a.wait_event_type = 'Lock' AND ?::int = ANY (pg_blocking_pids(a.pid))
                  UNION
                    SELECT a.pid, false FROM pg_stat_activity a JOIN chain c ON c.pid = ANY (pg_blocking_pids(a.pid))
                    WHERE a.datname = current_database() AND a.wait_event_type = 'Lock')
                SELECT c.pid, bool_or(c.direct) AS direct, max(a.query) AS query
                FROM chain c JOIN pg_stat_activity a ON a.pid = c.pid
                WHERE c.pid <> ? AND a.wait_event_type = 'Lock'
                GROUP BY c.pid ORDER BY c.pid""",
                (rs, n) -> new Waiter(rs.getInt("pid"), rs.getBoolean("direct"), rs.getString("query")),
                holderPid.get(), holderPid.get());
    }

    /**
     * 경쟁 요청 {@code expected}개가 탈퇴 트랜잭션의 users 행 잠금 사슬에서 실제로 기다릴 때까지 확인한다. 직접 대기 1개 이상, 각 대기 SQL은
     * users 행 잠금({@code FOR NO KEY UPDATE}·{@code FOR SHARE})이어야 한다. 제한 시간 안에 확인하지 못하면 실패(완화 없음).
     * pg_stat_activity의 SQL은 조회 시작 때의 사본이고 대기 상태는 읽는 순간의 값이라, 막 기다리기 시작한 세션은 직전 문장(BEGIN)으로 보일 수
     * 있다. 그래서 같은 세션들을 처음 정한 제한 시간 안에서 다시 읽는다. 이 사슬의 세션은 탈퇴를 풀기 전에는 진행할 수 없으므로 다른 잠금에서
     * 기다리는 세션은 끝까지 그 SQL로 보여 실패한다. 세션이 늘거나 바뀌거나 먼저 빠져나가면 바로 실패한다.
     */
    private List<Waiter> awaitUsersRowWaitersChainedToWithdrawal(int expected, long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        List<Waiter> ws = waitersChainedToWithdrawal();
        while (ws.size() < expected) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("expected " + expected + " requests waiting on the withdrawal lock chain but saw " + ws);
            }
            Thread.onSpinWait();
            ws = waitersChainedToWithdrawal();
        }
        assertThat(ws).hasSize(expected);
        List<Integer> pids = ws.stream().map(Waiter::pid).toList();
        List<Waiter> firstRead = ws;
        while (!ws.stream().allMatch(x -> x.query().matches(USERS_ROW_LOCK_SQL)) && System.nanoTime() < deadline) {
            Thread.onSpinWait();
            ws = waitersChainedToWithdrawal();
            assertThat(ws).extracting(Waiter::pid).as("the same requests must keep waiting").isEqualTo(pids);
        }
        if (ws != firstRead) {
            System.out.println("[y3-chain] first read=" + firstRead + " last read=" + ws);
        }
        assertThat(ws).hasSize(expected);
        assertThat(ws).anyMatch(Waiter::direct);
        assertThat(ws).allSatisfy(x -> assertThat(x.query()).as("pid %d", x.pid())
                .matches(USERS_ROW_LOCK_SQL));
        return ws;
    }

    private static Res get30(CompletableFuture<Res> f) throws Exception {
        return f.get(30, TimeUnit.SECONDS);
    }

    private void assertNoUserData(long userId) {
        assertThat(userExists(userId)).isFalse();
        for (String t : USER_TABLES) {
            assertThat(count(t, userId)).as(t).isZero();
        }
    }

    // ------------------------------------------------------------------ 같은 계정·관리자

    @Test
    void scenario22TwoWithdrawalsOfTheSameUserGive204And401() throws Exception {
        Account a = verified("y3-c22@example.com");
        CompletableFuture<Res> first = startHeldWithdrawal(a, false);
        CompletableFuture<Res> second = async(() -> withdraw(a, PASSWORD));
        awaitBlockedByWithdrawal();                                                 // 두 번째는 ROLE_CHANGE 배타 잠금에서 대기
        release.countDown();

        assertThat(get30(first).status()).isEqualTo(204);
        Res r2 = get30(second);
        assertThat(r2.status()).isEqualTo(401);
        assertThat(r2.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
        assertThat(withdrawalAudits(a.id())).isOne();
        assertNoUserData(a.id());
    }

    @Test
    void scenario8TheLastTwoAdminsWithdrawingTogetherLeaveExactlyOne() throws Exception {
        Account a = admin("y3-c8-a@example.com");
        Account b = admin("y3-c8-b@example.com");
        CompletableFuture<Res> wa = startHeldWithdrawal(a, false);
        CompletableFuture<Res> wb = async(() -> withdraw(b, PASSWORD));
        awaitBlockedByWithdrawal();
        release.countDown();

        assertThat(get30(wa).status()).isEqualTo(204);
        Res rb = get30(wb);
        assertThat(rb.status()).isEqualTo(409);
        assertThat(rb.json().get("code").asString()).isEqualTo("LAST_ADMIN_REQUIRED");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM users WHERE role = 'ROLE_ADMIN'", Long.class)).isOne();
        assertThat(userExists(b.id())).isTrue();
        assertThat(allWithdrawalAudits()).isOne();
    }

    @Test
    void scenario8RepeatedConcurrentAdminWithdrawalsNeverLeaveZeroAdmins() {
        for (int round = 0; round < 5; round++) {
            Account a = admin("y3-c8r-a" + round + "@example.com");
            Account b = admin("y3-c8r-b" + round + "@example.com");
            List<Res> rs = concurrently(2, i -> withdraw(i == 0 ? a : b, PASSWORD));
            assertThat(rs).extracting(Res::status).as("round " + round).containsExactlyInAnyOrder(204, 409);
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM users WHERE role = 'ROLE_ADMIN'", Long.class)).isOne();
            // 남은 관리자를 일반 사용자로 내려 다음 라운드가 다시 "마지막 두 명"이 되게 한다(테스트 데이터 정리)
            jdbcTemplate.update("UPDATE users SET role = 'ROLE_USER' WHERE role = 'ROLE_ADMIN'");
        }
    }

    @Test
    void scenario6And7RoleChangesAroundWithdrawal() {
        Account boss = admin("y3-c6-boss@example.com");
        Account target = verified("y3-c6-target@example.com");
        Res grant = putJson("/api/v1/admin/users/" + target.id() + "/role", json("role", "ROLE_ADMIN"), auth(boss));
        assertThat(grant.status()).isEqualTo(200);                                  // token_version + 1
        assertThat(withdraw(target, PASSWORD).status()).isEqualTo(401);              // #6 역할 변경 먼저 → 기존 토큰 401
        Account relogged = new Account(target.id(), target.email(), login(target.email()));
        assertThat(withdraw(relogged, PASSWORD).status()).isEqualTo(204);           // 다른 관리자(boss)가 있으므로 허용
        Res after = putJson("/api/v1/admin/users/" + target.id() + "/role", json("role", "ROLE_USER"), auth(boss));
        assertThat(after.status()).isEqualTo(404);                                  // #7 탈퇴 먼저 → 대상 404
    }

    @Test
    void scenario9AnAdminsInFlightNoticeWriteIsRejectedAfterTheAdminWithdraws() throws Exception {
        Account a = admin("y3-c9-a@example.com");
        admin("y3-c9-b@example.com");
        CompletableFuture<Res> w = startHeldWithdrawal(a, false);
        CompletableFuture<Res> notice = async(() -> postJson("/api/v1/admin/notices", json("title", "y3", "body", "y3 본문",
                "pinned", false, "publishStartsAt", null, "publishEndsAt", null), auth(a)));
        awaitBlockedByWithdrawal();                                                 // 공유 ROLE_CHANGE가 배타를 기다림
        release.countDown();

        assertThat(get30(w).status()).isEqualTo(204);
        Res n = get30(notice);
        assertThat(n.status()).as(n.body()).isEqualTo(403);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM notices", Long.class)).isZero();
    }

    // ------------------------------------------------------------------ 재가입

    @Test
    void scenario23ReSignupWaitsForTheWithdrawalAndGetsANewIdWhenItCommits() throws Exception {
        Account a = verified("y3-c23@example.com");
        CompletableFuture<Res> w = startHeldWithdrawal(a, false);
        CompletableFuture<Res> signup = async(() -> postJson("/api/v1/auth/signup", signupJson(a.email(), PASSWORD)));
        awaitBlockedByWithdrawal();                                                 // 유일 인덱스에서 대기
        release.countDown();

        assertThat(get30(w).status()).isEqualTo(204);
        Res s = get30(signup);
        assertThat(s.status()).as(s.body()).isEqualTo(201);
        assertThat(userId(a.email())).isNotEqualTo(a.id());
    }

    @Test
    void scenario23ReSignupGets409WhenTheWithdrawalRollsBack() throws Exception {
        Account a = verified("y3-c23r@example.com");
        CompletableFuture<Res> w = startHeldWithdrawal(a, true);
        CompletableFuture<Res> signup = async(() -> postJson("/api/v1/auth/signup", signupJson(a.email(), PASSWORD)));
        awaitBlockedByWithdrawal();
        release.countDown();

        assertThat(get30(w).status()).isEqualTo(500);
        Res s = get30(signup);
        assertThat(s.status()).isEqualTo(409);
        assertThat(s.json().get("code").asString()).isEqualTo("EMAIL_ALREADY_EXISTS");
        assertThat(userId(a.email())).isEqualTo(a.id());
        assertThat(allWithdrawalAudits()).isZero();
    }

    // ------------------------------------------------------------------ 진행 중 요청

    @Test
    void scenario10ATransactionCreatedDuringTheWithdrawalEndsWith401Not500() throws Exception {
        Account a = verified("y3-c10@example.com");
        CompletableFuture<Res> w = startHeldWithdrawal(a, false);
        CompletableFuture<Res> tx = async(() -> postJson("/api/v1/me/transactions", json("transactedOn", "2019-09-28",
                "description", "y3-race", "amount", 1000, "txType", "EXPENSE", "category", "Groceries"),
                auth(a, "Idempotency-Key", "y3-c10")));
        awaitBlockedByWithdrawal();                                                 // FK 확인(FOR KEY SHARE)이 삭제를 기다림
        release.countDown();

        assertThat(get30(w).status()).isEqualTo(204);
        Res t = get30(tx);
        assertThat(t.status()).as(t.body()).isEqualTo(401);                          // 23503 + 허용 FK + 사용자 없음 → 401
        assertThat(t.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
        assertNoUserData(a.id());
    }

    @Test
    void scenario10HundredRandomRacesNeverAnswer500AndLeaveNoData() {
        int created = 0;
        int rejected = 0;
        for (int i = 0; i < 100; i++) {
            // 준비 단계에서만: 반복마다 가입·로그인하므로 로그인 IP 1분 10회(LOGIN_IP) 한도를 비운다. 경쟁 요청 실행 중에는 비우지 않는다
            RateLimiterTestAccess.reset(rateLimiter);
            Account a = verified("y3-c10r-" + i + "@example.com");
            int idx = i;
            List<Res> rs = concurrently(2, k -> k == 0 ? withdraw(a, PASSWORD)
                    : postJson("/api/v1/me/transactions", json("transactedOn", "2019-09-28", "description", "y3-r", "amount", 1000,
                    "txType", "EXPENSE", "category", "Groceries"), auth(a, "Idempotency-Key", "y3-r-" + idx)));
            assertThat(rs.get(0).status()).as("withdraw %d %s", i, rs.get(0).body()).isEqualTo(204);
            assertThat(rs.get(1).status()).as("transaction %d %s", i, rs.get(1).body()).isIn(201, 401);
            if (rs.get(1).status() == 201) {
                created++;
            } else {
                rejected++;
            }
            assertNoUserData(a.id());
        }
        assertThat(created + rejected).isEqualTo(100);
        assertThat(allWithdrawalAudits()).isEqualTo(100);
    }

    @Test
    void scenario11And12InFlightTransactionEditAndProfileWriteEndWith401() throws Exception {
        Account a = verified("y3-c11@example.com");
        Res created = postJson("/api/v1/me/transactions", json("transactedOn", "2019-09-28", "description", "y3-edit", "amount", 1000,
                "txType", "EXPENSE", "category", "Groceries"), auth(a, "Idempotency-Key", "y3-c11"));
        assertThat(created.status()).isEqualTo(201);
        long txId = created.json().get("transaction").get("id").asLong();
        CompletableFuture<Res> w = startHeldWithdrawal(a, false);
        CompletableFuture<Res> edit = async(() -> patchJson("/api/v1/me/transactions/" + txId, json("amount", 2000),
                auth(a, "If-Match", "\"" + created.json().get("transaction").get("version").asLong() + "\"")));
        CompletableFuture<Res> profile = async(() -> putJson("/api/v1/me/financial-profile", json("currentBalance", 1_000_000,
                "balanceAsOf", "2019-10-01", "payCycle", "MONTHLY", "payAmount", 3_000_000, "payday", 25), auth(a)));
        List<Waiter> ws = awaitUsersRowWaitersChainedToWithdrawal(2, 20_000);   // 두 요청 모두 탈퇴 잠금 사슬에서 대기
        System.out.println("[y3-c11] withdrawal pid=" + holderPid.get() + " waiters=" + ws);
        release.countDown();

        assertThat(get30(w).status()).isEqualTo(204);
        Res e = get30(edit);
        Res p = get30(profile);
        assertThat(e.status()).as(e.body()).isEqualTo(401);
        assertThat(p.status()).as(p.body()).isEqualTo(401);
        assertNoUserData(a.id());
    }

    @Test
    void scenario24InFlightNicknameAndPhotoChangesEndWith401AndTheNewPhotoFileIsRemoved() throws Exception {
        Account a = verified("y3-c24@example.com");
        Account b = verified("y3-c24-other@example.com");                          // 다른 사용자: 닉네임·사진이 그대로여야 한다
        assertThat(patchJson("/api/v1/me", json("nickname", "남는사람"), auth(b, "If-Match", "\"0\"")).status()).isEqualTo(200);
        assertThat(putMultipartFile("/api/v1/me/profile-image", "b.png", "image/png", ProfileImageFixtures.png(64, 64, java.awt.Color.BLUE),
                false, auth(b, "If-Match", "\"1\"")).status()).isEqualTo(200);
        Map<String, String> otherBefore = userDigest(b.id());
        Set<java.nio.file.Path> filesBefore = photoFiles();
        assertThat(filesBefore).hasSize(1);
        CompletableFuture<Res> w = startHeldWithdrawal(a, false);
        CompletableFuture<Res> nick = async(() -> patchJson("/api/v1/me", json("nickname", "탈퇴경쟁"), auth(a, "If-Match", "\"0\"")));
        CompletableFuture<Res> photo = async(() -> putMultipartFile("/api/v1/me/profile-image", "me.png", "image/png",
                ProfileImageFixtures.png(64, 64, java.awt.Color.ORANGE), false, auth(a, "If-Match", "\"0\"")));
        // 닉네임·사진 쓰기는 lock_timeout 5초: 대기가 확인되는 즉시 탈퇴를 진행해 탈퇴 먼저 완료 경로(401)를 만든다. 4초 안에 두 대기를
        // 확인하지 못하면 실패한다(503을 허용하는 식으로 완화하지 않음)
        List<Waiter> ws = awaitUsersRowWaitersChainedToWithdrawal(2, 4_000);
        System.out.println("[y3-c24] withdrawal pid=" + holderPid.get() + " waiters=" + ws);
        release.countDown();

        assertThat(get30(w).status()).isEqualTo(204);
        Res n = get30(nick);
        Res p = get30(photo);
        assertThat(n.status()).as(n.body()).isEqualTo(401);
        assertThat(p.status()).as(p.body()).isEqualTo(401);
        assertNoUserData(a.id());                                                  // 사용자·닉네임·사진 참조 재생성 없음
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM users WHERE nickname = '탈퇴경쟁'", Long.class)).isZero();
        assertThat(userDigest(b.id())).isEqualTo(otherBefore);
        assertThat(photoFiles()).isEqualTo(filesBefore);                           // 새 사진 파일은 롤백 경로로 삭제, 다른 사용자 파일 유지
    }

    private Set<java.nio.file.Path> photoFiles() throws java.io.IOException {
        try (var files = java.nio.file.Files.list(ProfileImageTestAccess.root(profileImageStorage))) {
            return files.filter(java.nio.file.Files::isRegularFile).collect(java.util.stream.Collectors.toSet());
        }
    }

    // ------------------------------------------------------------------ 순서 고정

    @Test
    void scenarios2And3And5PasswordChangeAndLogoutAllAroundWithdrawal() {
        Account a = verified("y3-c2@example.com");
        assertThat(putJson("/api/v1/me/password", json("currentPassword", PASSWORD, "newPassword", "N3w-Passw0rd!y3"), auth(a)).status())
                .isEqualTo(204);
        Res afterChange = withdraw(a, PASSWORD);                                    // #2 변경 먼저 → 기존 토큰 401, 불변
        assertThat(afterChange.status()).isEqualTo(401);
        assertThat(userExists(a.id())).isTrue();

        Account b = verified("y3-c5@example.com");
        assertThat(postJson("/api/v1/me/logout-all", "", auth(b)).status()).isEqualTo(204);
        assertThat(withdraw(b, PASSWORD).status()).isEqualTo(401);                  // #5
        assertThat(userExists(b.id())).isTrue();

        Account c = verified("y3-c3@example.com");
        assertThat(withdraw(c, PASSWORD).status()).isEqualTo(204);
        assertThat(putJson("/api/v1/me/password", json("currentPassword", PASSWORD, "newPassword", "N3w-Passw0rd!y3"), auth(c)).status())
                .isEqualTo(401);                                                    // #3
        assertThat(postJson("/api/v1/me/logout-all", "", auth(c)).status()).isEqualTo(401);
        assertThat(allWithdrawalAudits()).isOne();
    }

    @Test
    void scenario4ResetConfirmBothOrders() {
        Account a = verified("y3-c4a@example.com");
        String rawA = resetToken(a.id());
        assertThat(withdraw(a, PASSWORD).status()).isEqualTo(204);                  // 탈퇴 먼저 → 토큰 행 CASCADE 삭제
        Res confirmA = postJson("/api/v1/auth/password-reset/confirm", json("token", rawA, "newPassword", "N3w-Passw0rd!y3"));
        assertThat(confirmA.status()).isEqualTo(400);
        assertThat(confirmA.json().get("code").asString()).isEqualTo("INVALID_TOKEN");

        Account b = verified("y3-c4b@example.com");
        String rawB = resetToken(b.id());
        assertThat(postJson("/api/v1/auth/password-reset/confirm", json("token", rawB, "newPassword", "N3w-Passw0rd!y3")).status())
                .isEqualTo(204);                                                    // 재설정 먼저 → token_version + 1
        assertThat(withdraw(b, PASSWORD).status()).isEqualTo(401);
        assertThat(userExists(b.id())).isTrue();
    }

    private String resetToken(long userId) {
        String raw = new AccountTokenCodec().newRawToken();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        jdbcTemplate.update("""
                INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at)
                VALUES (?, 'PASSWORD_RESET', ?, ?, ?)""", userId, AccountTokenCodec.hash(raw), Timestamp.from(now.minusSeconds(5)),
                Timestamp.from(now.plus(10, ChronoUnit.MINUTES)));
        return raw;
    }

    // ------------------------------------------------------------------ 업로드 원본

    @Test
    void scenario14AnUploadAcceptedDuringTheWithdrawalEndsWith401AndLeavesNoFile() throws Exception {
        Account a = verified("y3-c14@example.com");
        Set<String> filesBefore = names(importFileStorage);
        CompletableFuture<Res> w = startHeldWithdrawal(a, false);
        CompletableFuture<Res> up = async(() -> upload(a, "y3-c14", "1/1/2019,Amazon,11.11,debit,Shopping,Platinum Card"));
        awaitBlockedByWithdrawal();                                                 // 접수 INSERT의 FK 확인이 삭제를 기다림
        release.countDown();

        assertThat(get30(w).status()).isEqualTo(204);
        Res u = get30(up);
        assertThat(u.status()).as(u.body()).isEqualTo(401);                         // 500 아님
        assertThat(names(importFileStorage)).isEqualTo(filesBefore);                // 업로드 서비스가 새 파일을 지웠다
        assertNoUserData(a.id());
    }

    private static Set<String> names(ImportFileStorage storage) {
        Set<String> s = new java.util.TreeSet<>();
        storage.list().forEach(f -> s.add(f.name()));
        return s;
    }
}
