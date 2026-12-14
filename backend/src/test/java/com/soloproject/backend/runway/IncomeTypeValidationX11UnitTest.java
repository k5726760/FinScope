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
import com.soloproject.backend.profile.domain.WorkDays;
import com.soloproject.backend.profile.dto.ProfileRequest;

import tools.jackson.databind.json.JsonMapper;

/**
 * PX X11 필드 조합 검증 (U1·U3·U4·U6·U7, API §3·§5.3·§9.5): 프로필 PUT 검증과 런웨이 가정값 병합의 오류 목록(필드 순서·reason·
 * 종류·문구)과 병합 결과. 새 문구는 승인된 문장을 문자열로 직접 비교한다. Spring·DB 없음.
 */
class IncomeTypeValidationX11UnitTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** 2024-06-01 00:00 KST */
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2024-05-31T15:00:00Z"), ZoneOffset.UTC);
    private static final LocalDate TODAY = LocalDate.of(2024, 6, 1);
    private static final LocalDate ANCHOR = LocalDate.of(2024, 1, 5);
    private static final List<String> MON_FRI = List.of("MON", "TUE", "WED", "THU", "FRI");

    private static List<FieldErrorDetail> profileErrors(String cycle, long pay, Integer payday, LocalDate anchor,
                                                        List<String> workDays, LocalDate asOf) {
        ProfileService service = new ProfileService(null, null, null, CLOCK, null, null);
        try {
            service.put(1L, new ProfileRequest(0L, asOf, cycle, pay, payday, anchor, null, workDays), null);
        } catch (ApiException e) {
            assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
            return e.errors();
        }
        throw new AssertionError("expected 400");
    }

    private static FieldErrorDetail required(String field, String cycle, String message) {
        return FieldErrorDetail.of(field, "must not be null when payCycle is " + cycle, InputErrorKind.REQUIRED, message);
    }

    private static FieldErrorDetail mustBeNull(String field, String cycle, String message) {
        return FieldErrorDetail.of(field, "must be null when payCycle is " + cycle, InputErrorKind.UNSUPPORTED_VALUE, message);
    }

    private static final FieldErrorDetail BAD_WORK_DAYS = FieldErrorDetail.of("workDays",
            "must be 1 to 7 distinct values of MON, TUE, WED, THU, FRI, SAT, SUN", InputErrorKind.UNSUPPORTED_VALUE,
            "근무 요일은 MON, TUE, WED, THU, FRI, SAT, SUN 중에서 겹치지 않게 1~7개를 선택해 주세요.");

    private static final FieldErrorDetail NONE_PAY = FieldErrorDetail.of("payAmount", "must be 0 when payCycle is NONE",
            InputErrorKind.UNSUPPORTED_VALUE, "급여 주기가 정기 소득 없음이면 회당 급여 금액을 0으로 입력해 주세요.");

    private static final FieldErrorDetail FUTURE = FieldErrorDetail.of("balanceAsOf", "must not be in the future",
            InputErrorKind.RANGE, InputErrorMessages.notFuture(InputErrorMessages.label("balanceAsOf")));

    @Test
    void approvedDisplayNamesAndChoiceMessage() {
        assertThat(InputErrorMessages.payCycleValues())
                .isEqualTo("급여 주기는 매월 지급, 2주마다 지급, 매주 지급, 근무일마다 지급, 정기 소득 없음, 비정기 소득 중 하나를 선택해 주세요.");
        assertThat(InputErrorMessages.label("workDays")).isEqualTo("근무 요일");
        // 기존 확정 문구(F6·F14)는 그대로
        assertThat(InputErrorMessages.requiredForCycle("급여일", "MONTHLY")).isEqualTo("급여 주기가 매월 지급이면 급여일을 입력해 주세요.");
        assertThat(InputErrorMessages.mustBeEmptyForCycle("급여일", "BIWEEKLY")).isEqualTo("급여를 2주마다 받는 경우 급여일을 비워 주세요.");
    }

    @Test
    void weeklyRequiresAnchorAndForbidsPaydayAndWorkDays() {
        assertThat(profileErrors("WEEKLY", 1, 3, null, MON_FRI, TODAY)).containsExactly(
                required("payAnchorDate", "WEEKLY", "급여 주기가 매주 지급이면 기준 지급일을 입력해 주세요."),
                mustBeNull("payday", "WEEKLY", "급여 주기가 매주 지급이면 급여일을 비워 주세요."),
                mustBeNull("workDays", "WEEKLY", "급여 주기가 매주 지급이면 근무 요일을 비워 주세요."));
        assertThat(profileErrors("WEEKLY", 1, null, ANCHOR, null, TODAY.plusDays(1))).containsExactly(FUTURE);
    }

    @Test
    void dailyRequiresValidWorkDaysAndForbidsPaydayAndAnchor() {
        assertThat(profileErrors("DAILY", 1, 3, ANCHOR, null, TODAY.plusDays(1))).containsExactly(
                required("workDays", "DAILY", "급여 주기가 근무일마다 지급이면 근무 요일을 입력해 주세요."),
                mustBeNull("payday", "DAILY", "급여 주기가 근무일마다 지급이면 급여일을 비워 주세요."),
                mustBeNull("payAnchorDate", "DAILY", "급여 주기가 근무일마다 지급이면 기준 지급일을 비워 주세요."),
                FUTURE);
        for (List<String> bad : List.of(List.<String>of(), List.of("MON", "MON"), List.of("mon"), List.of("MONDAY"),
                List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN", "MON"))) {
            assertThat(profileErrors("DAILY", 1, null, null, bad, TODAY)).as(bad.toString()).containsExactly(BAD_WORK_DAYS);
        }
        assertThat(profileErrors("DAILY", 1, 3, null, List.of(), TODAY)).containsExactly(BAD_WORK_DAYS,
                mustBeNull("payday", "DAILY", "급여 주기가 근무일마다 지급이면 급여일을 비워 주세요."));
    }

    @Test
    void noneForbidsEveryScheduleFieldThenANonZeroAmount() {
        assertThat(profileErrors("NONE", 5, 3, ANCHOR, MON_FRI, TODAY.plusDays(1))).containsExactly(
                mustBeNull("payday", "NONE", "급여 주기가 정기 소득 없음이면 급여일을 비워 주세요."),
                mustBeNull("payAnchorDate", "NONE", "급여 주기가 정기 소득 없음이면 기준 지급일을 비워 주세요."),
                mustBeNull("workDays", "NONE", "급여 주기가 정기 소득 없음이면 근무 요일을 비워 주세요."),
                NONE_PAY, FUTURE);
        assertThat(profileErrors("NONE", 1, null, null, null, TODAY)).containsExactly(NONE_PAY);
    }

    @Test
    void existingCyclesNowAlsoForbidWorkDaysAfterTheirOldErrors() {
        assertThat(profileErrors("MONTHLY", 1, null, ANCHOR, MON_FRI, TODAY)).containsExactly(
                required("payday", "MONTHLY", "급여 주기가 매월 지급이면 급여일을 입력해 주세요."),
                mustBeNull("payAnchorDate", "MONTHLY", "급여 주기가 매월 지급이면 기준 지급일을 비워 주세요."),
                mustBeNull("workDays", "MONTHLY", "급여 주기가 매월 지급이면 근무 요일을 비워 주세요."));
        assertThat(profileErrors("BIWEEKLY", 1, 3, null, MON_FRI, TODAY)).containsExactly(
                required("payAnchorDate", "BIWEEKLY", "급여 주기가 2주마다 지급이면 기준 지급일을 입력해 주세요."),
                mustBeNull("payday", "BIWEEKLY", "급여를 2주마다 받는 경우 급여일을 비워 주세요."),
                mustBeNull("workDays", "BIWEEKLY", "급여를 2주마다 받는 경우 근무 요일을 비워 주세요."));
    }

    // ------------------------------------------------------------------ 가정값 병합 (RunwayAssumptions)

    private static final RunwayProfile MONTHLY = new RunwayProfile(3, 1_000, LocalDate.of(2024, 5, 1), PayCycle.MONTHLY,
            2_000_000, 25, null, 7);
    private static final RunwayProfile WEEKLY = new RunwayProfile(4, 1_000, LocalDate.of(2024, 5, 1), PayCycle.WEEKLY,
            300_000, null, ANCHOR, 7);
    private static final RunwayProfile DAILY = new RunwayProfile(5, 1_000, LocalDate.of(2024, 5, 1), PayCycle.DAILY,
            100_000, null, null, 7, WorkDays.fromCodes(MON_FRI));
    private static final RunwayProfile NONE = new RunwayProfile(6, 1_000, LocalDate.of(2024, 5, 1), PayCycle.NONE,
            0, null, null, 7);

    private static RunwayProfile merge(RunwayProfile p, String json) {
        return RunwayAssumptions.parse(JSON.readTree(json)).applyTo(p);
    }

    private static List<FieldErrorDetail> mergeErrors(RunwayProfile p, String json) {
        try {
            merge(p, json);
        } catch (ApiException e) {
            assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
            return e.errors();
        }
        throw new AssertionError("expected 400");
    }

    private static List<FieldErrorDetail> parseErrors(String json) {
        try {
            RunwayAssumptions.parse(JSON.readTree(json));
        } catch (ApiException e) {
            return e.errors();
        }
        throw new AssertionError("expected 400");
    }

    private static FieldErrorDetail requiredOnChange(String field) {
        return FieldErrorDetail.of(field, "is required when payCycle changes", InputErrorKind.REQUIRED,
                InputErrorMessages.requiredWhenCycleChanges(InputErrorMessages.label(field)));
    }

    private static FieldErrorDetail mergeNull(String field, String cycle) {
        return FieldErrorDetail.of(field, "must be null when payCycle is " + cycle, InputErrorKind.UNSUPPORTED_VALUE,
                InputErrorMessages.mustBeEmptyForCycle(InputErrorMessages.label(field), cycle));
    }

    @Test
    void changingToNoneDropsTheStoredAmountAndSchedule() {
        assertThat(merge(MONTHLY, "{\"payCycle\":\"NONE\"}"))
                .isEqualTo(new RunwayProfile(3, 1_000, LocalDate.of(2024, 5, 1), PayCycle.NONE, 0, null, null, 7, null));
        assertThat(merge(DAILY, "{\"payCycle\":\"NONE\",\"payAmount\":0,\"workDays\":null}"))
                .isEqualTo(new RunwayProfile(5, 1_000, LocalDate.of(2024, 5, 1), PayCycle.NONE, 0, null, null, 7, null));
        assertThat(mergeErrors(MONTHLY, "{\"payCycle\":\"NONE\",\"payAmount\":1,\"payday\":25}"))
                .containsExactly(mergeNull("payday", "NONE"), NONE_PAY);
        assertThat(mergeErrors(NONE, "{\"payAmount\":1}")).containsExactly(NONE_PAY);
    }

    @Test
    void changingToWeeklyOrDailyRequiresTheirScheduleField() {
        assertThat(mergeErrors(MONTHLY, "{\"payCycle\":\"WEEKLY\"}")).containsExactly(requiredOnChange("payAnchorDate"));
        assertThat(mergeErrors(WEEKLY, "{\"payCycle\":\"DAILY\",\"payAnchorDate\":\"2024-01-05\"}"))
                .containsExactly(requiredOnChange("workDays"), mergeNull("payAnchorDate", "DAILY"));
        assertThat(mergeErrors(MONTHLY, "{\"payCycle\":\"DAILY\",\"workDays\":[\"MON\",\"MON\"],\"payday\":1}"))
                .containsExactly(BAD_WORK_DAYS, mergeNull("payday", "DAILY"));
        assertThat(mergeErrors(DAILY, "{\"workDays\":null}")).containsExactly(FieldErrorDetail.of("workDays",
                "must not be null for this payCycle", InputErrorKind.REQUIRED, InputErrorMessages.required("근무 요일")));
        assertThat(mergeErrors(WEEKLY, "{\"workDays\":[\"MON\"]}")).containsExactly(mergeNull("workDays", "WEEKLY"));
        // BIWEEKLY → WEEKLY도 주기 변경이라 anchor를 다시 보내야 한다 (API §5.3)
        RunwayProfile biweekly = new RunwayProfile(8, 1, LocalDate.of(2024, 5, 1), PayCycle.BIWEEKLY, 9, null, ANCHOR, 0);
        assertThat(mergeErrors(biweekly, "{\"payCycle\":\"WEEKLY\"}")).containsExactly(requiredOnChange("payAnchorDate"));
    }

    @Test
    void mergeResultsKeepOnlyTheFieldsOfTheResultingCycle() {
        assertThat(merge(MONTHLY, "{\"payCycle\":\"DAILY\",\"workDays\":[\"FRI\",\"MON\"],\"payAmount\":50000}"))
                .isEqualTo(new RunwayProfile(3, 1_000, LocalDate.of(2024, 5, 1), PayCycle.DAILY, 50_000, null, null, 7,
                        WorkDays.fromCodes(List.of("MON", "FRI"))));
        assertThat(merge(DAILY, "{\"payCycle\":\"WEEKLY\",\"payAnchorDate\":\"2024-02-02\"}"))
                .isEqualTo(new RunwayProfile(5, 1_000, LocalDate.of(2024, 5, 1), PayCycle.WEEKLY, 100_000, null,
                        LocalDate.of(2024, 2, 2), 7, null));
        assertThat(merge(DAILY, "{\"payAmount\":7}"))   // 같은 주기: 저장된 근무 요일 유지
                .isEqualTo(new RunwayProfile(5, 1_000, LocalDate.of(2024, 5, 1), PayCycle.DAILY, 7, null, null, 7,
                        WorkDays.fromCodes(MON_FRI)));
        assertThat(merge(WEEKLY, "{}")).isEqualTo(WEEKLY);
        assertThat(merge(NONE, "{\"payCycle\":\"MONTHLY\",\"payday\":10}"))   // 저장된 금액 0을 그대로 쓴다
                .isEqualTo(new RunwayProfile(6, 1_000, LocalDate.of(2024, 5, 1), PayCycle.MONTHLY, 0, 10, null, 7));
        // 병합 결과는 유형별 불변식을 만족한다
        assertThat(RunwayInputs.pay(merge(MONTHLY, "{\"payCycle\":\"NONE\"}")).monthlyIncome()).isZero();
    }

    @Test
    void workDaysFormatErrorsAreDetectedWhileParsing() {
        FieldErrorDetail format = FieldErrorDetail.of("workDays", "invalid value", InputErrorKind.FORMAT,
                "근무 요일의 입력 형식이 올바르지 않습니다.");
        for (String body : List.of("{\"workDays\":\"MON\"}", "{\"workDays\":1}", "{\"workDays\":{}}", "{\"workDays\":true}",
                "{\"workDays\":[null]}", "{\"workDays\":[1]}", "{\"workDays\":[\"MON\",{}]}", "{\"workDays\":[[\"MON\"]]}")) {
            assertThat(parseErrors(body)).as(body).containsExactly(format);
        }
        RunwayAssumptions ok = RunwayAssumptions.parse(JSON.readTree("{\"workDays\":[\"WED\",\"MON\"]}"));
        assertThat(ok.workDaysPresent()).isTrue();
        assertThat(ok.workDays()).containsExactly("WED", "MON");
        assertThat(RunwayAssumptions.parse(JSON.readTree("{\"payCycle\":\"DAILY\"}")).payCycle()).isEqualTo(PayCycle.DAILY);
    }
}
