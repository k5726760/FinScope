package com.soloproject.backend.runway;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.InputErrorMessages;
import com.soloproject.backend.profile.ProfileService;
import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.profile.dto.ProfileRequest;

import tools.jackson.databind.json.JsonMapper;

/**
 * X10 동작 보존(특성) 테스트: 급여 주기별 필드 조합 검증의 오류 목록(필드 순서·reason·종류·문구)과 가정값 병합 결과
 * (API §3·§5.3, SPEC §10.9 기존 계약 유지). 오류 문구는 X10에서 바꾸지 않는 {@link InputErrorMessages}의 기존 함수로 만든다.
 * 리팩터링 전 기존 코드에서 먼저 통과를 확인하고, 리팩터링 뒤 그대로 다시 실행한다. Spring·DB 없음.
 */
class IncomeFieldValidationCharacterizationTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** 2024-06-01 00:00 KST */
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2024-05-31T15:00:00Z"), ZoneOffset.UTC);
    private static final LocalDate ANCHOR = LocalDate.of(2024, 1, 5);

    /** 검증은 저장소 호출 전에 끝난다: 잘못된 조합만 넘기므로 저장소·Outbox 의존성은 쓰이지 않는다 */
    private static List<FieldErrorDetail> profileErrors(String cycle, Integer payday, LocalDate anchor, LocalDate asOf) {
        ProfileService service = new ProfileService(null, null, null, CLOCK, null, null);
        try {
            service.put(1L, new ProfileRequest(0L, asOf, cycle, 0L, payday, anchor, null), null);
        } catch (ApiException e) {
            assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
            return e.errors();
        }
        throw new AssertionError("expected 400");
    }

    private static FieldErrorDetail required(String field, String cycle) {
        return FieldErrorDetail.of(field, "must not be null when payCycle is " + cycle, InputErrorKind.REQUIRED,
                InputErrorMessages.requiredForCycle(InputErrorMessages.label(field), cycle));
    }

    private static FieldErrorDetail mustBeNull(String field, String cycle) {
        return FieldErrorDetail.of(field, "must be null when payCycle is " + cycle, InputErrorKind.UNSUPPORTED_VALUE,
                InputErrorMessages.mustBeEmptyForCycle(InputErrorMessages.label(field), cycle));
    }

    private static final FieldErrorDetail FUTURE = FieldErrorDetail.of("balanceAsOf", "must not be in the future",
            InputErrorKind.RANGE, InputErrorMessages.notFuture(InputErrorMessages.label("balanceAsOf")));

    @Test
    void profileMonthlyCombinationErrorsKeepTheirOrder() {
        LocalDate today = LocalDate.of(2024, 6, 1);
        assertThat(profileErrors("MONTHLY", null, ANCHOR, today))
                .containsExactly(required("payday", "MONTHLY"), mustBeNull("payAnchorDate", "MONTHLY"));
        assertThat(profileErrors("MONTHLY", null, null, LocalDate.of(2024, 6, 2)))
                .containsExactly(required("payday", "MONTHLY"), FUTURE);
        assertThat(profileErrors("MONTHLY", 25, ANCHOR, today)).containsExactly(mustBeNull("payAnchorDate", "MONTHLY"));
    }

    @Test
    void profileBiweeklyCombinationErrorsKeepTheirOrder() {
        LocalDate today = LocalDate.of(2024, 6, 1);
        assertThat(profileErrors("BIWEEKLY", 3, null, today))
                .containsExactly(required("payAnchorDate", "BIWEEKLY"), mustBeNull("payday", "BIWEEKLY"));
        assertThat(profileErrors("BIWEEKLY", 3, ANCHOR, LocalDate.of(2024, 6, 2)))
                .containsExactly(mustBeNull("payday", "BIWEEKLY"), FUTURE);
        assertThat(profileErrors("BIWEEKLY", null, null, today)).containsExactly(required("payAnchorDate", "BIWEEKLY"));
    }

    // ------------------------------------------------------------------ 가정값 병합 (RunwayAssumptions.applyTo)

    private static final RunwayProfile MONTHLY = new RunwayProfile(3, 1_000, LocalDate.of(2024, 5, 1), PayCycle.MONTHLY,
            2_000_000, 25, null, 7);
    private static final RunwayProfile BIWEEKLY = new RunwayProfile(4, 1_000, LocalDate.of(2024, 5, 1), PayCycle.BIWEEKLY,
            900_000, null, ANCHOR, 7);

    private static List<FieldErrorDetail> mergeErrors(RunwayProfile p, String json) {
        try {
            RunwayAssumptions.parse(JSON.readTree(json)).applyTo(p);
        } catch (ApiException e) {
            assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
            return e.errors();
        }
        throw new AssertionError("expected 400");
    }

    private static FieldErrorDetail requiredOnChange(String field) {
        return FieldErrorDetail.of(field, "is required when payCycle changes", InputErrorKind.REQUIRED,
                InputErrorMessages.requiredWhenCycleChanges(InputErrorMessages.label(field)));
    }

    private static FieldErrorDetail explicitNull(String field) {
        return FieldErrorDetail.of(field, "must not be null for this payCycle", InputErrorKind.REQUIRED,
                InputErrorMessages.required(InputErrorMessages.label(field)));
    }

    @Test
    void mergeErrorsKeepTheirOrderAndWording() {
        assertThat(mergeErrors(MONTHLY, "{\"payCycle\":\"BIWEEKLY\"}")).containsExactly(requiredOnChange("payAnchorDate"));
        assertThat(mergeErrors(MONTHLY, "{\"payCycle\":\"BIWEEKLY\",\"payAnchorDate\":\"2024-01-05\",\"payday\":3}"))
                .containsExactly(mustBeNull("payday", "BIWEEKLY"));
        assertThat(mergeErrors(BIWEEKLY, "{\"payday\":10}")).containsExactly(mustBeNull("payday", "BIWEEKLY"));
        assertThat(mergeErrors(BIWEEKLY, "{\"payCycle\":\"MONTHLY\",\"payAnchorDate\":\"2024-01-05\"}"))
                .containsExactly(requiredOnChange("payday"), mustBeNull("payAnchorDate", "MONTHLY"));
        assertThat(mergeErrors(MONTHLY, "{\"payday\":null}")).containsExactly(explicitNull("payday"));
        assertThat(mergeErrors(BIWEEKLY, "{\"payAnchorDate\":null}")).containsExactly(explicitNull("payAnchorDate"));
    }

    @Test
    void mergeResultsKeepTheStoredOrRequestedScheduleFields() {
        assertThat(RunwayAssumptions.parse(JSON.readTree("{\"payCycle\":\"MONTHLY\",\"payday\":20,\"payAnchorDate\":null}"))
                .applyTo(BIWEEKLY))
                .isEqualTo(new RunwayProfile(4, 1_000, LocalDate.of(2024, 5, 1), PayCycle.MONTHLY, 900_000, 20, null, 7));
        assertThat(RunwayAssumptions.parse(JSON.readTree("{\"payCycle\":\"BIWEEKLY\",\"payAnchorDate\":\"2024-02-02\"}"))
                .applyTo(MONTHLY))
                .isEqualTo(new RunwayProfile(3, 1_000, LocalDate.of(2024, 5, 1), PayCycle.BIWEEKLY, 2_000_000, null,
                        LocalDate.of(2024, 2, 2), 7));
        assertThat(RunwayAssumptions.parse(JSON.readTree("{\"payAmount\":5}")).applyTo(BIWEEKLY))
                .isEqualTo(new RunwayProfile(4, 1_000, LocalDate.of(2024, 5, 1), PayCycle.BIWEEKLY, 5, null, ANCHOR, 7));
        assertThat(RunwayAssumptions.parse(JSON.readTree("{}")).applyTo(MONTHLY)).isEqualTo(MONTHLY);
    }
}
