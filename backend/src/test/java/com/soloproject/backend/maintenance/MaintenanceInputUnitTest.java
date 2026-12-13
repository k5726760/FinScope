package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.maintenance.dto.MaintenanceWindowRequest;
import com.soloproject.backend.maintenance.dto.ServiceModeRequest;

/** 점검 모드·점검 안내 입력 검증 (SPEC §10.7 Q6, PX X9 E3). DB CHECK와 같은 코드 포인트 기준 */
class MaintenanceInputUnitTest {

    private static final String EMOJI = new String(Character.toChars(0x1F600));
    private static final OffsetDateTime START = OffsetDateTime.of(2026, 12, 20, 2, 0, 0, 0, ZoneOffset.ofHours(9));

    private static List<String> fields(Runnable r) {
        ApiException e = catchThrowableOfType(ApiException.class, r::run);
        assertThat(e).isNotNull();
        assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
        return e.errors().stream().map(f -> f.field()).toList();
    }

    // ------------------------------------------------------------------ 점검 모드

    @Test
    void serviceModeMessageRules() {
        assertThat(ServiceModeInput.from(new ServiceModeRequest(true, null, null)).message()).isNull();
        assertThat(ServiceModeInput.from(new ServiceModeRequest(true, "m".repeat(500), null)).message()).hasSize(500);
        assertThat(ServiceModeInput.from(new ServiceModeRequest(true, EMOJI.repeat(500), null)).message()).hasSize(1000);   // 코드 포인트 500
        assertThat(ServiceModeInput.from(new ServiceModeRequest(false, "a", null)).enabled()).isFalse();
        assertThat(fields(() -> ServiceModeInput.from(new ServiceModeRequest(true, "m".repeat(501), null)))).containsExactly("message");
        assertThat(fields(() -> ServiceModeInput.from(new ServiceModeRequest(true, EMOJI.repeat(501), null)))).containsExactly("message");
        assertThat(fields(() -> ServiceModeInput.from(new ServiceModeRequest(true, "", null)))).containsExactly("message");
        assertThat(fields(() -> ServiceModeInput.from(new ServiceModeRequest(true, " \t\n", null)))).containsExactly("message");
        assertThat(fields(() -> ServiceModeInput.from(new ServiceModeRequest(true, "a\u0000b", null)))).containsExactly("message");
        assertThat(fields(() -> ServiceModeInput.from(new ServiceModeRequest(true, "a\uD800b", null)))).containsExactly("message");
        assertThat(fields(() -> ServiceModeInput.from(new ServiceModeRequest(true, "a\uDC00", null)))).containsExactly("message");
        assertThat(fields(() -> ServiceModeInput.from(new ServiceModeRequest(null, null, null)))).containsExactly("enabled");
        assertThat(fields(() -> ServiceModeInput.from(null))).containsExactly("body");
    }

    @Test
    void serviceModeExpectedEndAllowsPastAndTruncatesToSeconds() {
        OffsetDateTime past = OffsetDateTime.of(2001, 1, 1, 0, 0, 0, 999_000_000, ZoneOffset.UTC);
        assertThat(ServiceModeInput.from(new ServiceModeRequest(true, null, past)).expectedEndAt()).isEqualTo(Instant.parse("2001-01-01T00:00:00Z"));
        assertThat(fields(() -> ServiceModeInput.from(new ServiceModeRequest(true, null,
                OffsetDateTime.of(1969, 12, 31, 23, 59, 59, 0, ZoneOffset.UTC))))).containsExactly("expectedEndAt");
    }

    @Test
    void serviceModeChangedFieldsDetectsEachFieldAndNoOp() {
        Instant end = Instant.parse("2026-12-20T00:00:00Z");
        ServiceModeRow row = new ServiceModeRow(true, "m", end, 1L, end, 3);
        assertThat(new ServiceModeInput(true, "m", end).changedFields(row)).isEmpty();
        assertThat(new ServiceModeInput(false, "m", end).changedFields(row)).containsExactly("enabled");
        assertThat(new ServiceModeInput(true, null, end).changedFields(row)).containsExactly("message");
        assertThat(new ServiceModeInput(true, "m", null).changedFields(row)).containsExactly("expectedEndAt");
    }

    // ------------------------------------------------------------------ 점검 안내

    private static MaintenanceWindowRequest window(String title, String body, OffsetDateTime s, OffsetDateTime e) {
        return new MaintenanceWindowRequest(title, body, s, e);
    }

    @Test
    void windowLengthAndCharacterRules() {
        assertThat(MaintenanceWindowInput.from(window("가".repeat(100), "b".repeat(2000), START, START.plusHours(1))).title()).hasSize(100);
        assertThat(MaintenanceWindowInput.from(window(EMOJI.repeat(100), EMOJI.repeat(2000), START, START.plusHours(1))).body()).hasSize(4000);
        assertThat(fields(() -> MaintenanceWindowInput.from(window("가".repeat(101), "b", START, START.plusHours(1))))).containsExactly("title");
        assertThat(fields(() -> MaintenanceWindowInput.from(window(EMOJI.repeat(101), "b", START, START.plusHours(1))))).containsExactly("title");
        assertThat(fields(() -> MaintenanceWindowInput.from(window("t", "b".repeat(2001), START, START.plusHours(1))))).containsExactly("body");
        assertThat(fields(() -> MaintenanceWindowInput.from(window(" ", "\n", START, START.plusHours(1))))).containsExactly("title", "body");
        assertThat(fields(() -> MaintenanceWindowInput.from(window(null, null, null, null))))
                .containsExactly("title", "body", "scheduledStartAt", "scheduledEndAt");
        assertThat(fields(() -> MaintenanceWindowInput.from(window("a\u0000", "b\uD83D", START, START.plusHours(1))))).containsExactly("title", "body");
        assertThat(fields(() -> MaintenanceWindowInput.from(null))).containsExactly("body");
    }

    @Test
    void windowPeriodIsComparedAfterTruncatingToSecondsAndPastIsAllowed() {
        assertThat(fields(() -> MaintenanceWindowInput.from(window("t", "b", START, START)))).containsExactly("scheduledEndAt");
        assertThat(fields(() -> MaintenanceWindowInput.from(window("t", "b", START.plusHours(1), START)))).containsExactly("scheduledEndAt");
        assertThat(fields(() -> MaintenanceWindowInput.from(window("t", "b", START, START.plusNanos(999_000_000)))))   // 버리면 같은 초
                .containsExactly("scheduledEndAt");
        MaintenanceWindowInput ok = MaintenanceWindowInput.from(window("t", "b", START.plusNanos(500_000_000), START.plusSeconds(1)));
        assertThat(ok.scheduledStartAt()).isEqualTo(START.toInstant());
        assertThat(ok.scheduledEndAt()).isEqualTo(START.toInstant().plusSeconds(1));
        OffsetDateTime past = OffsetDateTime.of(2001, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
        assertThat(MaintenanceWindowInput.from(window("t", "b", past, past.plusHours(1))).scheduledEndAt()).isBefore(Instant.now());
        assertThat(fields(() -> MaintenanceWindowInput.from(window("t", "b", OffsetDateTime.of(1969, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC), past))))
                .containsExactly("scheduledStartAt");
    }

    @Test
    void windowChangedFields() {
        Instant s = START.toInstant();
        MaintenanceWindowRow row = new MaintenanceWindowRow(1, "t", "b", s, s.plusSeconds(60), MaintenanceWindowRow.SCHEDULED, 1L, 1L, s, s, 0);
        assertThat(new MaintenanceWindowInput("t", "b", s, s.plusSeconds(60)).changedFields(row)).isEmpty();
        assertThat(new MaintenanceWindowInput("t2", "b2", s.plusSeconds(1), s.plusSeconds(61)).changedFields(row))
                .containsExactly("title", "body", "scheduledStartAt", "scheduledEndAt");
    }
}
