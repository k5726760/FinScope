package com.soloproject.backend.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import com.soloproject.backend.support.PostgresIntegrationTest;

/**
 * PX X2 V8 {@code account_tokens} 제약 (SCHEMA §12.2, AGENTS §8 "새 CHECK마다 NULL로 잘못된 행"). 테스트 전용 DB에서만 실행한다.
 * 원문 토큰 컬럼·발송 결과 컬럼이 없는지도 확인한다.
 */
class AccountTokenSchemaIntegrationTest extends PostgresIntegrationTest {

    private static final String HASH_A = "a".repeat(64);
    private static final String HASH_B = "b".repeat(64);

    private long userId;

    @BeforeEach
    void user() {
        userId = jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES ('schema@example.com', '$2a$10$x', 'ROLE_USER') "
                        + "RETURNING id", Long.class);
    }

    private int insert(Object userIdValue, String purpose, String hash, String created, String expires, String used,
                       String revoked) {
        return jdbcTemplate.update("""
                INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at, used_at, revoked_at)
                VALUES (?, ?, ?, ?::timestamptz, ?::timestamptz, ?::timestamptz, ?::timestamptz)
                """, userIdValue, purpose, hash, created, expires, used, revoked);
    }

    private int valid(String purpose, String hash) {
        return insert(userId, purpose, hash, "2026-12-10T00:00:00Z", "2026-12-10T00:15:00Z", null, null);
    }

    @Test
    void columnsAreExactlyTheSpecifiedOnesWithoutRawTokenOrMailResultColumns() {
        List<String> columns = jdbcTemplate.queryForList("""
                SELECT column_name || ' ' || data_type || ' ' || is_nullable FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'account_tokens' ORDER BY ordinal_position
                """, String.class);
        assertThat(columns).containsExactly("id bigint NO", "user_id bigint NO", "purpose character varying NO",
                "token_hash character NO", "created_at timestamp with time zone NO",
                "expires_at timestamp with time zone NO", "used_at timestamp with time zone YES",
                "revoked_at timestamp with time zone YES");
        assertThat(jdbcTemplate.queryForList("""
                SELECT indexname FROM pg_indexes WHERE schemaname = 'public' AND tablename = 'account_tokens' ORDER BY 1
                """, String.class)).containsExactly("account_tokens_pkey", "idx_account_tokens_user_purpose_created",
                "uq_account_tokens_active", "uq_account_tokens_token_hash");
        assertThat(jdbcTemplate.queryForObject("SELECT indexdef FROM pg_indexes WHERE indexname = 'uq_account_tokens_active'",
                String.class)).contains("(user_id, purpose)").contains("used_at IS NULL").contains("revoked_at IS NULL")
                .doesNotContain("now()").doesNotContain("expires_at");
    }

    @Test
    void validRowIsAccepted() {
        assertThat(valid("PASSWORD_RESET", HASH_A)).isEqualTo(1);
        assertThat(valid("EMAIL_VERIFICATION", HASH_B)).isEqualTo(1);   // 목적이 다르면 각각 1개씩
    }

    @Test
    void nullsAndInvalidValuesAreRejectedByEveryConstraint() {
        String c = "2026-12-10T00:00:00Z";
        String e = "2026-12-10T00:15:00Z";
        // NOT NULL
        assertThatThrownBy(() -> insert(null, "PASSWORD_RESET", HASH_A, c, e, null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(userId, null, HASH_A, c, e, null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(userId, "PASSWORD_RESET", null, c, e, null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(userId, "PASSWORD_RESET", HASH_A, null, e, null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(userId, "PASSWORD_RESET", HASH_A, c, null, null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        // 목적 CHECK
        assertThatThrownBy(() -> insert(userId, "SESSION", HASH_A, c, e, null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(userId, "password_reset", HASH_A, c, e, null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        // 해시 형식: 대문자·짧음·16진 아님
        assertThatThrownBy(() -> insert(userId, "PASSWORD_RESET", "A".repeat(64), c, e, null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(userId, "PASSWORD_RESET", "a".repeat(63), c, e, null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(userId, "PASSWORD_RESET", "g".repeat(64), c, e, null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        // 만료 > 생성
        assertThatThrownBy(() -> insert(userId, "PASSWORD_RESET", HASH_A, c, c, null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        // 사용과 폐기를 동시에
        assertThatThrownBy(() -> insert(userId, "PASSWORD_RESET", HASH_A, c, e, c, c))
                .isInstanceOf(DataIntegrityViolationException.class);
        // 없는 사용자 FK
        assertThatThrownBy(() -> insert(userId + 1000, "PASSWORD_RESET", HASH_A, c, e, null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens", Integer.class)).isZero();
    }

    @Test
    void oneActiveTokenPerUserAndPurposeButFinishedOnesMayAccumulate() {
        valid("PASSWORD_RESET", HASH_A);
        assertThatThrownBy(() -> valid("PASSWORD_RESET", HASH_B)).isInstanceOf(DataIntegrityViolationException.class);
        // 만료 시각이 지났어도 사용·폐기 전이면 활성으로 본다(현재 시각 비교 없음)
        jdbcTemplate.update("UPDATE account_tokens SET created_at = '2000-01-01Z', expires_at = '2000-01-01T00:15:00Z'");
        assertThatThrownBy(() -> valid("PASSWORD_RESET", HASH_B)).isInstanceOf(DataIntegrityViolationException.class);
        jdbcTemplate.update("UPDATE account_tokens SET revoked_at = '2000-01-01T00:01:00Z'");
        assertThat(valid("PASSWORD_RESET", HASH_B)).isEqualTo(1);
        jdbcTemplate.update("UPDATE account_tokens SET used_at = '2026-12-10T00:01:00Z' WHERE token_hash = ?", HASH_B);
        assertThat(valid("PASSWORD_RESET", "c".repeat(64))).isEqualTo(1);
    }

    @Test
    void tokenHashIsGloballyUnique() {
        valid("PASSWORD_RESET", HASH_A);
        long other = jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES ('other@example.com', '$2a$10$x', 'ROLE_USER') "
                        + "RETURNING id", Long.class);
        assertThatThrownBy(() -> insert(other, "EMAIL_VERIFICATION", HASH_A, "2026-12-10T00:00:00Z",
                "2026-12-11T00:00:00Z", null, null)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void deletingTheUserCascadesToItsTokens() {
        valid("PASSWORD_RESET", HASH_A);
        valid("EMAIL_VERIFICATION", HASH_B);
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", userId);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens", Integer.class)).isZero();
    }
}
