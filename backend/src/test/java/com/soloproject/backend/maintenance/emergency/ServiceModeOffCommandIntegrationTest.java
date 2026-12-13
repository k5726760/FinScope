package com.soloproject.backend.maintenance.emergency;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.db.DatabaseGuardMode;
import com.soloproject.backend.support.PostgresIntegrationTest;
import com.soloproject.backend.support.TestDatabaseGuard;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 비상 점검 해제 명령 본체를 TEST DB에서 확인한다 (PX X9 E7). 실제 Gradle {@code serviceModeOff} 작업과 개발·수동 DB는 쓰지 않는다.
 * 명령은 MANUAL·DEVELOPMENT만 받지만 여기서는 계약 확인을 위해 TEST 모드를 허용 목록으로 넘긴다(AdminBootstrapIntegrationTest와 같은 방식).
 */
class ServiceModeOffCommandIntegrationTest extends PostgresIntegrationTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private record Run(int exit, String output) {
    }

    private Run run(String... argv) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        ServiceModeOffCommand command = new ServiceModeOffCommand(dataSource, Clock.systemUTC(),
                new PrintStream(buf, true, StandardCharsets.UTF_8), MAPPER);
        int exit = command.run(ServiceModeOffCommand.parse(argv, EnumSet.of(DatabaseGuardMode.TEST)));
        return new Run(exit, buf.toString(StandardCharsets.UTF_8));
    }

    private Run preview() {
        return run("--mode=TEST", "--target=soloproject_test");
    }

    private Run confirm() {
        return run("--mode=TEST", "--target=soloproject_test", "--confirm=soloproject_test");
    }

    private void turnOn(String message) {
        assertThat(jdbcTemplate.update("UPDATE service_mode SET enabled = TRUE, message = ?, version = version + 1 WHERE id = 1", message)).isOne();
    }

    private Map<String, Object> row() {
        return jdbcTemplate.queryForMap("SELECT * FROM service_mode WHERE id = 1");
    }

    private List<Map<String, Object>> audits() {
        return jdbcTemplate.queryForList("SELECT actor_user_id, action, target_type, target_id, detail::text AS detail FROM admin_audit_logs ORDER BY id");
    }

    @Test
    void previewChangesNothingAndConfirmTurnsOffWithOneAudit() {
        turnOn("비상 문구");
        Map<String, Object> before = row();
        Run p = preview();
        assertThat(p.exit()).isZero();
        assertThat(p.output()).contains("preview", "enabled=true").doesNotContain("비상 문구");
        assertThat(row()).isEqualTo(before);
        assertThat(audits()).isEmpty();

        Run c = confirm();
        assertThat(c.exit()).as(c.output()).isZero();
        assertThat(c.output()).contains("result=TURNED_OFF");
        Map<String, Object> after = row();
        assertThat(after.get("enabled")).isEqualTo(false);
        assertThat(after.get("message")).isEqualTo("비상 문구");                 // 문구·종료 예정은 그대로
        assertThat(after.get("updated_by")).isNull();
        assertThat(((Number) after.get("version")).longValue()).isEqualTo(((Number) before.get("version")).longValue() + 1);
        List<Map<String, Object>> audits = audits();
        assertThat(audits).hasSize(1);
        Map<String, Object> a = audits.get(0);
        assertThat(a.get("actor_user_id")).isNull();
        assertThat(a.get("action")).isEqualTo("SERVICE_MODE_EMERGENCY_OFF");
        assertThat(a.get("target_type")).isEqualTo("SERVICE_MODE");
        assertThat(((Number) a.get("target_id")).longValue()).isEqualTo(1);
        JsonNode detail = MAPPER.readTree((String) a.get("detail"));
        assertThat(detail.propertyNames()).containsExactlyInAnyOrder("source", "fromEnabled", "toEnabled", "changedFields", "version");
        assertThat(detail.get("source").asString()).isEqualTo("EMERGENCY_COMMAND");
        assertThat((String) a.get("detail")).doesNotContain("비상 문구", "requestId");

        // 이미 OFF: 미리보기·적용 모두 변경·감사 없음(종료 코드 0)
        Map<String, Object> off = row();
        assertThat(preview().exit()).isZero();
        Run again = confirm();
        assertThat(again.exit()).isZero();
        assertThat(again.output()).contains("result=ALREADY_OFF");
        assertThat(row()).isEqualTo(off);
        assertThat(audits()).hasSize(1);
    }

    @Test
    void missingRowFailsWithoutCreatingOne() {
        assertThat(jdbcTemplate.update("DELETE FROM service_mode WHERE id = 1")).isOne();
        assertThat(preview().exit()).isEqualTo(5);
        assertThat(confirm().exit()).isEqualTo(5);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM service_mode", Long.class)).isZero();
        assertThat(audits()).isEmpty();
    }

    @Test
    void wrongModeForTheConnectedDatabaseIsRejectedBeforeAnyChange() {
        turnOn(null);
        Map<String, Object> before = row();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        ServiceModeOffCommand command = new ServiceModeOffCommand(dataSource, Clock.systemUTC(),
                new PrintStream(buf, true, StandardCharsets.UTF_8), MAPPER);
        for (String[] argv : new String[][] {
                {"--mode=MANUAL", "--target=soloproject_manual", "--confirm=soloproject_manual"},
                {"--mode=DEVELOPMENT", "--target=soloproject", "--confirm=soloproject"}}) {
            int exit = command.run(ServiceModeOffCommand.parse(argv, EnumSet.of(DatabaseGuardMode.MANUAL, DatabaseGuardMode.DEVELOPMENT)));
            assertThat(exit).as(argv[0]).isEqualTo(3);   // 실제 연결(TEST DB)이 모드의 DB·계정과 달라 거부
        }
        assertThat(buf.toString(StandardCharsets.UTF_8)).contains("DB 연결 대상 확인 실패");
        assertThat(row()).isEqualTo(before);
        assertThat(audits()).isEmpty();
    }

    @Test
    void pendingMigrationStopsWithoutChangingAnything() {
        turnOn(null);
        Map<String, Object> before = row();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        ServiceModeOffCommand command = new ServiceModeOffCommand(dataSource, Clock.systemUTC(),
                new PrintStream(buf, true, StandardCharsets.UTF_8), MAPPER, "classpath:db/migration", "classpath:db/x9-pending-check");
        int exit = command.run(ServiceModeOffCommand.parse(new String[] {"--mode=TEST", "--target=soloproject_test",
                "--confirm=soloproject_test"}, EnumSet.of(DatabaseGuardMode.TEST)));
        assertThat(exit).isEqualTo(4);
        assertThat(buf.toString(StandardCharsets.UTF_8)).contains("대기 마이그레이션 1개");
        assertThat(row()).isEqualTo(before);
        assertThat(audits()).isEmpty();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version = '999'", Long.class)).isZero();
    }

    @Test
    void lockWaitOverFiveSecondsFailsWithExit8AndNoChange() throws Exception {
        turnOn(null);
        Map<String, Object> before = row();
        Holder h = new Holder("SELECT id FROM service_mode WHERE id = 1 FOR NO KEY UPDATE");
        try {
            Run r = confirm();
            assertThat(r.exit()).as(r.output()).isEqualTo(8);
            assertThat(r.output()).contains("55P03");
        } finally {
            h.close();
        }
        assertThat(row()).isEqualTo(before);
        assertThat(audits()).isEmpty();
    }

    /** 감사 INSERT가 실패하면(잠금 대기 초과) OFF 변경도 함께 롤백된다 */
    @Test
    void auditFailureRollsBackTheOffChange() throws Exception {
        turnOn(null);
        Map<String, Object> before = row();
        Holder h = new Holder("LOCK TABLE admin_audit_logs IN ACCESS EXCLUSIVE MODE");
        try {
            Run r = confirm();
            assertThat(r.exit()).as(r.output()).isEqualTo(8);
        } finally {
            h.close();
        }
        assertThat(row()).isEqualTo(before);
        assertThat(audits()).isEmpty();
    }

    /** 웹 관리자 변경 트랜잭션이 행을 쥔 동안 명령은 기다리고, 그 변경이 커밋된 뒤의 값을 기준으로 판단한다(버전 일관) */
    @Test
    void waitsForAConcurrentWebChangeAndActsOnTheCommittedState() throws Exception {
        Map<String, Object> before = row();
        long version = ((Number) before.get("version")).longValue();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch locked = new CountDownLatch(1);
        CompletableFuture<Void> web = CompletableFuture.runAsync(() -> {
            try (Connection c = dataSource.getConnection()) {
                TestDatabaseGuard.verifyConnection(c);
                c.setAutoCommit(false);
                try (Statement st = c.createStatement()) {
                    st.execute("SELECT id FROM service_mode WHERE id = 1 FOR NO KEY UPDATE");
                    locked.countDown();
                    assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
                    st.executeUpdate("UPDATE service_mode SET enabled = TRUE, version = version + 1 WHERE id = 1");
                }
                c.commit();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<Run> cmd = CompletableFuture.supplyAsync(this::confirm);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (jdbcTemplate.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                + "AND wait_event_type = 'Lock'", Long.class) < 1) {
            assertThat(System.nanoTime()).as("command did not wait for the row lock").isLessThan(deadline);
            Thread.onSpinWait();
        }
        release.countDown();
        web.get(10, TimeUnit.SECONDS);
        Run r = cmd.get(20, TimeUnit.SECONDS);
        assertThat(r.exit()).as(r.output()).isZero();
        assertThat(r.output()).contains("result=TURNED_OFF");   // 웹이 커밋한 ON을 보고 OFF로
        Map<String, Object> after = row();
        assertThat(after.get("enabled")).isEqualTo(false);
        assertThat(((Number) after.get("version")).longValue()).isEqualTo(version + 2);
        assertThat(audits()).hasSize(1);
    }

    /** 진입점: 접속 주소·계정이 모드 대상(로컬 5432의 그 DB·계정)과 다르면 연결하지 않고 종료 코드 3. 비밀번호는 출력하지 않는다 */
    @Test
    void mainRejectsWrongConnectionSettingsBeforeConnecting() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(buf, true, StandardCharsets.UTF_8);
        String[] argv = {"--mode=MANUAL", "--target=soloproject_manual"};
        Map<String, String> wrongDb = Map.of(ServiceModeOffMain.ENV_URL, "jdbc:postgresql://127.0.0.1:5432/soloproject",
                ServiceModeOffMain.ENV_USERNAME, "soloproject_manual", ServiceModeOffMain.ENV_PASSWORD, "dummy-not-used");
        Map<String, String> remote = Map.of(ServiceModeOffMain.ENV_URL, "jdbc:postgresql://db.example.com:5432/soloproject_manual",
                ServiceModeOffMain.ENV_USERNAME, "soloproject_manual", ServiceModeOffMain.ENV_PASSWORD, "dummy-not-used");
        Map<String, String> wrongUser = Map.of(ServiceModeOffMain.ENV_URL, "jdbc:postgresql://127.0.0.1:5432/soloproject_manual",
                ServiceModeOffMain.ENV_USERNAME, "postgres", ServiceModeOffMain.ENV_PASSWORD, "dummy-not-used");
        for (Map<String, String> env : List.of(wrongDb, remote, wrongUser)) {
            assertThat(ServiceModeOffMain.run(argv, env, out)).isEqualTo(3);
        }
        assertThat(buf.toString(StandardCharsets.UTF_8)).contains("연결하지 않았습니다").doesNotContain("dummy-not-used");
    }

    /** 별도 연결·트랜잭션에서 잠금을 쥐고, 닫을 때 롤백한다 */
    private final class Holder {
        private final CountDownLatch locked = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final CompletableFuture<Void> done;

        Holder(String sql) throws Exception {
            done = CompletableFuture.runAsync(() -> {
                try (Connection c = dataSource.getConnection()) {
                    TestDatabaseGuard.verifyConnection(c);
                    c.setAutoCommit(false);
                    try (Statement st = c.createStatement()) {
                        st.execute(sql);
                    }
                    locked.countDown();
                    assertThat(release.await(60, TimeUnit.SECONDS)).isTrue();
                    c.rollback();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            assertThat(locked.await(30, TimeUnit.SECONDS)).as("holder did not take the lock").isTrue();
        }

        void close() {
            release.countDown();
            try {
                done.get(30, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
