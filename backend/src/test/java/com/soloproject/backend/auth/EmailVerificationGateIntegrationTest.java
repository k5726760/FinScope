package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.importbatch.ImportFileStorage;
import com.soloproject.backend.mail.AccountMail;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;

import tools.jackson.databind.JsonNode;

/**
 * 통합 테스트 (PX X6, SPEC §10.4, API §1.2·§1.3, 2026-12-11 U1~U5 확정): 이메일 미인증 사용자의 금융 API 접근 차단.
 * 실제 PostgreSQL(테스트 전용 DB)·실제 HTTP·실제 Security 필터 체인, 시각은 {@link MutableClock}.
 * <p>
 * 검증 계약 20개 (메서드 8개로 묶음, 괄호는 계약 번호):
 * <ul>
 *   <li>미인증 사용자의 금융 API 17개 조합 → 403 EMAIL_NOT_VERIFIED·확정 문구·공통 JSON 4필드·traceId, DB·업로드 저장소·Outbox·멱등성 키
 *       불변, Analytics 호출 없음 (1·2·15·16·17·18). 2026-12-11 보완: 미인증 사용자가 실제로 가진 기존 수동 거래(TEST DB fixture)의 id로
 *       PATCH·DELETE·분류 변경을 보내도 403이고, 그 거래 행의 모든 컬럼(금액·내용·분류·버전·수정 시각·소프트 삭제 상태 포함)이 그대로다.</li>
 *   <li>JWT 없음·위조·만료·버전 불일치는 이메일 검사보다 먼저 401 (3)</li>
 *   <li>미인증 사용자의 GET /me·POST /me/logout-all·PUT /me/password·인증 재요청·공개 카테고리 (4·5·6·7·9)</li>
 *   <li>같은 JWT로 403 → 실제 인증 확인 API(인증 없이 호출) → 금융 API 정상 (8·10·11)</li>
 *   <li>X4 재설정 뒤 다시 로그인한 JWT는 금융 API 정상, 재설정 이전 JWT는 401 유지 (12·13)</li>
 *   <li>인증 완료 사용자 사이의 소유권 404 유지, 금융 컨트롤러 도달 (10·14)</li>
 *   <li>관리자 경로는 인증 여부와 관계없이 일반 403 FORBIDDEN (19)</li>
 *   <li>없는 /me 하위 경로·지원하지 않는 메서드도 이메일 검사 대상 (20, API §1.2 문서화된 특성)</li>
 * </ul>
 * 인증 완료 사용자는 기반 도우미(signupVerifiedAndLogin, TEST DB 한 행 갱신)로 만들고, 인증 흐름 자체(8·11)는 실제 확인 API를 쓴다.
 * 요청 수는 테스트마다 로그인 10회·토큰 확인 10회 한도 안이다. 단언은 상태·코드·건수만 보고 토큰·비밀번호를 증거에 남기지 않는다.
 */
@Import(MutableClock.Config.class)
class EmailVerificationGateIntegrationTest extends HttpApiTest {

    private static final Instant T0 = Instant.parse("2026-12-11T03:00:00Z");
    private static final String PASSWORD = "Passw0rd!x6gate";
    private static final String NEW_PASSWORD = "N3w-Passw0rd!x6";
    private static final String MESSAGE = "이메일 인증이 필요합니다. 이메일 인증을 완료한 후 다시 이용해 주세요.";
    private static final String ADMIN_PATH = "/api/v1/admin/users";
    private static final Pattern VERIFY_LINK = Pattern.compile("/email-verification#token=([A-Za-z0-9_-]{43})$", Pattern.MULTILINE);
    private static final Pattern RESET_LINK = Pattern.compile("#token=([A-Za-z0-9_-]{43})$", Pattern.MULTILINE);

    /** 금융 API 17개 메서드·경로 조합 (SPEC §10.4 X6 보호 대상, API §1.2) */
    private static final List<String[]> FINANCIAL = List.of(
            new String[] {"GET", "/api/v1/me/financial-profile"},
            new String[] {"PUT", "/api/v1/me/financial-profile"},
            new String[] {"POST", "/api/v1/me/transactions"},
            new String[] {"GET", "/api/v1/me/transactions"},
            new String[] {"GET", "/api/v1/me/transactions/1"},
            new String[] {"PATCH", "/api/v1/me/transactions/1"},
            new String[] {"DELETE", "/api/v1/me/transactions/1"},
            new String[] {"PATCH", "/api/v1/me/transactions/1/expense-type"},
            new String[] {"POST", "/api/v1/me/imports"},
            new String[] {"GET", "/api/v1/me/imports"},
            new String[] {"GET", "/api/v1/me/imports/1"},
            new String[] {"GET", "/api/v1/me/forecast"},
            new String[] {"GET", "/api/v1/me/runway"},
            new String[] {"POST", "/api/v1/me/runway/simulations"},
            new String[] {"POST", "/api/v1/me/income-simulations"},
            new String[] {"GET", "/api/v1/me/alerts"},
            new String[] {"PATCH", "/api/v1/me/alerts/1/read"});

    @Autowired private MutableClock clock;
    @Autowired private ImportFileStorage storage;
    @MockitoSpyBean private AnalyticsClient analytics;

    @BeforeEach
    void alignClock() {
        clock.set(T0);
    }

    private record Account(long id, String jwt, String verificationToken) {
    }

    /** X5부터 회원가입은 인증 메일 1통을 비동기로 보낸다: 기다려 비운다(기반 signupVerifiedAndLogin도 이 재정의를 거친다) */
    @Override
    protected String signupAndLogin(String email, String password) {
        String jwt = super.signupAndLogin(email, password);
        EmailVerificationSignupIntegrationTest.awaitSignupMailThenClear(capturedMail, email);
        return jwt;
    }

    /** 미인증 사용자: 회원가입 인증 메일의 토큰을 함께 돌려준다(실제 인증 확인 API용) */
    private Account unverified(String email) {
        assertThat(postJson("/api/v1/auth/signup", signupJson(email, PASSWORD)).status()).isEqualTo(201);
        AccountMail mail = EmailVerificationSignupIntegrationTest.awaitSignupMailThenClear(capturedMail, email);
        Matcher m = VERIFY_LINK.matcher(mail.body());
        assertThat(m.find()).isTrue();
        return new Account(userId(email), login(email, PASSWORD), m.group(1));
    }

    private long userId(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private String login(String email, String password) {
        Res r = postJson("/api/v1/auth/login", signupJson(email, password));
        assertThat(r.status()).isEqualTo(200);
        return r.json().get("accessToken").asString();
    }

    private static String sign(String secret, long userId, Consumer<JwtClaimsSet.Builder> extra) {
        var key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        var encoder = NimbusJwtEncoder.withSecretKey(key).algorithm(MacAlgorithm.HS256).build();
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder().subject(Long.toString(userId))
                .issuedAt(T0.minusSeconds(60)).expiresAt(T0.plusSeconds(3600)).claim("ver", 0L);
        extra.accept(claims);
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims.build()))
                .getTokenValue();
    }

    /** 각 조합에 형식이 맞는 요청을 보낸다(본문·Idempotency-Key 포함): 거부 이유가 이메일 인증뿐이게 한다 */
    private Res call(String method, String path, String jwt, String traceId) {
        String key = "x6-gate-" + UUID.randomUUID();
        String[] h = jwt == null
                ? new String[] {"X-Request-Id", traceId, "Idempotency-Key", key}
                : new String[] {"Authorization", bearer(jwt), "X-Request-Id", traceId, "Idempotency-Key", key};
        return switch (method + " " + path) {
            case "PUT /api/v1/me/financial-profile" -> putJson(path, json("currentBalance", 5_000_000, "balanceAsOf", "2026-12-01",
                    "payCycle", "MONTHLY", "payAmount", 3_000_000, "payday", 25), h);
            case "POST /api/v1/me/transactions" -> postJson(path, json("transactedOn", "2026-12-01", "description", "현금",
                    "amount", 1000, "txType", "EXPENSE", "category", "Groceries"), h);
            case "PATCH /api/v1/me/transactions/1" -> patchJson(path, json("amount", 2000), h);
            case "PATCH /api/v1/me/transactions/1/expense-type" -> patchJson(path, json("expenseType", "FIXED"), h);
            case "POST /api/v1/me/imports" -> postMultipart(path, "x6.csv",
                    "Date,Description,Amount,Transaction Type,Category,Account Name\n12/01/2026,Shop,10.00,debit,Groceries,Card\n"
                            .getBytes(StandardCharsets.UTF_8), Map.of("sourceType", "KAGGLE_PERSONAL_FINANCE"), h);
            case "POST /api/v1/me/runway/simulations" -> postJson(path, json("currentBalance", 1_000_000, "payCycle", "MONTHLY",
                    "payAmount", 3_000_000, "payday", 25), h);
            case "POST /api/v1/me/income-simulations" -> postJson(path, json("requestedMonthlyIncome", 3_500_000), h);
            case "PATCH /api/v1/me/alerts/1/read" -> patchJson(path, "{}", h);
            default -> switch (method) {
                case "GET" -> get(path, h);
                case "DELETE" -> delete(path, h);
                default -> throw new IllegalArgumentException(method + " " + path);
            };
        };
    }

    private static void assertEmailNotVerified(Res r, String traceId) {
        assertThat(r.status()).isEqualTo(403);
        assertThat(r.header("Content-Type")).startsWith("application/json");
        JsonNode body = r.json();
        assertThat(body.get("code").asString()).isEqualTo("EMAIL_NOT_VERIFIED");
        assertThat(body.get("message").asString()).isEqualTo(MESSAGE);
        assertThat(body.get("traceId").asString()).isEqualTo(traceId);
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message", "timestamp", "traceId");
    }

    private static void assertUnauthorized(Res r) {
        assertThat(r.status()).isEqualTo(401);
        assertThat(r.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
    }

    /** 금융 데이터·버전·이벤트·멱등성 키·계정 토큰 상태 (계약 15·17) */
    private Map<String, Object> state(long userId) {
        Map<String, Object> s = new LinkedHashMap<>(jdbcTemplate.queryForMap(
                "SELECT ledger_version, analysis_version, token_version, email_verified_at, password_hash FROM users WHERE id = ?",
                userId));
        for (String table : new String[] {"transactions", "financial_profiles", "import_batches", "idempotency_keys",
                "outbox_events", "alerts", "monthly_pattern_snapshots", "account_tokens"}) {
            s.put(table, jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class));
        }
        return s;
    }

    /**
     * 미인증 사용자가 이미 가진 수동 거래(TEST DB fixture, 보호된 jdbcTemplate). 금융 API가 막혀 있어 API로는 만들 수 없다.
     * 인증 완료 사용자라면 PATCH·DELETE·분류 변경이 모두 허용되는 상태(MANUAL·미삭제·VARIABLE·미확정)로 만든다.
     */
    private long existingManualTx(long userId) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, row_fingerprint)
                VALUES (?, 'MANUAL', DATE '2026-12-01', 'x6 gate existing', 'x6 gate existing', 12345, 'EXPENSE', 'Groceries',
                    'VARIABLE', 'DEFAULT', ?)
                RETURNING id""", Long.class, userId, UUID.randomUUID().toString().replace("-", "").repeat(2));
    }

    /** 거래 행 전체(실제 스키마의 모든 컬럼) */
    private Map<String, Object> txRow(long txId) {
        return new LinkedHashMap<>(jdbcTemplate.queryForMap("SELECT * FROM transactions WHERE id = ?", txId));
    }

    private Set<String> storedFiles() {
        return storage.list().stream().map(ImportFileStorage.StoredFile::name).collect(Collectors.toSet());
    }

    // ------------------------------------------------------------------ 1·2·15·16·17·18

    @Test
    void everyFinancialCallOfAnUnverifiedUserIs403EmailNotVerifiedWithoutAnySideEffect() throws Exception {
        Account a = unverified("x6-gate-block@example.com");
        long txId = existingManualTx(a.id());                               // fixture 준비(차단 요청과 분리): 기준선은 이 뒤에 잡는다
        assertThat(jdbcTemplate.queryForObject("SELECT email_verified_at IS NULL FROM users WHERE id = ?", Boolean.class, a.id()))
                .isTrue();                                                  // 실제로 미인증
        Map<String, Object> txBefore = txRow(txId);
        assertThat(txBefore.get("deleted_at")).isNull();
        Map<String, Object> before = state(a.id());
        Set<String> filesBefore = storedFiles();
        capturedMail.expect(1);

        int i = 0;
        for (String[] c : FINANCIAL) {
            String traceId = "trace-x6-" + (++i);
            Res r = call(c[0], c[1], a.jwt(), traceId);
            assertEmailNotVerified(r, traceId);
        }

        assertThat(i).isEqualTo(17);

        // 실제로 존재하는 기존 거래 id로 수정·삭제·분류 변경 (형식이 맞는 요청)
        String base = "/api/v1/me/transactions/" + txId;
        String[] h = {"Authorization", bearer(a.jwt()), "X-Request-Id", "trace-x6-tx-patch", "Idempotency-Key", "x6-gate-" + UUID.randomUUID()};
        assertEmailNotVerified(patchJson(base, json("amount", 2000, "description", "changed"), h), "trace-x6-tx-patch");
        h = new String[] {"Authorization", bearer(a.jwt()), "X-Request-Id", "trace-x6-tx-delete", "Idempotency-Key", "x6-gate-" + UUID.randomUUID()};
        assertEmailNotVerified(delete(base, h), "trace-x6-tx-delete");
        h = new String[] {"Authorization", bearer(a.jwt()), "X-Request-Id", "trace-x6-tx-type", "Idempotency-Key", "x6-gate-" + UUID.randomUUID()};
        assertEmailNotVerified(patchJson(base + "/expense-type", json("expenseType", "FIXED"), h), "trace-x6-tx-type");
        assertThat(txRow(txId)).isEqualTo(txBefore);                        // 금액·내용·분류·버전·updated_at·deleted_at 등 모든 컬럼 불변

        assertThat(state(a.id())).isEqualTo(before);                       // 15·17: DB·버전·Outbox·멱등성 키 불변
        assertThat(storedFiles()).isEqualTo(filesBefore);                   // 16: multipart 파일 저장 없음
        verifyNoInteractions(AopTestUtils.<AnalyticsClient>getUltimateTargetObject(analytics));   // 18
        assertThat(capturedMail.awaitDelivered(1)).isFalse();               // 메일 없음
        assertThat(capturedMail.sent()).isEmpty();
    }

    // ------------------------------------------------------------------ 3

    @Test
    void missingForgedExpiredAndStaleVersionTokensAre401BeforeTheEmailCheck() {
        Account a = unverified("x6-gate-401@example.com");
        String forged = sign("another-secret-that-is-long-enough-for-hs256-0123456789", a.id(), c -> { });
        String expired = sign(TEST_JWT_SECRET, a.id(), c -> c.issuedAt(T0.minusSeconds(7200)).expiresAt(T0.minusSeconds(3600)));
        String staleVersion = sign(TEST_JWT_SECRET, a.id(), c -> c.claim("ver", 5L));

        for (String[] c : FINANCIAL) {
            assertUnauthorized(call(c[0], c[1], null, "trace-x6-none"));
            assertUnauthorized(call(c[0], c[1], forged, "trace-x6-forged"));
            assertUnauthorized(call(c[0], c[1], expired, "trace-x6-expired"));
            assertUnauthorized(call(c[0], c[1], staleVersion, "trace-x6-ver"));
        }
        assertThat(get("/api/v1/me/transactions", "Authorization", bearer(a.jwt())).status()).isEqualTo(403);   // 정상 JWT만 403
    }

    // ------------------------------------------------------------------ 4·5·6·7·9

    @Test
    void theExactExemptMeCallsAndPublicApisStayReachableForAnUnverifiedUser() throws Exception {
        Account a = unverified("x6-gate-exempt@example.com");

        Res me = get("/api/v1/me", "Authorization", bearer(a.jwt()));                        // 4
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.json().get("emailVerified").asBoolean()).isFalse();

        assertThat(get("/api/v1/categories").status()).isEqualTo(200);                        // 9 (토큰 없이)
        assertThat(get("/api/v1/categories", "Authorization", bearer(a.jwt())).status()).isEqualTo(200);

        clock.set(T0.plusSeconds(60));                                                        // 7: 재요청 최소 간격 60초
        capturedMail.expect(1);
        Res resend = postJson("/api/v1/auth/email-verification/request", "", "Authorization", bearer(a.jwt()));
        assertThat(resend.status()).isEqualTo(202);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        capturedMail.clear();
        assertUnauthorized(postJson("/api/v1/auth/email-verification/request", ""));          // 재요청은 계속 JWT 필요

        Res change = putJson("/api/v1/me/password", json("currentPassword", PASSWORD, "newPassword", NEW_PASSWORD),
                "Authorization", bearer(a.jwt()));                                            // 6
        assertThat(change.status()).isEqualTo(204);
        String next = login("x6-gate-exempt@example.com", NEW_PASSWORD);

        assertThat(postJson("/api/v1/me/logout-all", "", "Authorization", bearer(next)).status()).isEqualTo(204);   // 5
        assertUnauthorized(get("/api/v1/me", "Authorization", bearer(next)));
        assertThat(jdbcTemplate.queryForObject("SELECT email_verified_at IS NULL FROM users WHERE id = ?", Boolean.class, a.id()))
                .isTrue();                                                                    // 예외 경로는 인증 상태를 바꾸지 않는다
    }

    /**
     * PY Y2 (설계 §4·§4.1, 의도된 계약 변경의 별도 단언): 금융 17개 목록은 그대로 두고, 비금융 인증 필요 API인 사진 등록 {@code PUT}은 미인증이면
     * 403(요청 제한·파일·DB 변화 없음), 사진 조회 {@code GET}(204)·삭제 {@code DELETE}(no-op 200)는 미인증에도 허용된다.
     */
    @Test
    void profileImagePutIs403ForAnUnverifiedUserWhileGetAndDeleteStayReachable() {
        Account a = unverified("y2-gate-unverified@example.com");
        Map<String, Object> before = state(a.id());
        byte[] png = com.soloproject.backend.support.ProfileImageFixtures.png(64, 64, java.awt.Color.RED);
        Res put = putMultipartFile("/api/v1/me/profile-image", "me.png", "image/png", png, false,
                "Authorization", bearer(a.jwt()), "X-Request-Id", "y2-gate-put", "If-Match", "\"0\"");
        assertEmailNotVerified(put, "y2-gate-put");
        assertThat(com.soloproject.backend.global.ratelimit.RateLimiterTestAccess.currentCount(rateLimiter,
                com.soloproject.backend.global.ratelimit.RateLimitPolicy.PROFILE_IMAGE_UPLOAD_USER, Long.toString(a.id()))).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT profile_image_key IS NULL AND profile_version = 0 FROM users WHERE id = ?",
                Boolean.class, a.id())).isTrue();

        BinaryRes image = getBytes("/api/v1/me/profile-image", "Authorization", bearer(a.jwt()));
        assertThat(image.status()).isEqualTo(204);
        Res remove = delete("/api/v1/me/profile-image", "Authorization", bearer(a.jwt()), "If-Match", "\"0\"");
        assertThat(remove.status()).isEqualTo(200);
        assertThat(remove.header("ETag")).isEqualTo("\"0\"");
        assertThat(remove.json().get("hasProfileImage").asBoolean()).isFalse();
        assertThat(state(a.id())).isEqualTo(before);

        // 인증 완료 사용자는 같은 등록 요청이 통과한다(403 이유가 이메일 인증뿐임을 확인)
        String verified = signupVerifiedAndLogin("y2-gate-verified@example.com", PASSWORD);
        Res ok = putMultipartFile("/api/v1/me/profile-image", "me.png", "image/png", png, false,
                "Authorization", bearer(verified), "If-Match", "\"0\"");
        assertThat(ok.status()).isEqualTo(200);
    }

    /**
     * PY Y3 (설계 §4·§5.7, 의도된 계약 변경의 별도 단언): 금융 17개 목록은 그대로 두고, 회원 탈퇴 {@code POST /api/v1/me/withdrawal}은
     * 이메일 인증 예외라 미인증 사용자도 탈퇴할 수 있다(204, 사용자 행 삭제, 감사 1건). 인증 상태를 바꾸는 경로가 아니다.
     */
    @Test
    void anUnverifiedUserCanWithdrawBecauseWithdrawalIsExemptFromEmailVerification() {
        Account a = unverified("y3-gate-unverified@example.com");
        assertEmailNotVerified(call("GET", "/api/v1/me/transactions", a.jwt(), "y3-gate-before"), "y3-gate-before");
        Res r = postJson("/api/v1/me/withdrawal", json("currentPassword", PASSWORD), "Authorization", bearer(a.jwt()));
        assertThat(r.status()).as(r.body()).isEqualTo(204);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM users WHERE id = ?", Long.class, a.id())).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM admin_audit_logs WHERE action = 'ACCOUNT_WITHDRAWAL' AND target_id = ?",
                Long.class, a.id())).isOne();
    }

    // ------------------------------------------------------------------ 8·10·11

    @Test
    void theSameJwtMovesFrom403To200AfterTheRealConfirmationWithoutANewToken() {
        Account a = unverified("x6-gate-confirm@example.com");
        long versionBefore = jdbcTemplate.queryForObject("SELECT token_version FROM users WHERE id = ?", Long.class, a.id());
        assertEmailNotVerified(call("GET", "/api/v1/me/transactions", a.jwt(), "trace-x6-before"), "trace-x6-before");

        Res confirm = postJson("/api/v1/auth/email-verification/confirm", json("token", a.verificationToken()));   // 8: 인증 없이
        assertThat(confirm.status()).isEqualTo(204);

        assertThat(get("/api/v1/me/transactions", "Authorization", bearer(a.jwt())).status()).isEqualTo(200);   // 11: 같은 JWT
        assertThat(call("POST", "/api/v1/me/transactions", a.jwt(), "trace-x6-after").status()).isEqualTo(201);  // 10
        assertThat(get("/api/v1/me/alerts", "Authorization", bearer(a.jwt())).status()).isEqualTo(200);
        assertThat(jdbcTemplate.queryForObject("SELECT token_version FROM users WHERE id = ?", Long.class, a.id()))
                .isEqualTo(versionBefore);                                                   // JWT 재발급·버전 변경 없음
    }

    // ------------------------------------------------------------------ 12·13

    @Test
    void afterAPasswordResetTheNewLoginUsesFinancialApisAndThePreviousJwtStays401() throws Exception {
        String email = "x6-gate-reset@example.com";
        Account a = unverified(email);
        capturedMail.expect(1);
        assertThat(postJson("/api/v1/auth/password-reset/request", json("email", email)).status()).isEqualTo(202);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        Matcher m = RESET_LINK.matcher(capturedMail.sent().getFirst().body());
        assertThat(m.find()).isTrue();
        capturedMail.clear();
        capturedMail.expect(1);

        assertThat(postJson("/api/v1/auth/password-reset/confirm", json("token", m.group(1), "newPassword", NEW_PASSWORD))
                .status()).isEqualTo(204);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();                                 // 성공 안내 메일 도착 후 진행

        assertUnauthorized(get("/api/v1/me/transactions", "Authorization", bearer(a.jwt())));   // 13: 401이 403보다 먼저
        String fresh = login(email, NEW_PASSWORD);
        assertThat(get("/api/v1/me", "Authorization", bearer(fresh)).json().get("emailVerified").asBoolean()).isTrue();   // R13
        assertThat(get("/api/v1/me/transactions", "Authorization", bearer(fresh)).status()).isEqualTo(200);              // 12
        assertThat(call("POST", "/api/v1/me/transactions", fresh, "trace-x6-reset").status()).isEqualTo(201);
    }

    // ------------------------------------------------------------------ 10·14

    @Test
    void verifiedUsersReachEveryFinancialControllerAndOwnershipStays404() {
        String tokenA = signupVerifiedAndLogin("x6-gate-a@example.com", PASSWORD);
        String tokenB = signupVerifiedAndLogin("x6-gate-b@example.com", PASSWORD);
        Res created = call("POST", "/api/v1/me/transactions", tokenA, "trace-x6-own");
        assertThat(created.status()).isEqualTo(201);
        String txOfA = created.json().get("transaction").get("id").asString();

        String path = "/api/v1/me/transactions/" + txOfA;                                   // 14
        Res foreign = get(path, "Authorization", bearer(tokenB));
        assertThat(foreign.status()).isEqualTo(404);
        assertThat(foreign.json().get("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");
        assertThat(delete(path, "Authorization", bearer(tokenB)).status()).isEqualTo(404);
        assertThat(get(path, "Authorization", bearer(tokenA)).status()).isEqualTo(200);      // 소유자는 그대로 조회

        // 10: 인증 완료 사용자는 이메일 검사를 통과해 각 컨트롤러의 기존 응답을 받는다(업로드는 저장소 쓰기를 피하려 제외, ImportApi 테스트가 담당)
        for (String[] c : FINANCIAL) {
            if (c[1].equals("/api/v1/me/imports") && c[0].equals("POST")) {
                continue;
            }
            Res r = call(c[0], c[1], tokenB, "trace-x6-ok");
            assertThat(r.status()).as(c[0] + " " + c[1]).isNotIn(401, 403);
            if (!r.body().isEmpty()) {
                assertThat(r.body()).as(c[0] + " " + c[1]).doesNotContain("EMAIL_NOT_VERIFIED");
            }
        }
    }

    // ------------------------------------------------------------------ 19

    @Test
    void adminPathsStayGenericForbiddenRegardlessOfEmailVerification() {
        Account unverifiedUser = unverified("x6-gate-admin-u@example.com");
        String verifiedUser = signupVerifiedAndLogin("x6-gate-admin-v@example.com", PASSWORD);

        for (String jwt : new String[] {unverifiedUser.jwt(), verifiedUser}) {
            Res r = get(ADMIN_PATH, "Authorization", bearer(jwt));
            assertThat(r.status()).isEqualTo(403);
            assertThat(r.json().get("code").asString()).isEqualTo("FORBIDDEN");
            assertThat(r.json().get("message").asString()).isEqualTo("관리자 권한이 필요한 기능입니다.");   // X13 오류 문구 1-3 (이전: 공통 FORBIDDEN 문구)
        }
        assertUnauthorized(get(ADMIN_PATH));
    }

    // ------------------------------------------------------------------ 20

    @Test
    void unknownMeSubpathsAndUnsupportedMethodsAreBehindTheEmailCheck() {
        Account a = unverified("x6-gate-unknown-u@example.com");
        String verified = signupVerifiedAndLogin("x6-gate-unknown-v@example.com", PASSWORD);

        // 미인증: 이메일 검사가 경로 존재·메서드 지원 여부보다 먼저다(API §1.2에 문서화한 특성)
        assertEmailNotVerified(get("/api/v1/me/unknown", "Authorization", bearer(a.jwt()), "X-Request-Id", "t1"), "t1");
        assertEmailNotVerified(delete("/api/v1/me/forecast", "Authorization", bearer(a.jwt()), "X-Request-Id", "t2"), "t2");
        assertEmailNotVerified(postJson("/api/v1/me", "{}", "Authorization", bearer(a.jwt()), "X-Request-Id", "t3"), "t3");
        assertEmailNotVerified(get("/api/v1/me/password", "Authorization", bearer(a.jwt()), "X-Request-Id", "t4"), "t4");
        assertEmailNotVerified(get("/api/v1/me/logout-all", "Authorization", bearer(a.jwt()), "X-Request-Id", "t5"), "t5");

        // 인증 완료: 기존 404·405가 그대로
        assertThat(get("/api/v1/me/unknown", "Authorization", bearer(verified)).status()).isEqualTo(404);
        assertThat(delete("/api/v1/me/forecast", "Authorization", bearer(verified)).status()).isEqualTo(405);
        assertThat(postJson("/api/v1/me", "{}", "Authorization", bearer(verified)).status()).isEqualTo(405);

        // 토큰 없음: 401이 먼저
        assertUnauthorized(get("/api/v1/me/unknown"));
    }
}
