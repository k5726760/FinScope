package com.soloproject.backend.maintenance;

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

/**
 * service_mode 단일 행 SQL (SCHEMA §12.5, SPEC §10.7, PX X9). 웹 관리자 변경({@link ServiceModeWriter}), 상태 캐시({@link ServiceModeCache},
 * 쿼리 타임아웃이 걸린 별도 JdbcTemplate), 비상 해제 명령이 같은 SQL을 쓴다. 행을 INSERT·DELETE하는 문장은 없다(행이 없으면 운영 코드는 복구하지 않는다).
 */
@Repository
public class ServiceModeRepository {

    public static final long ROW_ID = 1;

    private static final String COLUMNS = "enabled, message, expected_end_at, updated_by, updated_at, version";
    private static final RowMapper<ServiceModeRow> MAPPER = ServiceModeRepository::map;

    private final JdbcTemplate jdbc;

    public ServiceModeRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 잠그지 않는 조회. 행이 없으면 빈 값 */
    public Optional<ServiceModeRow> find() {
        return jdbc.query("SELECT " + COLUMNS + " FROM service_mode WHERE id = 1", MAPPER).stream().findFirst();
    }

    /** 단일 행 잠금 (E1: 점검 모드 변경 직렬화). 다른 테이블이 service_mode를 참조하지 않으므로 FOR NO KEY UPDATE로 충분하다 */
    public Optional<ServiceModeRow> lock() {
        return jdbc.query("SELECT " + COLUMNS + " FROM service_mode WHERE id = 1 FOR NO KEY UPDATE", MAPPER).stream().findFirst();
    }

    /** 잠근 행의 버전이 expectedVersion일 때만 바꾸고 version + 1. 0건이면 예외(잠금 안이므로 일어나면 설계 오류) */
    public ServiceModeRow update(boolean enabled, String message, Instant expectedEndAt, Long updatedBy, Instant now,
                                 long expectedVersion) {
        List<ServiceModeRow> rows = jdbc.query("UPDATE service_mode SET enabled = ?, message = ?, expected_end_at = ?, updated_by = ?, "
                        + "updated_at = ?, version = version + 1 WHERE id = 1 AND version = ? RETURNING " + COLUMNS,
                MAPPER, enabled, message, ts(expectedEndAt), updatedBy, ts(now), expectedVersion);
        if (rows.size() != 1) {
            throw new IllegalStateException("service_mode update affected unexpected rows");
        }
        return rows.getFirst();
    }

    static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }

    private static ServiceModeRow map(ResultSet rs, int n) throws SQLException {
        return new ServiceModeRow(rs.getBoolean("enabled"), rs.getString("message"), instant(rs, "expected_end_at"),
                nullableLong(rs, "updated_by"), instant(rs, "updated_at"), rs.getLong("version"));
    }
}
