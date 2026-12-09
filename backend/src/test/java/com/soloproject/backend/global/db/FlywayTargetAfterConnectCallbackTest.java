package com.soloproject.backend.global.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.junit.jupiter.api.Test;

/**
 * AFTER_CONNECT 콜백이 <b>실제 Flyway 실행 경로</b>에서 Flyway가 연 연결로 호출되는지 (가짜 JDBC, 네트워크·DB 없음).
 * 실제 {@link Flyway} 객체에 가짜 DataSource와 콜백을 넣고 migrate·clean·info를 부른다. 연결 대상이 틀리면 콜백이 실패시키고,
 * 그때까지 Flyway가 보낸 SQL에 DDL·쓰기가 없어야 한다.
 */
class FlywayTargetAfterConnectCallbackTest {

    private static Flyway flyway(FakeJdbc jdbc, String mode) {
        return Flyway.configure()
                .dataSource(jdbc.dataSource())
                .locations("classpath:db/migration")
                .callbacks(new FlywayTargetAfterConnectCallback(() -> mode))
                .cleanDisabled(false)   // clean 경로에서도 콜백이 먼저 막는지 보기 위해서만(가짜 연결, 실제 DB 없음)
                .load();
    }

    private static boolean hasGuardCause(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof DatabaseGuardException) {
                return true;
            }
        }
        return false;
    }

    @Test
    void supportsOnlyAfterConnect() {
        FlywayTargetAfterConnectCallback cb = new FlywayTargetAfterConnectCallback(() -> "MANUAL");
        Context ctx = mock(Context.class);
        for (Event e : Event.values()) {
            assertThat(cb.supports(e, ctx)).as(e.name()).isEqualTo(e == Event.AFTER_CONNECT);
        }
        assertThat(cb.getCallbackName()).isEqualTo(FlywayTargetAfterConnectCallback.NAME);
    }

    @Test
    void wrongTargetStopsRealMigrateBeforeAnyDdl() {
        FakeJdbc jdbc = FakeJdbc.answering(FakeJdbc.target("soloproject", "soloproject_app"));   // 개발 DB

        Throwable thrown = catchThrowable(() -> flyway(jdbc, "MANUAL").migrate());

        assertThat(thrown).isNotNull();
        assertThat(hasGuardCause(thrown)).as("원인: %s", thrown).isTrue();
        assertThat(jdbc.probeCount()).as("콜백이 Flyway 연결로 대상 확인 SQL을 보냄").isGreaterThanOrEqualTo(1);
        assertThat(jdbc.anyDdlOrWrite()).as("보낸 SQL: %s", jdbc.sql).isFalse();
        assertThat(jdbc.otherSql()).noneMatch(s -> s.toLowerCase().contains("flyway_schema_history"));
    }

    @Test
    void wrongTargetStopsCleanAndInfoToo() {
        FakeJdbc cleanJdbc = FakeJdbc.answering(FakeJdbc.target("soloproject_manual", "soloproject_manual"));
        Throwable clean = catchThrowable(() -> flyway(cleanJdbc, "TEST").clean());
        assertThat(hasGuardCause(clean)).as("원인: %s", clean).isTrue();
        assertThat(cleanJdbc.anyDdlOrWrite()).as("보낸 SQL: %s", cleanJdbc.sql).isFalse();

        FakeJdbc infoJdbc = FakeJdbc.answering(FakeJdbc.target("soloproject_test", "soloproject_test"));
        Throwable info = catchThrowable(() -> flyway(infoJdbc, "MANUAL").info());
        assertThat(hasGuardCause(info)).as("원인: %s", info).isTrue();
    }

    @Test
    void missingModeStopsRealFlyway() {
        FakeJdbc jdbc = FakeJdbc.answering(FakeJdbc.target("soloproject_manual", "soloproject_manual"));
        Throwable thrown = catchThrowable(() -> flyway(jdbc, null).migrate());
        assertThat(hasGuardCause(thrown)).as("원인: %s", thrown).isTrue();
        assertThat(jdbc.anyDdlOrWrite()).isFalse();
    }

    @Test
    void matchingTargetPassesCallbackOnFlywayConnection() {
        FakeJdbc jdbc = FakeJdbc.answering(FakeJdbc.target("soloproject_manual", "soloproject_manual"));

        // info()는 읽기 전용 명령이다. 가짜 연결이라 이후 단계에서 다른 이유로 실패할 수는 있지만 보호 검사 실패여서는 안 된다.
        Throwable thrown = catchThrowable(() -> flyway(jdbc, "MANUAL").info());

        assertThat(hasGuardCause(thrown)).as("원인: %s", thrown).isFalse();
        assertThat(jdbc.probeCount()).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.anyDdlOrWrite()).isFalse();
    }

    @Test
    void handleRejectsMissingConnection() {
        FlywayTargetAfterConnectCallback cb = new FlywayTargetAfterConnectCallback(() -> "MANUAL");
        Context ctx = mock(Context.class);   // getConnection() = null
        assertThatThrownBy(() -> cb.handle(Event.AFTER_CONNECT, ctx)).isInstanceOf(DatabaseGuardException.class);
    }
}
