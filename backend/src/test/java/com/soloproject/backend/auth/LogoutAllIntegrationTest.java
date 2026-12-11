package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.support.HttpApiTest;

/**
 * 통합 테스트 (PX X1, SPEC §10.4 S6·§10.1, API §9.2): {@code POST /api/v1/me/logout-all}.
 * <ul>
 *   <li>204, 현재 토큰 포함 기존 토큰 401, 다시 로그인한 토큰 200</li>
 *   <li>token_version만 +1: ledger_version·analysis_version·outbox_events 변화 없음</li>
 *   <li>동시 요청: 두 요청이 모두 증가 전에 인증을 통과하도록 {@link CyclicBarrier}로 맞춘다(Thread.sleep에 기대지 않음).
 *       이미 인증을 통과해 실행 중인 요청은 끝까지 처리된다(SPEC §10.1 한계)는 확정 계약대로 둘 다 204이고 증가가 유실되지 않는다(+2).</li>
 *   <li>첫 요청 커밋 뒤 이전 JWT로 새로 인증하는 요청은 401이고 버전을 올리지 않는다.</li>
 * </ul>
 * 경쟁 제어는 테스트 전용 Mockito spy로만 한다(운영 API에 제어 수단을 두지 않는다). 각 요청은 실제 별도 트랜잭션이다.
 */
class LogoutAllIntegrationTest extends HttpApiTest {

    private static final String PASSWORD = "Passw0rd!demo";
    private static final String PATH = "/api/v1/me/logout-all";

    @MockitoSpyBean
    private AccountLockTimeout lockTimeout;

    private AccountLockTimeout spy() {
        return AopTestUtils.getUltimateTargetObject(lockTimeout);
    }

    @BeforeEach
    void resetSpy() {
        reset(spy());
    }

    private long userId() {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = 'demo@example.com'", Long.class);
    }

    private long column(String name) {
        return jdbcTemplate.queryForObject("SELECT " + name + " FROM users WHERE id = ?", Long.class, userId());
    }

    private int outboxCount() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events", Integer.class);
    }

    private Res logoutAll(String token) {
        return postJson(PATH, "", "Authorization", bearer(token));
    }

    private String login() {
        return postJson("/api/v1/auth/login", signupJson("demo@example.com", PASSWORD)).json().get("accessToken").asString();
    }

    @Test
    void logoutAllReturns204AndInvalidatesEveryExistingTokenIncludingTheCurrentOne() {
        String first = signupAndLogin("demo@example.com", PASSWORD);
        String second = login();   // 다른 기기

        Res res = logoutAll(first);

        assertThat(res.status()).isEqualTo(204);
        assertThat(res.body()).isEmpty();
        assertThat(column("token_version")).isEqualTo(1L);
        for (String old : new String[] {first, second}) {
            Res me = get("/api/v1/me", "Authorization", bearer(old));
            assertThat(me.status()).isEqualTo(401);
            assertThat(me.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
        }
        String fresh = login();
        assertThat(get("/api/v1/me", "Authorization", bearer(fresh)).status()).isEqualTo(200);
    }

    @Test
    void logoutAllTouchesOnlyTheTokenVersionNotAnalysisVersionsOrOutbox() {
        String token = signupVerifiedAndLogin("demo@example.com", PASSWORD);   // X6: 금융 API 사용 준비
        Res created = postJson("/api/v1/me/transactions", json("transactedOn", "2019-09-28", "description", "현금",
                "amount", 1000, "txType", "EXPENSE", "category", "Groceries"),
                "Authorization", bearer(token), "Idempotency-Key", "x1-logout-key-1");
        assertThat(created.status()).isEqualTo(201);
        long ledger = column("ledger_version");
        long analysis = column("analysis_version");
        int outbox = outboxCount();
        assertThat(ledger).isPositive();

        assertThat(logoutAll(token).status()).isEqualTo(204);

        assertThat(column("token_version")).isEqualTo(1L);
        assertThat(column("ledger_version")).isEqualTo(ledger);
        assertThat(column("analysis_version")).isEqualTo(analysis);
        assertThat(outboxCount()).isEqualTo(outbox);   // 분석 이벤트를 만들지 않는다
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions", Integer.class)).isEqualTo(1);
    }

    @Test
    void afterTheFirstCommitTheOldTokenIsRejectedAndDoesNotIncrementAgain() {
        String token = signupAndLogin("demo@example.com", PASSWORD);

        assertThat(logoutAll(token).status()).isEqualTo(204);
        Res again = logoutAll(token);

        assertThat(again.status()).isEqualTo(401);
        assertThat(again.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
        assertThat(column("token_version")).isEqualTo(1L);   // 실패한 요청은 버전을 올리지 않는다
    }

    @Test
    void twoRequestsAuthenticatedBeforeAnyIncrementBothCompleteAndNoIncrementIsLost() throws Exception {
        String token = signupAndLogin("demo@example.com", PASSWORD);
        CyclicBarrier bothAuthenticated = new CyclicBarrier(2);
        // runVoid는 인증을 통과한 뒤 컨트롤러에서 불린다. 두 요청이 모두 여기 도착(= 둘 다 ver 0으로 인증 통과)할 때까지 증가를 막는다
        doAnswer(inv -> {
            bothAuthenticated.await(20, TimeUnit.SECONDS);
            return inv.callRealMethod();
        }).when(spy()).runVoid(eq("logoutAll"), any());

        List<Res> results = concurrently(2, i -> logoutAll(token));

        long ok = results.stream().filter(r -> r.status() == 204).count();
        assertThat(results).extracting(Res::status).containsOnly(204);
        assertThat(column("token_version")).isEqualTo(ok).isEqualTo(2L);   // 성공 수 = 증가 수 (유실 없음)
        assertThat(bothAuthenticated.isBroken()).isFalse();

        reset(spy());
        assertThat(logoutAll(token).status()).isEqualTo(401);   // 이후 새로 인증하는 이전 JWT는 401
        assertThat(column("token_version")).isEqualTo(2L);
        assertThat(get("/api/v1/me", "Authorization", bearer(login())).status()).isEqualTo(200);
    }

    @Test
    void manySequentialLogoutsWithFreshTokensEachIncrementByOne() {
        String token = signupAndLogin("demo@example.com", PASSWORD);
        for (int i = 1; i <= 3; i++) {
            assertThat(logoutAll(token).status()).isEqualTo(204);
            assertThat(column("token_version")).isEqualTo(i);
            token = login();
        }
    }

    @Test
    void withoutTokenIs401() {
        signupAndLogin("demo@example.com", PASSWORD);

        assertThat(postJson(PATH, "").status()).isEqualTo(401);
        assertThat(column("token_version")).isZero();
    }
}
