package com.soloproject.backend.global.db;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import org.flywaydb.core.api.MigrationVersion;

import com.soloproject.backend.global.db.DatabaseTargetProbe.Observation;

/**
 * 연결 대상과 대기 중인 마이그레이션 판정 (순수 Java, DB·Spring 없음, 2026-12-08 승인).
 * <ol>
 *   <li>연결 대상: current_database·current_user·session_user가 모드의 상수와 같고, 두 계정 모두 슈퍼유저가 아니며,
 *       서버 주소가 127.0.0.1·::1이고 포트가 5432여야 한다. 값이 하나라도 NULL이면 거부한다.</li>
 *   <li>마이그레이션 승인: DEVELOPMENT·MANUAL은 대기 중인 마이그레이션이 없으면 통과한다. 있으면 승인값
 *       {@code <DB 이름>:<버전>}이 실제 DB와 같고, 대기 목록이 모두 버전 마이그레이션이며, 가장 높은 대기 버전이 승인 버전과
 *       정확히 같아야 한다(승인 범위 초과·반복 마이그레이션·모자란 승인 모두 거부). 대기 목록이 없을 때 승인값이 있으면
 *       DB 이름과 현재 적용 버전이 승인값과 같아야 한다(이미 끝난 승인의 재실행만 허용).</li>
 *   <li>TEST: 자동 테스트 DB는 TestDatabaseGuard·파괴적 작업 보호가 따로 지키고 마이그레이션 테스트가 clean 후 다시
 *       적용하므로 대기 목록을 허용한다. 승인값은 받지 않는다(설정되어 있으면 거부).</li>
 * </ol>
 * 한계: 승인값은 "누가 언제 승인했는지"나 마이그레이션 파일 내용(체크섬)에 묶이지 않는다. 같은 값을 다시 넘기면 같은 DB·같은
 * 버전까지는 다시 통과한다. 새 버전이 추가되면 이전 승인값은 범위 초과로 거부된다.
 */
public final class DatabaseTargetPolicy {

    /** 승인값 설정 키. 수동 서버는 Gradle {@code -PmanualMigrationApproval}에서만 받는다(상시 저장 금지). */
    public static final String APPROVAL_PROPERTY = "app.db-guard.migration-approval";

    static final Set<String> APPROVED_SERVER_ADDRESSES = Set.of("127.0.0.1", "::1");
    static final int APPROVED_SERVER_PORT = 5432;

    private static final Pattern APPROVAL_FORMAT = Pattern.compile("^([a-z][a-z0-9_]*):([0-9]+(?:\\.[0-9]+)*)$");

    private DatabaseTargetPolicy() {
    }

    /** 승인값 {@code <DB 이름>:<버전>}. */
    public record MigrationApproval(String database, MigrationVersion version) {
        @Override
        public String toString() {
            return database + ":" + version;
        }
    }

    /** 대기 중인 마이그레이션. 반복(repeatable) 마이그레이션은 version이 null이다. */
    public record PendingMigration(MigrationVersion version, String description) {
    }

    /** 없거나 빈 값이면 null(승인 없음). 형식이 틀리면 거부한다. */
    public static MigrationApproval parseApproval(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        var m = APPROVAL_FORMAT.matcher(raw);
        if (!m.matches()) {
            throw new DatabaseGuardException(APPROVAL_PROPERTY + " 형식이 올바르지 않습니다(예: soloproject_manual:6).");
        }
        return new MigrationApproval(m.group(1), MigrationVersion.fromVersion(m.group(2)));
    }

    public static void verifyTarget(DatabaseGuardMode mode, Observation o) {
        Objects.requireNonNull(mode, "mode");
        if (o == null || o.database() == null || o.currentUser() == null || o.sessionUser() == null
                || o.currentUserSuperuser() == null || o.sessionUserSuperuser() == null
                || o.serverAddress() == null || o.serverPort() == null) {
            throw new DatabaseGuardException("연결 대상 정보를 모두 확인하지 못했습니다(" + describe(o) + "). " + mode + " 모드 실행을 중단합니다.");
        }
        List<String> problems = new ArrayList<>();
        if (!mode.database().equals(o.database())) {
            problems.add("DB " + o.database() + " ≠ " + mode.database());
        }
        if (!mode.user().equals(o.currentUser())) {
            problems.add("current_user " + o.currentUser() + " ≠ " + mode.user());
        }
        if (!mode.user().equals(o.sessionUser())) {
            problems.add("session_user " + o.sessionUser() + " ≠ " + mode.user());
        }
        if (o.currentUserSuperuser() || o.sessionUserSuperuser()) {
            problems.add("슈퍼유저 계정");
        }
        if (!APPROVED_SERVER_ADDRESSES.contains(o.serverAddress())) {
            problems.add("서버 주소 " + o.serverAddress() + "는 승인된 로컬 주소가 아님");
        }
        if (o.serverPort() != APPROVED_SERVER_PORT) {
            problems.add("서버 포트 " + o.serverPort() + " ≠ " + APPROVED_SERVER_PORT);
        }
        if (!problems.isEmpty()) {
            throw new DatabaseGuardException(mode + " 모드에서 허용하지 않는 연결 대상입니다: " + String.join(", ", problems));
        }
    }

    /**
     * @param actualDatabase 이미 {@link #verifyTarget}을 통과한 실제 DB 이름
     * @param currentVersion 현재 적용된 마지막 버전(이력이 없으면 null)
     */
    public static void verifyMigrations(DatabaseGuardMode mode, String actualDatabase, MigrationVersion currentVersion,
                                        List<PendingMigration> pending, MigrationApproval approval) {
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(pending, "pending");
        if (mode == DatabaseGuardMode.TEST) {
            if (approval != null) {
                throw new DatabaseGuardException("TEST 모드는 마이그레이션 승인값을 받지 않습니다(" + APPROVAL_PROPERTY + " 제거).");
            }
            return;
        }
        if (approval != null && !(approval.database().equals(mode.database()) && approval.database().equals(actualDatabase))) {
            throw new DatabaseGuardException("마이그레이션 승인값의 DB(" + approval.database() + ")가 실제 연결 DB("
                    + actualDatabase + ")와 다릅니다.");
        }
        if (pending.isEmpty()) {
            if (approval != null && (currentVersion == null || !approval.version().equals(currentVersion))) {
                throw new DatabaseGuardException("대기 중인 마이그레이션이 없는데 승인 버전(" + approval.version()
                        + ")이 현재 적용 버전(" + currentVersion + ")과 다릅니다.");
            }
            return;
        }
        if (approval == null) {
            throw new DatabaseGuardException(actualDatabase + "에 승인되지 않은 대기 마이그레이션이 있습니다: " + versions(pending)
                    + ". 승인값 없이 migrate하지 않습니다.");
        }
        MigrationVersion highest = null;
        for (PendingMigration p : pending) {
            if (p.version() == null) {
                throw new DatabaseGuardException("예상하지 못한 반복(repeatable) 마이그레이션이 대기 중입니다: " + p.description());
            }
            if (p.version().compareTo(approval.version()) > 0) {
                throw new DatabaseGuardException("대기 마이그레이션 " + p.version() + "이(가) 승인 범위(" + approval + ")를 넘습니다.");
            }
            if (highest == null || p.version().compareTo(highest) > 0) {
                highest = p.version();
            }
        }
        if (!approval.version().equals(highest)) {
            throw new DatabaseGuardException("승인 버전(" + approval.version() + ")이 대기 목록의 마지막 버전(" + highest
                    + ")과 다릅니다. 대기 목록: " + versions(pending));
        }
    }

    static String versions(List<PendingMigration> pending) {
        return pending.stream().map(p -> p.version() == null ? "R:" + p.description() : p.version().toString()).toList().toString();
    }

    private static String describe(Observation o) {
        if (o == null) {
            return "결과 없음";
        }
        return "database=" + o.database() + ", current_user=" + o.currentUser() + ", session_user=" + o.sessionUser()
                + ", superuser=" + o.currentUserSuperuser() + "/" + o.sessionUserSuperuser()
                + ", server=" + o.serverAddress() + ":" + o.serverPort();
    }
}
