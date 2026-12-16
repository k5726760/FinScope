package com.soloproject.backend.account.withdrawal;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.account.profile.image.ProfileImageStorage;
import com.soloproject.backend.account.profile.image.ProfileImageTestAccess;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.importbatch.ImportFileStorage;
import com.soloproject.backend.importbatch.ImportWorker;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.ProfileImageFixtures;

/**
 * PY Y3 회원 탈퇴 통합 테스트 공통 (TEST DB, 테스트 전용 사진·업로드 폴더, 직접 만든 합성 데이터만). 사용자 데이터 표 전수 집계, 다른 사용자
 * 데이터 지문, 보존 대상 표 지문을 제공한다. 각 테스트 뒤에 탈퇴 쓰기 지점의 장애 주입·멈춤과 사진 삭제 실패 주입을 되돌린다.
 */
public abstract class WithdrawalTestSupport extends HttpApiTest {

    protected static final String PASSWORD = "Passw0rd!y3";
    protected static final String WRONG = "Wrong-pass-y3";
    protected static final String PATH = "/api/v1/me/withdrawal";

    /** users(id)를 user_id로 참조하는(ON DELETE CASCADE) 사용자 데이터 표 9개 */
    protected static final List<String> USER_TABLES = List.of("financial_profiles", "transactions", "import_batches",
            "idempotency_keys", "monthly_pattern_snapshots", "outbox_events", "outbox_recoveries", "alerts", "account_tokens");

    protected record Account(long id, String email, String jwt) {
    }

    @Autowired protected WithdrawalWriter withdrawalWriter;
    @Autowired protected ProfileImageStorage profileImageStorage;
    @Autowired protected ImportFileStorage importFileStorage;
    @Autowired protected ImportWorker importWorker;

    @BeforeEach
    void clearPhotoFolder() {
        ProfileImageTestAccess.clear(profileImageStorage);
    }

    @AfterEach
    void clearInjectedFaults() {
        WithdrawalTestHooks.clear(withdrawalWriter);
        ProfileImageTestAccess.failDeletes(profileImageStorage, false);
    }

    // ------------------------------------------------------------------ 계정

    protected long userId(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    protected Account verified(String email) {
        String jwt = signupVerifiedAndLogin(email, PASSWORD);
        return new Account(userId(email), email, jwt);
    }

    protected Account unverified(String email) {
        String jwt = signupAndLogin(email, PASSWORD);
        return new Account(userId(email), email, jwt);
    }

    /** 역할을 바꾼 뒤 다시 로그인한다(역할 변경은 token_version을 올리지 않는 테스트용 직접 UPDATE이므로 기존 토큰도 유효하지만 새로 받는다) */
    protected Account admin(String email) {
        Account a = verified(email);
        assertThat(jdbcTemplate.update("UPDATE users SET role = 'ROLE_ADMIN' WHERE id = ?", a.id())).isOne();
        return new Account(a.id(), email, login(email));
    }

    protected String login(String email) {
        RateLimiterTestAccess.reset(rateLimiter);
        Res r = postJson("/api/v1/auth/login", signupJson(email, PASSWORD));
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json().get("accessToken").asString();
    }

    protected String[] auth(Account a, String... extra) {
        String[] h = new String[2 + extra.length];
        h[0] = "Authorization";
        h[1] = bearer(a.jwt());
        System.arraycopy(extra, 0, h, 2, extra.length);
        return h;
    }

    protected Res withdraw(Account a, String password, String... extra) {
        return postJson(PATH, json("currentPassword", password), auth(a, extra));
    }

    // ------------------------------------------------------------------ 합성 데이터

    /** 사용자 데이터 표 9개 모두에 행을 만들고, 업로드 원본 2개(완료·대기)와 프로필 사진 1개를 테스트 폴더에 만든다 */
    protected Seeded seed(Account a) {
        Res profile = putJson("/api/v1/me/financial-profile", json("currentBalance", 5_000_000, "balanceAsOf", "2019-10-01",
                "payCycle", "MONTHLY", "payAmount", 3_000_000, "payday", 25), auth(a));
        assertThat(profile.status()).as(profile.body()).isEqualTo(201);
        Res manual = postJson("/api/v1/me/transactions", json("transactedOn", "2019-09-28", "description", "y3-manual",
                "amount", 1000, "txType", "EXPENSE", "category", "Groceries"), auth(a, "Idempotency-Key", "y3-" + a.id()));
        assertThat(manual.status()).as(manual.body()).isEqualTo(201);
        // 업로드 1: 워커로 완료(파일은 7일 보존 대상이라 남아 있다)
        Res done = upload(a, "y3-done-" + a.id(), "1/1/2019,Amazon,11.11,debit,Shopping,Platinum Card");
        assertThat(done.status()).as(done.body()).isEqualTo(202);
        importWorker.drain();
        // 업로드 2: 대기(PENDING)
        Res pending = upload(a, "y3-pending-" + a.id(), "1/2/2019,Market,2.22,debit,Shopping,Platinum Card");
        assertThat(pending.status()).as(pending.body()).isEqualTo(202);
        // 환불 쌍(원거래 NO ACTION FK), 알림, 스냅샷, DEAD 이벤트와 진행 중 복구(active_event_id NO ACTION FK), 계정 토큰
        long original = jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, row_fingerprint)
                VALUES (?, 'CSV', DATE '2019-09-22', 'y3-original', 'y3-original', 5000, 'EXPENSE', 'Restaurants', 'VARIABLE',
                    'DEFAULT', ?) RETURNING id""", Long.class, a.id(), fingerprint());
        jdbcTemplate.update("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, entry_kind, category, expense_type, classification_reason, row_fingerprint, is_excluded,
                    exclusion_reason, refund_of_id)
                VALUES (?, 'CSV', DATE '2019-09-23', 'y3-refund', 'y3-refund', 5000, 'EXPENSE', 'REFUND', 'Restaurants', NULL,
                    'DEFAULT', ?, TRUE, 'REFUND_MATCHED', ?)""", a.id(), fingerprint(), original);
        jdbcTemplate.update("""
                INSERT INTO alerts (user_id, transaction_id, alert_type, alert_date, message, payload, created_at)
                VALUES (?, ?, 'ANOMALY_DETECTED', DATE '2019-09-30', 'm', '{"amount_krw":5000,"anomaly_score":"3.100"}'::jsonb,
                    now())""", a.id(), original);
        jdbcTemplate.update("""
                INSERT INTO monthly_pattern_snapshots (user_id, target_month, as_of_date, ledger_version, analysis_version,
                    profile_version, fixed_monthly_total, variable_daily_average, predicted_monthly_expense, fixed_schedule,
                    anomaly_total, basis_months, observed_days, low_confidence, analytics_version, generated_at,
                    long_term_monthly_expense, coverage_ratio)
                VALUES (?, DATE '2019-10-01', DATE '2019-10-01', 0, 0, 0, 520000, 189.67, 525880,
                    '[{"name":"Rent","amount":520000,"billing_day":5}]'::jsonb, 900000, 3, 92, FALSE, 'rules-v4.1', now(),
                    525774, 1.00)""", a.id());
        UUID dead = UUID.randomUUID();
        UUID active = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status,
                    retry_count, last_error, dead_at)
                VALUES (?, 'TRANSACTION', 1, ?, 'ClassificationRequested', '{"trigger":"MANUAL_CREATED"}', 'DEAD', 5,
                    'SERVER_ERROR:500', now())""", dead, a.id());
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status)
                VALUES (?, 'TRANSACTION', 1, ?, 'ClassificationRequested', '{"trigger":"MANUAL_CREATED"}', 'PENDING')""",
                active, a.id());
        jdbcTemplate.update("""
                INSERT INTO outbox_recoveries (root_event_id, user_id, root_stage, current_stage, current_dead_event_id,
                    active_event_id, attempt, status, failed_at, failed_at_source, created_at, updated_at)
                VALUES (?, ?, 'ClassificationRequested', 'ClassificationRequested', ?, ?, 1, 'IN_PROGRESS', now(), 'RECORDED',
                    now(), now())""", dead, a.id(), dead, active);
        jdbcTemplate.update("""
                INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at)
                VALUES (?, 'PASSWORD_RESET', ?, now() - interval '1 minute', now() + interval '10 minutes')""",
                a.id(), UUID.randomUUID().toString().replace("-", "").repeat(2));
        // 프로필 사진(Y2 실제 API, 합성 PNG)
        Res photo = putMultipartFile("/api/v1/me/profile-image", "me.png", "image/png",
                ProfileImageFixtures.png(64, 64, java.awt.Color.BLUE), false, auth(a, "If-Match", "\"0\""));
        assertThat(photo.status()).as(photo.body()).isEqualTo(200);
        String photoKey = jdbcTemplate.queryForObject("SELECT profile_image_key FROM users WHERE id = ?", String.class, a.id());
        List<String> csv = jdbcTemplate.queryForList("SELECT file_path FROM import_batches WHERE user_id = ? ORDER BY id",
                String.class, a.id());
        assertThat(csv).hasSize(2).allMatch(importFileStorage::exists);
        assertThat(photoPath(photoKey)).exists();
        for (String t : USER_TABLES) {
            assertThat(count(t, a.id())).as(t).isPositive();
        }
        return new Seeded(csv, photoKey);
    }

    protected record Seeded(List<String> csvFiles, String photoKey) {
    }

    protected Res upload(Account a, String key, String row) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("sourceType", "KAGGLE_SAMPLE");
        fields.put("exchangeRate", "1345");
        byte[] file = ("Date,Description,Amount,Transaction Type,Category,Account Name\n" + row + "\n").getBytes(StandardCharsets.UTF_8);
        return postMultipart("/api/v1/me/imports", "y3.csv", file, fields, auth(a, "Idempotency-Key", key));
    }

    protected static String fingerprint() {
        return UUID.randomUUID().toString().replace("-", "").repeat(2);
    }

    protected Path photoPath(String key) {
        return ProfileImageTestAccess.root(profileImageStorage).resolve(key);
    }

    // ------------------------------------------------------------------ 집계·지문

    protected long count(String table, long userId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM " + table + " WHERE user_id = ?", Long.class, userId);
    }

    protected boolean userExists(long userId) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject("SELECT EXISTS(SELECT 1 FROM users WHERE id = ?)", Boolean.class, userId));
    }

    /** 사용자 행 + 사용자 데이터 표 9개의 그 사용자 행 전체 내용(정렬된 JSON 문자열) */
    protected Map<String, String> userDigest(long userId) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("users", jdbcTemplate.queryForObject("SELECT coalesce(string_agg(to_jsonb(x)::text, '|' ORDER BY to_jsonb(x)::text), '') "
                + "FROM users x WHERE id = ?", String.class, userId));
        for (String t : USER_TABLES) {
            m.put(t, jdbcTemplate.queryForObject("SELECT coalesce(string_agg(to_jsonb(x)::text, '|' ORDER BY to_jsonb(x)::text), '') "
                    + "FROM " + t + " x WHERE user_id = ?", String.class, userId));
        }
        return m;
    }

    /** 표 전체 내용 지문 */
    protected String tableDigest(String table) {
        return jdbcTemplate.queryForObject("SELECT coalesce(string_agg(to_jsonb(x)::text, '|' ORDER BY to_jsonb(x)::text), '') FROM "
                + table + " x", String.class);
    }

    protected long withdrawalAudits(long targetId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM admin_audit_logs WHERE action = 'ACCOUNT_WITHDRAWAL' AND target_id = ?",
                Long.class, targetId);
    }

    protected long allWithdrawalAudits() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM admin_audit_logs WHERE action = 'ACCOUNT_WITHDRAWAL'", Long.class);
    }

    protected static void assertNoFile(Path p) {
        assertThat(Files.exists(p)).as(p.getFileName().toString()).isFalse();
    }
}
