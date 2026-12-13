package com.soloproject.backend.notice;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import com.soloproject.backend.global.db.AdvisoryLockKeys;

/**
 * notices 테이블 SQL (SCHEMA §12.4, SPEC §10.6, PX X8). 잠금 문장은 {@link NoticeWriter}가 정한 순서대로만 부른다.
 * 사용자·금융 데이터 테이블은 읽지 않는다(행위자 역할 재확인의 users.role 한 컬럼만 예외).
 */
@Repository
class NoticeRepository {

    static final String DRAFT = "DRAFT";
    static final String PUBLISHED = "PUBLISHED";

    /** 노출 조건 (SPEC §10.6): 게시·삭제 아님·시작 포함·종료 제외. 파라미터 2개(now, now) */
    private static final String VISIBLE = "status = 'PUBLISHED' AND deleted_at IS NULL "
            + "AND (publish_starts_at IS NULL OR publish_starts_at <= ?) AND (publish_ends_at IS NULL OR ? < publish_ends_at)";

    private static final String COLUMNS = "id, title, body, status, pinned, publish_starts_at, publish_ends_at, published_at, sort_at, "
            + "created_by, updated_by, created_at, updated_at, deleted_at, version";

    private static final RowMapper<NoticeRow> MAPPER = NoticeRepository::map;

    private final JdbcTemplate jdbc;

    NoticeRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ================================================================== 잠금 (트랜잭션 범위)

    /** D2: 역할 변경(배타)과 줄을 세우는 공유 잠금. 공지 변경 트랜잭션의 첫 잠금 */
    void lockRoleChangeShared() {
        jdbc.query("SELECT pg_advisory_xact_lock_shared(?)", rs -> null, AdvisoryLockKeys.ROLE_CHANGE);
    }

    /** 공지 상태·고정·삭제 변경 직렬화 (배타). ROLE_CHANGE 공유 잠금 다음에만 잡는다 */
    void lockNoticePin() {
        jdbc.query("SELECT pg_advisory_xact_lock(?)", rs -> null, AdvisoryLockKeys.NOTICE_PIN);
    }

    /** 행위자의 현재 역할 (잠그지 않는 일반 SELECT, READ COMMITTED에서 문장 시작 시점의 최신 커밋 값). 사용자가 없으면 빈 값 */
    Optional<String> actorRole(long userId) {
        return jdbc.queryForList("SELECT role FROM users WHERE id = ?", String.class, userId).stream().findFirst();
    }

    /** 대상 행 잠금 (삭제된 행 포함). 다른 테이블이 notices를 참조하지 않으므로 FOR NO KEY UPDATE로 충분하다 */
    Optional<NoticeRow> lock(long id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM notices WHERE id = ? FOR NO KEY UPDATE", MAPPER, id).stream().findFirst();
    }

    /** 고정 상한 셈 대상: 게시·고정·삭제 아님 (기간 무관, SPEC §10.6 Q5) */
    long countPublishedPinned() {
        Long n = jdbc.queryForObject(
                "SELECT count(*) FROM notices WHERE status = 'PUBLISHED' AND pinned AND deleted_at IS NULL", Long.class);
        return n == null ? 0 : n;
    }

    // ================================================================== 쓰기

    NoticeRow insert(NoticeInput in, long actorUserId, Instant now) {
        return jdbc.queryForObject("INSERT INTO notices (title, body, status, pinned, publish_starts_at, publish_ends_at, "
                        + "created_by, updated_by, created_at, updated_at) VALUES (?, ?, 'DRAFT', ?, ?, ?, ?, ?, ?, ?) RETURNING " + COLUMNS,
                MAPPER, in.title(), in.body(), in.pinned(), ts(in.publishStartsAt()), ts(in.publishEndsAt()), actorUserId,
                actorUserId, ts(now), ts(now));
    }

    /** 잠근 행의 버전이 expectedVersion일 때만 바꾸고 version + 1. 0건이면 예외(잠금 안이므로 일어나면 설계 오류) */
    NoticeRow update(NoticeRow next, long expectedVersion, long actorUserId, Instant now) {
        List<NoticeRow> rows = jdbc.query("UPDATE notices SET title = ?, body = ?, status = ?, pinned = ?, publish_starts_at = ?, "
                        + "publish_ends_at = ?, published_at = ?, sort_at = ?, deleted_at = ?, updated_by = ?, updated_at = ?, "
                        + "version = version + 1 WHERE id = ? AND version = ? RETURNING " + COLUMNS,
                MAPPER, next.title(), next.body(), next.status(), next.pinned(), ts(next.publishStartsAt()), ts(next.publishEndsAt()),
                ts(next.publishedAt()), ts(next.sortAt()), ts(next.deletedAt()), actorUserId, ts(now), next.id(), expectedVersion);
        if (rows.size() != 1) {
            throw new IllegalStateException("notice update affected unexpected rows");
        }
        return rows.getFirst();
    }

    // ================================================================== 조회

    Optional<NoticeRow> findActive(long id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM notices WHERE id = ? AND deleted_at IS NULL", MAPPER, id).stream().findFirst();
    }

    /** 관리자 목록: 삭제 제외, id 내림차순. afterId가 null이면 첫 페이지 */
    List<NoticeRow> adminPage(Long afterId, int limit) {
        if (afterId == null) {
            return jdbc.query("SELECT " + COLUMNS + " FROM notices WHERE deleted_at IS NULL ORDER BY id DESC LIMIT ?", MAPPER, limit);
        }
        return jdbc.query("SELECT " + COLUMNS + " FROM notices WHERE deleted_at IS NULL AND id < ? ORDER BY id DESC LIMIT ?",
                MAPPER, afterId, limit);
    }

    Optional<NoticeRow> findVisible(long id, Instant now) {
        return jdbc.query("SELECT " + COLUMNS + " FROM notices WHERE id = ? AND " + VISIBLE, MAPPER, id, ts(now), ts(now))
                .stream().findFirst();
    }

    /** 첫 페이지 고정 배열: 노출 중인 고정 공지, (sort_at, id) 내림차순, 최대 limit개 */
    List<NoticeRow> visiblePinned(Instant now, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM notices WHERE pinned AND " + VISIBLE
                + " ORDER BY sort_at DESC, id DESC LIMIT ?", MAPPER, ts(now), ts(now), limit);
    }

    /** 일반 목록: 노출 중인 고정 아닌 공지, (sort_at, id) 내림차순 keyset */
    List<NoticeRow> visibleItems(Instant now, Instant afterSortAt, Long afterId, int limit) {
        if (afterSortAt == null) {
            return jdbc.query("SELECT " + COLUMNS + " FROM notices WHERE NOT pinned AND " + VISIBLE
                    + " ORDER BY sort_at DESC, id DESC LIMIT ?", MAPPER, ts(now), ts(now), limit);
        }
        return jdbc.query("SELECT " + COLUMNS + " FROM notices WHERE NOT pinned AND " + VISIBLE
                        + " AND (sort_at, id) < (?, ?) ORDER BY sort_at DESC, id DESC LIMIT ?",
                MAPPER, ts(now), ts(now), ts(afterSortAt), afterId, limit);
    }

    // ================================================================== 변환

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }

    private static NoticeRow map(ResultSet rs, int n) throws SQLException {
        return new NoticeRow(rs.getLong("id"), rs.getString("title"), rs.getString("body"), rs.getString("status"),
                rs.getBoolean("pinned"), instant(rs, "publish_starts_at"), instant(rs, "publish_ends_at"), instant(rs, "published_at"),
                instant(rs, "sort_at"), nullableLong(rs, "created_by"), nullableLong(rs, "updated_by"), instant(rs, "created_at"),
                instant(rs, "updated_at"), instant(rs, "deleted_at"), rs.getLong("version"));
    }
}
