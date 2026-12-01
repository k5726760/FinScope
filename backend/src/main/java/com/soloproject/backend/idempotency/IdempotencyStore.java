package com.soloproject.backend.idempotency;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

/**
 * 요청 단위 멱등성 (SPEC §2.4 (1), SCHEMA §4, AGENTS §4.1).
 * <ul>
 *   <li>키 기록·비즈니스 저장·응답 기록은 한 트랜잭션이다. 키 선점은 트랜잭션의 첫 문장(잠금 순서 ⓪)이다.</li>
 *   <li>유효기간 24시간: {@code expires_at = created_at + 24h}, {@code expires_at <= 현재 시각}이면 만료.</li>
 *   <li>만료된 키는 정리 배치 실행 여부와 관계없이 신규 키로 취급한다. 한 문장의 원자적 UPSERT로 만료 행만 새 요청으로 바꾼다.</li>
 *   <li>같은 키의 다른 트랜잭션이 진행 중이면 PostgreSQL이 그 트랜잭션이 끝날 때까지 기다리게 한 뒤 조건을 다시 평가한다.</li>
 *   <li>현재 시각은 주입받은 Clock에서 얻는다(DB now()를 쓰지 않음, 테스트 재현성). 저장 정밀도에 맞춰 마이크로초로 자른다.</li>
 * </ul>
 */
@Component
public class IdempotencyStore {

    public static final String HEADER = "Idempotency-Key";
    public static final int MAX_KEY_LENGTH = 100;
    public static final Duration RETENTION = Duration.ofHours(24);

    public record StoredKey(String requestHash, Integer responseStatus, String responseBody) {
    }

    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;

    public IdempotencyStore(JdbcTemplate jdbcTemplate, Clock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.clock = clock;
    }

    /** PostgreSQL TIMESTAMPTZ 정밀도(마이크로초)에 맞춘 현재 시각 */
    public Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /**
     * ⓪ 키 선점. 처음 보는 키이거나 만료된 키면 이 요청이 선점하고 새 created_at을 돌려준다.
     * 유효한 키가 이미 있으면 비어 있는 값을 돌려준다(행을 바꾸지 않는다).
     * 만료 행을 바꾼 경우 이전 응답은 지우고, 이 트랜잭션이 롤백되면 이전 행도 그대로 복원된다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Instant> tryAcquire(long userId, String key, String requestHash) {
        Instant createdAt = now();
        Timestamp created = Timestamp.from(createdAt);
        int rows = jdbcTemplate.update("""
                INSERT INTO idempotency_keys (user_id, idem_key, request_hash, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (user_id, idem_key) DO UPDATE
                   SET request_hash = EXCLUDED.request_hash,
                       response_status = NULL,
                       response_body = NULL,
                       created_at = EXCLUDED.created_at,
                       expires_at = EXCLUDED.expires_at
                 WHERE idempotency_keys.expires_at <= ?
                """, userId, key, requestHash, created, Timestamp.from(createdAt.plus(RETENTION)), created);
        return rows == 1 ? Optional.of(createdAt) : Optional.empty();
    }

    /** 유효한 기존 키 조회 (선점이 실패했을 때). 커밋된 행은 항상 응답이 채워져 있다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<StoredKey> find(long userId, String key) {
        return jdbcTemplate.query("""
                SELECT request_hash, response_status, response_body::text
                  FROM idempotency_keys WHERE user_id = ? AND idem_key = ?
                """, rs -> rs.next()
                ? Optional.of(new StoredKey(rs.getString(1), (Integer) rs.getObject(2), rs.getString(3)))
                : Optional.empty(), userId, key);
    }

    /** ④ 같은 트랜잭션 끝에서 응답 기록 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void saveResponse(long userId, String key, int status, String body) {
        jdbcTemplate.update("""
                UPDATE idempotency_keys SET response_status = ?, response_body = CAST(? AS JSONB)
                 WHERE user_id = ? AND idem_key = ?
                """, status, body, userId, key);
    }

    /**
     * 만료 키 정리 (SCHEMA §4 idx_idem_expires). 한 번에 최대 batchSize건을 지우고 지운 건수를 돌려준다.
     * 다른 트랜잭션이 잠근 행(재사용 중인 만료 키)은 건너뛴다(SKIP LOCKED). 그 트랜잭션이 커밋하면 유효기간이 늘어나
     * 다음 정리에서도 지우지 않는다. 아직 커밋되지 않은 신규 키는 다른 트랜잭션에 보이지 않으므로 지워지지 않는다.
     * <p>
     * 삭제 후보는 {@code MATERIALIZED} CTE로 <b>한 번만</b> 고른다 (2026-11-27 P2 결함 수정, 승인). 예전의
     * {@code WHERE (user_id, idem_key) IN (SELECT … LIMIT ? FOR UPDATE SKIP LOCKED)}는 통계에 따라 Nested Loop Semi Join이 되면
     * LIMIT 서브쿼리가 바깥 행마다 다시 실행되어(EXPLAIN ANALYZE {@code Limit loops=6}) 한 번에 batchSize보다 많이 지웠다.
     */
    public int purgeExpired(int batchSize) {
        Timestamp now = Timestamp.from(now());   // 한 문장(자동 커밋)으로 실행: 선택·삭제가 같은 기준 시각을 쓴다
        return jdbcTemplate.update("""
                WITH candidates AS MATERIALIZED (
                    SELECT user_id, idem_key FROM idempotency_keys
                     WHERE expires_at <= ?
                     ORDER BY expires_at
                     LIMIT ?
                     FOR UPDATE SKIP LOCKED)
                DELETE FROM idempotency_keys k
                 USING candidates c
                 WHERE k.user_id = c.user_id AND k.idem_key = c.idem_key
                   AND k.expires_at <= ?
                """, now, batchSize, now);
    }

    /** 만료 키를 batchSize건씩 모두 지운다. 지운 총 건수. (실행 주기는 명세에 없어 스케줄을 두지 않았다) */
    public int purgeAllExpired(int batchSize) {
        int total = 0;
        int deleted;
        do {
            deleted = purgeExpired(batchSize);
            total += deleted;
        } while (deleted == batchSize);
        return total;
    }

    /** 헤더 검증: 필수, 1~100자 (API §1.3). 없으면 400 INVALID_REQUEST. */
    public static String requireKey(String header) {
        String generic = ErrorCode.INVALID_REQUEST.defaultMessage();
        return requireKey(header, generic, generic);
    }

    /** 같은 검사·field·reason에 사용자 표시용 message만 따로 준다 (CSV 업로드 접수, API §4.1) */
    public static String requireKey(String header, String missingMessage, String invalidMessage) {
        if (header == null || header.isBlank()) {
            throw ApiException.invalid(missingMessage, HEADER, "required header is missing");
        }
        if (header.length() > MAX_KEY_LENGTH) {
            throw ApiException.invalid(invalidMessage, HEADER, "must be at most 100 characters");
        }
        return header;
    }
}
