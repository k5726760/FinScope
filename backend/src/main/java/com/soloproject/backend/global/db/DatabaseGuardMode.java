package com.soloproject.backend.global.db;

/**
 * 실행 모드별로 허용하는 PostgreSQL DB·계정 (2026-12-08 승인). 기대값은 설정이 아니라 코드 상수다.
 * 설정({@code app.db-guard.mode})으로는 모드만 고른다. 모드를 덮어써도 "기동 실패" 또는 "실제 연결과 맞는 모드"만 가능하다.
 * <ul>
 *   <li>DEVELOPMENT: 개발 DB {@code soloproject} / {@code soloproject_app} (application-local.yml)</li>
 *   <li>MANUAL: 수동 Swagger 검증 DB {@code soloproject_manual} / {@code soloproject_manual} (bootRunManual 명령줄 인수)</li>
 *   <li>TEST: 자동 테스트 DB {@code soloproject_test} / {@code soloproject_test} (application-test.yml)</li>
 * </ul>
 * 모든 모드의 승인된 서버는 로컬 PostgreSQL 16(127.0.0.1 또는 ::1, 포트 5432)이다.
 */
public enum DatabaseGuardMode {
    DEVELOPMENT("soloproject", "soloproject_app"),
    MANUAL("soloproject_manual", "soloproject_manual"),
    TEST("soloproject_test", "soloproject_test");

    /** 모드 설정 키. 값이 없거나 아래 이름과 정확히 같지 않으면 기동하지 않는다(fail-closed). */
    public static final String MODE_PROPERTY = "app.db-guard.mode";

    private final String database;
    private final String user;

    DatabaseGuardMode(String database, String user) {
        this.database = database;
        this.user = user;
    }

    public String database() {
        return database;
    }

    public String user() {
        return user;
    }

    /** 대소문자·공백을 보정하지 않는다. 정확히 DEVELOPMENT·MANUAL·TEST 중 하나여야 한다. */
    public static DatabaseGuardMode require(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new DatabaseGuardException(MODE_PROPERTY + "가 설정되지 않았습니다. DEVELOPMENT·MANUAL·TEST 중 하나를 지정해야 "
                    + "Flyway를 실행합니다(local 프로필=DEVELOPMENT, test 프로필=TEST, bootRunManual=MANUAL).");
        }
        for (DatabaseGuardMode mode : values()) {
            if (mode.name().equals(raw)) {
                return mode;
            }
        }
        throw new DatabaseGuardException(MODE_PROPERTY + " 값이 올바르지 않습니다: '" + raw
                + "' (대소문자까지 정확히 DEVELOPMENT·MANUAL·TEST만 허용)");
    }
}
