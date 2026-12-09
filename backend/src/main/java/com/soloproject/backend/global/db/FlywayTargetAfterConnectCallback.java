package com.soloproject.backend.global.db;

import java.util.function.Supplier;

import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;

/**
 * Flyway가 실제로 연 연결을 다시 확인하는 보조 장치 (AFTER_CONNECT, 2026-12-08 승인).
 * Flyway 12.4는 연결 직후(DB 종류 확인 다음, validate·스키마 생성·이력 테이블 생성·{@code BEFORE_MIGRATE} 전)에
 * 이 이벤트를 부른다. 그래서 migrate뿐 아니라 info·validate·clean·repair·baseline 등 <b>모든 Flyway 명령</b>과,
 * 테스트가 Spring Flyway 설정을 복사해 직접 만든 Flyway에도 적용된다. 연결은 닫지 않는다.
 * {@code beforeMigrate} 콜백은 쓰지 않는다(스키마·이력 테이블 생성 뒤에 실행되기 때문).
 */
public final class FlywayTargetAfterConnectCallback implements Callback {

    public static final String NAME = "soloproject-db-target-guard";

    private final Supplier<String> modeProperty;

    public FlywayTargetAfterConnectCallback(Supplier<String> modeProperty) {
        this.modeProperty = modeProperty;
    }

    @Override
    public boolean supports(Event event, Context context) {
        return event == Event.AFTER_CONNECT;
    }

    @Override
    public boolean canHandleInTransaction(Event event, Context context) {
        return true;
    }

    @Override
    public void handle(Event event, Context context) {
        DatabaseGuardMode mode = DatabaseGuardMode.require(modeProperty.get());
        DatabaseTargetPolicy.verifyTarget(mode, DatabaseTargetProbe.observe(context.getConnection()));
    }

    @Override
    public String getCallbackName() {
        return NAME;
    }
}
