package com.soloproject.backend.account.withdrawal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;

import com.soloproject.backend.global.security.AuthenticatedUserToken;

import com.soloproject.backend.global.exception.WithdrawnUserForeignKeyResolver;

/**
 * 통합 테스트 (PY Y3, SPEC §11.4, 설계 §6.1·§7.3): 23503 → 401 변환의 FK 허용 목록이 실제 스키마의 {@code users(id)} 참조 FK와
 * 정확히 같고, 각 FK의 삭제 정책이 설계 기록(CASCADE 9·SET NULL 6)과 같다. 스키마가 바뀌면 이 테스트가 먼저 실패한다.
 * 실제 PostgreSQL이 낸 23503(드라이버 예외·제약 이름)으로 변환 조건을 확인한다: 인증 주체 행이 없고 허용 FK면 401 대상, 사용자 행이 있는
 * 실제 무결성 오류·허용 목록 밖 FK·인증 주체 없음은 대상 아님(500 유지). 재확인 조회는 실패한 문장 뒤 새 트랜잭션에서 한다.
 */
class WithdrawalForeignKeyY3IntegrationTest extends WithdrawalTestSupport {

    @Autowired private WithdrawnUserForeignKeyResolver resolver;

    @AfterEach
    void clearPrincipal() {
        SecurityContextHolder.clearContext();
    }

    private static void principal(long userId) {
        Instant now = Instant.now();
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "HS256").subject(Long.toString(userId)).claim("ver", 0L)
                .issuedAt(now).expiresAt(now.plusSeconds(600)).build();
        SecurityContextHolder.getContext().setAuthentication(
                new AuthenticatedUserToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_USER")), Long.toString(userId), true));
    }

    /** 실제 PostgreSQL에서 FK 위반을 일으켜 Spring이 번역한 예외를 받는다(문장 하나, 자동 커밋이라 남는 행 없음) */
    private DataIntegrityViolationException realFkViolation(String sql, Object... args) {
        try {
            jdbcTemplate.update(sql, args);
        } catch (DataIntegrityViolationException e) {
            return e;
        }
        throw new AssertionError("expected a foreign key violation");
    }

    private DataIntegrityViolationException accountTokenFor(long userId) {
        return realFkViolation("INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at) "
                + "VALUES (?, 'PASSWORD_RESET', repeat('a', 64), now(), now() + interval '10 minutes')", userId);
    }

    @Test
    void realPostgresViolationsMapOnlyWhenTheUserRowIsGoneAndTheForeignKeyIsAllowed() {
        Account gone = verified("y3-fk-gone@example.com");
        Account alive = verified("y3-fk-alive@example.com");
        assertThat(withdraw(gone, PASSWORD).status()).isEqualTo(204);
        // 실패 요청 전 상태: 가입 때 정상 생성된 alive의 이메일 인증 토큰 1행(원문·해시는 읽지 않음), alerts 0행, alive 데이터 요약
        List<Map<String, Object>> tokensBefore = tokenRowsWithoutSecrets();
        assertThat(tokensBefore).singleElement().satisfies(r -> {
            assertThat(((Number) r.get("user_id")).longValue()).isEqualTo(alive.id());
            assertThat(r.get("purpose")).isEqualTo("EMAIL_VERIFICATION");
        });
        List<Map<String, Object>> alertsBefore = jdbcTemplate.queryForList("SELECT id, user_id FROM alerts ORDER BY id");
        assertThat(alertsBefore).isEmpty();
        Map<String, String> aliveBefore = userDigest(alive.id());

        principal(gone.id());                                                       // 네 조건 모두 → 401 대상
        assertThat(resolver.isWithdrawnUserViolation(accountTokenFor(gone.id()))).isTrue();

        principal(alive.id());                                                      // 인증 주체 행이 있음 → 실제 무결성 오류, 500 유지
        assertThat(resolver.isWithdrawnUserViolation(accountTokenFor(gone.id()))).isFalse();

        principal(gone.id());                                                       // 허용 목록 밖 FK(alerts → transactions)
        DataIntegrityViolationException other = realFkViolation("""
                INSERT INTO alerts (user_id, transaction_id, alert_type, alert_date, message, payload, created_at)
                VALUES (?, 999999999, 'ANOMALY_DETECTED', DATE '2019-09-30', 'm', '{}'::jsonb, now())""", alive.id());
        assertThat(resolver.isWithdrawnUserViolation(other)).isFalse();

        SecurityContextHolder.clearContext();                                       // 인증 주체 없음(백그라운드)
        assertThat(resolver.isWithdrawnUserViolation(accountTokenFor(gone.id()))).isFalse();
        // 실패 요청 뒤: FK 위반 INSERT가 만든 행 없음(PASSWORD_RESET 0, alerts 0), 기존 인증 토큰은 건수·식별자·상태 그대로
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens WHERE purpose = 'PASSWORD_RESET'", Long.class)).isZero();
        assertThat(tokenRowsWithoutSecrets()).isEqualTo(tokensBefore);
        assertThat(jdbcTemplate.queryForList("SELECT id, user_id FROM alerts ORDER BY id")).isEqualTo(alertsBefore);
        // 탈퇴 사용자 데이터 재생성 없음, 다른 사용자 데이터 불변
        assertThat(userExists(gone.id())).isFalse();
        for (String t : USER_TABLES) {
            assertThat(count(t, gone.id())).as(t).isZero();
        }
        assertThat(userDigest(alive.id())).isEqualTo(aliveBefore);
    }

    /** 계정 토큰 행의 비교용 요약(토큰 해시·원문 제외) */
    private List<Map<String, Object>> tokenRowsWithoutSecrets() {
        return jdbcTemplate.queryForList("SELECT id, user_id, purpose, created_at, expires_at, used_at, revoked_at "
                + "FROM account_tokens ORDER BY id");
    }

    @Test
    void theAllowlistEqualsEveryForeignKeyReferencingUsersAndTheDeletePoliciesMatchTheDesign() {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT conname, confdeltype::text AS del FROM pg_constraint
                WHERE contype = 'f' AND confrelid = 'users'::regclass ORDER BY conname""");
        Map<String, String> actual = new TreeMap<>();
        rows.forEach(r -> actual.put((String) r.get("conname"), (String) r.get("del")));

        assertThat(actual.keySet()).containsExactlyInAnyOrderElementsOf(WithdrawnUserForeignKeyResolver.USERS_FK_CONSTRAINTS);
        assertThat(actual.values().stream().filter("c"::equals).count()).isEqualTo(9);   // CASCADE
        assertThat(actual.values().stream().filter("n"::equals).count()).isEqualTo(6);   // SET NULL
        assertThat(actual).containsEntry("admin_audit_logs_actor_user_id_fkey", "n")
                .containsEntry("notices_created_by_fkey", "n").containsEntry("notices_updated_by_fkey", "n")
                .containsEntry("maintenance_windows_created_by_fkey", "n").containsEntry("maintenance_windows_updated_by_fkey", "n")
                .containsEntry("service_mode_updated_by_fkey", "n");
        for (String t : USER_TABLES) {
            assertThat(actual).containsEntry(t + "_user_id_fkey", "c");
        }
    }
}
