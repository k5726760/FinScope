package com.soloproject.backend.account;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@code account_tokens} 네이티브 SQL (PX X2, SCHEMA §12.2, SPEC §10.2·§10.3). 원문 토큰은 받지 않고 해시만 다룬다.
 * <p>
 * 잠금 순서(AGENTS §2 PX 계정 트랜잭션): 호출자는 같은 트랜잭션에서 먼저 {@code SET LOCAL lock_timeout} → ① users
 * {@code FOR NO KEY UPDATE}를 끝낸 뒤 이 클래스의 상태 변경({@link #revokeActive}·{@link #insert}·{@link #consume})을 부른다.
 * 토큰 행을 먼저 잠그고 users를 나중에 잠그는 경로는 만들지 않는다. {@link #findActiveUserId}는 잠그지 않는 조회다.
 * JPA 엔티티를 두지 않는다({@code CHAR(64)}와 {@code ddl-auto: validate} 타입 검증 차이를 피한다).
 */
@Repository
public class AccountTokenRepository {

    private final JdbcTemplate jdbc;

    public AccountTokenRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 같은 사용자·목적의 미소비 토큰(만료됐어도 사용·폐기 전이면 포함)을 폐기한다. 부분 UNIQUE상 많아야 1건 */
    public int revokeActive(long userId, AccountTokenPurpose purpose, Instant now) {
        return jdbc.update("""
                UPDATE account_tokens SET revoked_at = ?
                WHERE user_id = ? AND purpose = ? AND used_at IS NULL AND revoked_at IS NULL
                """, Timestamp.from(now), userId, purpose.name());
    }

    /** 새 토큰 행. 반환값은 {@code id} */
    public long insert(long userId, AccountTokenPurpose purpose, String tokenHash, Instant createdAt, Instant expiresAt) {
        Long id = jdbc.queryForObject("""
                INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?)
                RETURNING id
                """, Long.class, userId, purpose.name(), tokenHash, Timestamp.from(createdAt), Timestamp.from(expiresAt));
        if (id == null) {
            throw new IllegalStateException("account token insert returned no id");
        }
        return id;
    }

    /**
     * 잠금 없는 조회: 지금 소비할 수 있어 보이는 토큰의 사용자 id. users를 먼저 잠그기 위한 후보일 뿐이고, 최종 판정은 users 잠금 뒤의
     * {@link #consume} 조건부 UPDATE가 한다.
     */
    public Optional<Long> findActiveUserId(String tokenHash, AccountTokenPurpose purpose, Instant now) {
        List<Long> ids = jdbc.queryForList("""
                SELECT user_id FROM account_tokens
                WHERE token_hash = ? AND purpose = ? AND used_at IS NULL AND revoked_at IS NULL AND expires_at > ?
                """, Long.class, tokenHash, purpose.name(), Timestamp.from(now));
        return ids.stream().findFirst();
    }

    /**
     * 조건부 소비 (SPEC §10.2): 해시·목적·사용자가 맞고, 사용·폐기 전이며, {@code expires_at > now}일 때만 {@code used_at = now}.
     * {@code expires_at}과 같은 시각부터는 만료다. 0건이면 빈 값이며 어떤 이유(만료·사용·폐기·위조·목적 불일치)인지 구분하지 않는다.
     * 같은 토큰의 동시 소비는 같은 행의 UPDATE가 차례로 실행되어 하나만 성공한다.
     */
    public Optional<Long> consume(String tokenHash, AccountTokenPurpose purpose, long userId, Instant now) {
        List<Long> ids = jdbc.queryForList("""
                UPDATE account_tokens SET used_at = ?
                WHERE token_hash = ? AND purpose = ? AND user_id = ?
                  AND used_at IS NULL AND revoked_at IS NULL AND expires_at > ?
                RETURNING id
                """, Long.class, Timestamp.from(now), tokenHash, purpose.name(), userId, Timestamp.from(now));
        if (ids.size() > 1) {
            throw new IllegalStateException("account token consume affected unexpected rows");
        }
        return ids.stream().findFirst();
    }

    /** 요청 제한의 DB 기준 건수: {@code created_at > after}인 발급 수 (SPEC §10.3, 적용은 X4·X5) */
    public int countCreatedAfter(long userId, AccountTokenPurpose purpose, Instant after) {
        Integer n = jdbc.queryForObject("""
                SELECT count(*) FROM account_tokens WHERE user_id = ? AND purpose = ? AND created_at > ?
                """, Integer.class, userId, purpose.name(), Timestamp.from(after));
        return n == null ? 0 : n;
    }

    /** {@code created_at > after}인 발급 시각, 최근 순 (다음 발급 가능 시각 계산용, 적용은 X5) */
    public List<Instant> createdAtAfter(long userId, AccountTokenPurpose purpose, Instant after) {
        return jdbc.query("""
                SELECT created_at FROM account_tokens WHERE user_id = ? AND purpose = ? AND created_at > ?
                ORDER BY created_at DESC, id DESC
                """, (rs, n) -> rs.getTimestamp(1).toInstant(), userId, purpose.name(), Timestamp.from(after));
    }

    /**
     * 정리 (SCHEMA §12.2): 더 이상 쓸 수 없게 된 시각(사용·폐기·만료 중 가장 이른 것)이 {@code cutoff}보다 이전인 행을
     * 오래된 id 순으로 최대 {@code limit}건 지운다. 아직 쓸 수 있는 토큰(사용·폐기 전이고 만료 전)은 대상이 아니다.
     * users를 잠그지 않으며 다른 트랜잭션이 잡은 행은 건너뛴다(SKIP LOCKED).
     */
    public int deleteFinishedBefore(Instant cutoff, int limit) {
        return jdbc.update("""
                DELETE FROM account_tokens WHERE id IN (
                    SELECT id FROM account_tokens
                    WHERE LEAST(expires_at, COALESCE(used_at, revoked_at, expires_at)) < ?
                    ORDER BY id
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED)
                """, Timestamp.from(cutoff), limit);
    }
}
