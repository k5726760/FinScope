package com.soloproject.backend.global.db;

import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationInfoService;
import org.flywaydb.core.api.MigrationVersion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;

import com.soloproject.backend.global.db.DatabaseTargetPolicy.MigrationApproval;
import com.soloproject.backend.global.db.DatabaseTargetPolicy.PendingMigration;
import com.soloproject.backend.global.db.DatabaseTargetProbe.Observation;

/**
 * Spring Boot 자동 migrate 직전의 주 보호 장치 (2026-12-08 승인, AGENTS §9.4).
 * {@code FlywayMigrationInitializer}가 {@code flyway.migrate()} 대신 이 메서드를 부른다. 순서:
 * <ol>
 *   <li>모드 필수 확인(없거나 틀리면 중단), 승인값 형식 확인 — DB 접속 전</li>
 *   <li>{@code flyway.getConfiguration().getDataSource()}(Flyway가 실제로 쓸 DataSource, {@code spring.flyway.url}·
 *       {@code user}·{@code @FlywayDataSource}가 있으면 그것)에서 연결 하나로 대상 확인 — Flyway SQL 0건인 시점</li>
 *   <li>{@code flyway.info()}(읽기 전용)로 대기 목록을 읽어 승인 판정</li>
 *   <li>모두 통과했을 때만 {@code flyway.migrate()}</li>
 * </ol>
 * 어느 단계든 실패하면 예외가 그대로 올라가 컨텍스트 시작이 실패한다. 잡아서 계속 진행하는 경로(fallback)는 없다.
 * Flyway가 실제로 연 연결은 {@link FlywayTargetAfterConnectCallback}이 다시 확인한다.
 */
public final class FlywayTargetGuardStrategy implements FlywayMigrationStrategy {

    private static final Logger log = LoggerFactory.getLogger(FlywayTargetGuardStrategy.class);

    private final Supplier<String> modeProperty;
    private final Supplier<String> approvalProperty;

    public FlywayTargetGuardStrategy(Supplier<String> modeProperty, Supplier<String> approvalProperty) {
        this.modeProperty = modeProperty;
        this.approvalProperty = approvalProperty;
    }

    @Override
    public void migrate(Flyway flyway) {
        DatabaseGuardMode mode = DatabaseGuardMode.require(modeProperty.get());
        MigrationApproval approval = DatabaseTargetPolicy.parseApproval(approvalProperty.get());

        Observation target = DatabaseTargetProbe.observe(flyway.getConfiguration().getDataSource());
        DatabaseTargetPolicy.verifyTarget(mode, target);

        MigrationInfoService info = flyway.info();
        MigrationInfo current = info.current();
        MigrationVersion currentVersion = current == null ? null : current.getVersion();
        List<PendingMigration> pending = Arrays.stream(info.pending())
                .map(m -> new PendingMigration(m.getVersion(), m.getDescription()))
                .toList();
        DatabaseTargetPolicy.verifyMigrations(mode, target.database(), currentVersion, pending, approval);

        log.info("db-guard: mode={}, database={}, user={}, server={}:{}, current={}, pending={}, approval={}",
                mode, target.database(), target.currentUser(), target.serverAddress(), target.serverPort(),
                currentVersion, DatabaseTargetPolicy.versions(pending), approval == null ? "none" : approval);
        flyway.migrate();
    }
}
