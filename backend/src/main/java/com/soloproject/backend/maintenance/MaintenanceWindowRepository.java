package com.soloproject.backend.maintenance;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * maintenance_windows SQL (SCHEMA §12.5, SPEC §10.7, PX X9). 점검 안내는 조회용 데이터이고 요청 차단(service_mode)과 무관하다.
 * 삭제 문장은 없다(삭제 API 없음).
 */
@Repository
class MaintenanceWindowRepository {

    private static final String COLUMNS = "id, title, body, scheduled_start_at, scheduled_end_at, status, created_by, updated_by, "
            + "created_at, updated_at, version";
    private static final RowMapper<MaintenanceWindowRow> MAPPER = MaintenanceWindowRepository::map;

    private final JdbcTemplate jdbc;

    MaintenanceWindowRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    MaintenanceWindowRow insert(MaintenanceWindowInput in, long actorUserId, Instant now) {
        return jdbc.queryForObject("INSERT INTO maintenance_windows (title, body, scheduled_start_at, scheduled_end_at, status, "
                        + "created_by, updated_by, created_at, updated_at) VALUES (?, ?, ?, ?, 'SCHEDULED', ?, ?, ?, ?) RETURNING " + COLUMNS,
                MAPPER, in.title(), in.body(), ServiceModeRepository.ts(in.scheduledStartAt()), ServiceModeRepository.ts(in.scheduledEndAt()),
                actorUserId, actorUserId, ServiceModeRepository.ts(now), ServiceModeRepository.ts(now));
    }

    /** 대상 행 잠금. 다른 테이블이 maintenance_windows를 참조하지 않으므로 FOR NO KEY UPDATE로 충분하다 */
    Optional<MaintenanceWindowRow> lock(long id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM maintenance_windows WHERE id = ? FOR NO KEY UPDATE", MAPPER, id).stream().findFirst();
    }

    /** 잠근 행의 버전이 expectedVersion일 때만 바꾸고 version + 1. 0건이면 예외(잠금 안이므로 일어나면 설계 오류) */
    MaintenanceWindowRow update(MaintenanceWindowRow next, long expectedVersion, long actorUserId, Instant now) {
        List<MaintenanceWindowRow> rows = jdbc.query("UPDATE maintenance_windows SET title = ?, body = ?, scheduled_start_at = ?, "
                        + "scheduled_end_at = ?, status = ?, updated_by = ?, updated_at = ?, version = version + 1 "
                        + "WHERE id = ? AND version = ? RETURNING " + COLUMNS,
                MAPPER, next.title(), next.body(), ServiceModeRepository.ts(next.scheduledStartAt()),
                ServiceModeRepository.ts(next.scheduledEndAt()), next.status(), actorUserId, ServiceModeRepository.ts(now), next.id(),
                expectedVersion);
        if (rows.size() != 1) {
            throw new IllegalStateException("maintenance window update affected unexpected rows");
        }
        return rows.getFirst();
    }

    Optional<MaintenanceWindowRow> find(long id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM maintenance_windows WHERE id = ?", MAPPER, id).stream().findFirst();
    }

    /** 관리자 목록: 취소 포함, id 내림차순. afterId가 null이면 첫 페이지 */
    List<MaintenanceWindowRow> adminPage(Long afterId, int limit) {
        if (afterId == null) {
            return jdbc.query("SELECT " + COLUMNS + " FROM maintenance_windows ORDER BY id DESC LIMIT ?", MAPPER, limit);
        }
        return jdbc.query("SELECT " + COLUMNS + " FROM maintenance_windows WHERE id < ? ORDER BY id DESC LIMIT ?", MAPPER, afterId, limit);
    }

    /** 공개: SCHEDULED이고 아직 끝나지 않은(종료 > 지금) 안내 전체, 시작 시각·id 오름차순 */
    List<MaintenanceWindowRow> notEnded(Instant now) {
        return jdbc.query("SELECT " + COLUMNS + " FROM maintenance_windows WHERE status = 'SCHEDULED' AND scheduled_end_at > ? "
                + "ORDER BY scheduled_start_at, id", MAPPER, ServiceModeRepository.ts(now));
    }

    private static MaintenanceWindowRow map(ResultSet rs, int n) throws SQLException {
        return new MaintenanceWindowRow(rs.getLong("id"), rs.getString("title"), rs.getString("body"),
                ServiceModeRepository.instant(rs, "scheduled_start_at"), ServiceModeRepository.instant(rs, "scheduled_end_at"),
                rs.getString("status"), ServiceModeRepository.nullableLong(rs, "created_by"),
                ServiceModeRepository.nullableLong(rs, "updated_by"), ServiceModeRepository.instant(rs, "created_at"),
                ServiceModeRepository.instant(rs, "updated_at"), rs.getLong("version"));
    }
}
