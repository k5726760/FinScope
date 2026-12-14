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
import com.soloproject.backend.income.IncomeRequest;
import com.soloproject.backend.profile.ProfileService;
import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.profile.dto.ProfileRequest;

import tools.jackson.databind.json.JsonMapper;

/**
 * PX X12 필드 조합 검증 (V3·V6, API §3·§5.3·§5.4·§9.5): 프로필 PUT 검증 오류 목록(순서·reason·종류·문구), 런웨이 가정값 병합의 예상
 * 월 소득 상속 규칙, 소득 시뮬레이션 요청의 유형 전환 필드 형식 검증. 새 문구는 승인된 문장을 문자열로 직접 비교한다. Spring·DB 없음.
 */
class IncomeTypeValidationX12UnitTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** 2024-06-01 00:00 KST */
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2024-05-31T15:00:00Z"), ZoneOffset.UTC);
    private static final LocalDate TODAY = LocalDate.of(2024, 6, 1);
    private static final LocalDate ANCHOR = LocalDate.of(2024, 1, 5);
    private static final LocalDate AS_OF = LocalDate.of(2024, 5, 1);

    private static List<FieldErrorDetail> profileErrors(String cycle, long pay, Integer payday, LocalDate anchor,
                                                        List<String> workDays, Long expected, LocalDate asOf) {
        ProfileService service = new ProfileService(null, null, null, CLOCK, null, null);
        try {
            service.put(1L, new ProfileRequest(0L, asOf, cycle, pay, payday, anchor, null, workDays, expected), null);
        } catch (ApiException e) {
            assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
            return e.errors();
        }
        throw new AssertionError("expected 400");
    }

    private static FieldErrorDetail mustBeNull(String field, String cycle, String message) {
        return FieldErrorDetail.of(field, "must be null when payCycle is " + cycle, InputErrorKind.UNSUPPORTED_VALUE, message);
    }

    private static final FieldErrorDetail IRREGULAR_PAY = FieldErrorDetail.of("payAmount", "must be 0 when payCycle is IRREGULAR",
            InputErrorKind.UNSUPPORTED_VALUE, "급여 주기가 비정기 소득이면 회당 급여 금액을 0으로 입력해 주세요.");
    private static final FieldErrorDetail NONE_PAY = FieldErrorDetail.of("payAmount", "must be 0 when payCycle is NONE",
            InputErrorKind.UNSUPPORTED_VALUE, "급여 주기가 정기 소득 없음이면 회당 급여 금액을 0으로 입력해 주세요.");
    private static final FieldErrorDetail FUTURE = FieldErrorDetail.of("balanceAsOf", "must not be in the future",
            InputErrorKind.RANGE, InputErrorMessages.notFuture(InputErrorMessages.label("balanceAsOf")));

    @Test
    void approvedDisplayNameAndMessages() {
        assertThat(InputErrorMessages.payCycleValues()).isEqualTo(
                "급여 주기는 매월 지급, 2주마다 지급, 매주 지급, 근무일마다 지급, 정기 소득 없음, 비정기 소득 중 하나를 선택해 주세요.");
        assertThat(InputErrorMessages.payScheduleRequired()).isEqualTo("변경할 소득 유형을 함께 입력해 주세요.");
        assertThat(InputErrorMessages.label("expectedMonthlyIncome")).isEqualTo("예상 월 소득");
        assertThat(InputErrorMessages.mustBeZeroForCycle(InputErrorMessages.label("requestedMonthlyIncome"), "NONE"))
                .isEqualTo("급여 주기가 정기 소득 없음이면 변경할 월 소득을 0으로 입력해 주세요.");
    }

    /** 오류 순서: 비워야 할 필드(payday → payAnchorDate → workDays → expectedMonthlyIncome) → NONE·IRREGULAR의 payAmount → 기준일 */
    @Test
    void profileIrregularRejectsScheduleFieldsThenPayAmount() {
        assertThat(profileErrors("IRREGULAR", 5, 25, ANCHOR, List.of("MON"), 100L, TODAY.plusDays(1))).containsExactly(
                mustBeNull("payday", "IRREGULAR", "급여 주기가 비정기 소득이면 급여일을 비워 주세요."),
                mustBeNull("payAnchorDate", "IRREGULAR", "급여 주기가 비정기 소득이면 기준 지급일을 비워 주세요."),
                mustBeNull("workDays", "IRREGULAR", "급여 주기가 비정기 소득이면 근무 요일을 비워 주세요."),
                IRREGULAR_PAY, FUTURE);
        assertThat(profileErrors("IRREGULAR", 1, null, null, null, 0L, TODAY)).containsExactly(IRREGULAR_PAY);
    }

    @Test
    void profileOtherTypesRejectExpectedIncomeAsTheLastForbiddenField() {
        assertThat(profileErrors("MONTHLY", 1, 25, null, List.of("MON"), 0L, TODAY)).containsExactly(
                mustBeNull("workDays", "MONTHLY", "급여 주기가 매월 지급이면 근무 요일을 비워 주세요."),
                mustBeNull("expectedMonthlyIncome", "MONTHLY", "급여 주기가 매월 지급이면 예상 월 소득을 비워 주세요."));
        assertThat(profileErrors("BIWEEKLY", 1, null, ANCHOR, null, 1L, TODAY)).containsExactly(
                mustBeNull("expectedMonthlyIncome", "BIWEEKLY", "급여를 2주마다 받는 경우 예상 월 소득을 비워 주세요."));
        assertThat(profileErrors("WEEKLY", 1, null, ANCHOR, null, 1L, TODAY)).containsExactly(
                mustBeNull("expectedMonthlyIncome", "WEEKLY", "급여 주기가 매주 지급이면 예상 월 소득을 비워 주세요."));
        assertThat(profileErrors("DAILY", 1, null, null, List.of("MON"), 1L, TODAY)).containsExactly(
                mustBeNull("expectedMonthlyIncome", "DAILY", "급여 주기가 근무일마다 지급이면 예상 월 소득을 비워 주세요."));
        assertThat(profileErrors("NONE", 1, null, null, List.of("MON"), 1L, TODAY)).containsExactly(
                mustBeNull("workDays", "NONE", "급여 주기가 정기 소득 없음이면 근무 요일을 비워 주세요."),
                mustBeNull("expectedMonthlyIncome", "NONE", "급여 주기가 정기 소득 없음이면 예상 월 소득을 비워 주세요."),
                NONE_PAY);
    }

    // ------------------------------------------------------------------ 런웨이 가정값 병합 (V6)

    private static final RunwayProfile MONTHLY = new RunwayProfile(3, 1_000, AS_OF, PayCycle.MONTHLY, 2_000_000, 25, null, 7);
    private static final RunwayProfile IRR = new RunwayProfile(9, 1_000, AS_OF, PayCycle.IRREGULAR, 0, null, null, 7, null,
            500_000L);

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

    private static RunwayProfile irregular(long version, Long expected) {
        return new RunwayProfile(version, 1_000, AS_OF, PayCycle.IRREGULAR, 0, null, null, 7, null, expected);
    }

    @Test
    void keepingIrregularInheritsOmittedExpectedIncomeAndKeepsNullDistinctFromZero() {
        assertThat(merge(IRR, "{}")).isEqualTo(IRR);
        assertThat(merge(IRR, "{\"expectedMonthlyIncome\":null}")).isEqualTo(irregular(9, null));
        assertThat(merge(IRR, "{\"expectedMonthlyIncome\":0}")).isEqualTo(irregular(9, 0L));
        assertThat(merge(IRR, "{\"expectedMonthlyIncome\":999999999999}")).isEqualTo(irregular(9, 999_999_999_999L));
        assertThat(merge(IRR, "{\"payCycle\":\"IRREGULAR\"}")).isEqualTo(IRR);   // 같은 유형을 명시해도 유지
    }

    @Test
    void switchingToOrFromIrregularNeverInventsOrInheritsExpectedIncome() {
        assertThat(merge(MONTHLY, "{\"payCycle\":\"IRREGULAR\"}")).isEqualTo(irregular(3, null));   // 저장 금액 2,000,000을 버림
        assertThat(merge(MONTHLY, "{\"payCycle\":\"IRREGULAR\",\"expectedMonthlyIncome\":700000}")).isEqualTo(irregular(3, 700_000L));
        assertThat(merge(IRR, "{\"payCycle\":\"MONTHLY\",\"payday\":25}"))
                .isEqualTo(new RunwayProfile(9, 1_000, AS_OF, PayCycle.MONTHLY, 0, 25, null, 7, null, null));
        assertThat(merge(IRR, "{\"payCycle\":\"NONE\"}"))
                .isEqualTo(new RunwayProfile(9, 1_000, AS_OF, PayCycle.NONE, 0, null, null, 7, null, null));
        assertThat(merge(MONTHLY, "{\"expectedMonthlyIncome\":null}")).isEqualTo(MONTHLY);   // 명시적 null은 다른 유형에서도 허용
    }

    @Test
    void mergeRejectsExpectedIncomeOnOtherTypesAndNonZeroIrregularPay() {
        assertThat(mergeErrors(MONTHLY, "{\"expectedMonthlyIncome\":0}")).containsExactly(mustBeNull("expectedMonthlyIncome",
                "MONTHLY", "급여 주기가 매월 지급이면 예상 월 소득을 비워 주세요."));
        assertThat(mergeErrors(IRR, "{\"payCycle\":\"NONE\",\"expectedMonthlyIncome\":1,\"payAmount\":1}")).containsExactly(
                mustBeNull("expectedMonthlyIncome", "NONE", "급여 주기가 정기 소득 없음이면 예상 월 소득을 비워 주세요."), NONE_PAY);
        assertThat(mergeErrors(MONTHLY, "{\"payCycle\":\"IRREGULAR\",\"payday\":25,\"payAmount\":5}")).containsExactly(
                mustBeNull("payday", "IRREGULAR", "급여 주기가 비정기 소득이면 급여일을 비워 주세요."), IRREGULAR_PAY);
        assertThat(mergeErrors(IRR, "{\"payAmount\":1}")).containsExactly(IRREGULAR_PAY);
        assertThat(mergeErrors(IRR, "{\"payCycle\":\"WEEKLY\",\"expectedMonthlyIncome\":5}")).containsExactly(
                FieldErrorDetail.of("payAnchorDate", "is required when payCycle changes", InputErrorKind.REQUIRED,
                        InputErrorMessages.requiredWhenCycleChanges("기준 지급일")),
                mustBeNull("expectedMonthlyIncome", "WEEKLY", "급여 주기가 매주 지급이면 예상 월 소득을 비워 주세요."));
    }

    @Test
    void expectedIncomeFormatIsCheckedWhileParsing() {
        for (String bad : new String[] {"-1", "1000000000000", "\"1\"", "1.5", "true", "[]"}) {
            try {
                RunwayAssumptions.parse(JSON.readTree("{\"expectedMonthlyIncome\":" + bad + "}"));
                throw new AssertionError("expected 400 for " + bad);
            } catch (ApiException e) {
                assertThat(e.errors()).extracting(FieldErrorDetail::field).as(bad).containsExactly("expectedMonthlyIncome");
                assertThat(e.errors()).extracting(FieldErrorDetail::reason).as(bad)
                        .containsExactly("must be an integer between 0 and 999999999999");
            }
        }
        assertThat(RunwayAssumptions.parse(JSON.readTree("{\"payCycle\":\"IRREGULAR\"}")).payCycle())
                .isEqualTo(PayCycle.IRREGULAR);
    }

    // ------------------------------------------------------------------ 소득 시뮬레이션 요청 (V3)

    @Test
    void incomeRequestParsesScheduleFieldsWithTheRunwayRules() {
        IncomeRequest r = IncomeRequest.parse(JSON.readTree(
                "{\"requestedMonthlyIncome\":1,\"payCycle\":\"WEEKLY\",\"payAnchorDate\":\"2024-01-05\"}"));
        assertThat(r.schedule().payCycle()).isEqualTo(PayCycle.WEEKLY);
        assertThat(r.schedule().payAnchorDate()).isEqualTo(ANCHOR);
        assertThat(r.schedule().payAmount()).isNull();
        assertThat(r.schedule().expectedPresent()).isFalse();
        assertThat(r.schedule().applyTo(MONTHLY).payCycle()).isEqualTo(PayCycle.WEEKLY);

        IncomeRequest plain = IncomeRequest.parse(JSON.readTree("{\"requestedMonthlyIncome\":1}"));
        assertThat(plain.schedule().payCycle()).isNull();
        assertThat(plain.schedule().applyTo(MONTHLY)).isEqualTo(MONTHLY);   // 유형 전환 없음 = 현재 유형·일정

        for (String[] c : new String[][] {
                {"{\"requestedMonthlyIncome\":1,\"payCycle\":null}", "payCycle", "must not be null"},
                {"{\"requestedMonthlyIncome\":1,\"payCycle\":\"YEARLY\"}", "payCycle", "must be MONTHLY or BIWEEKLY"},
                {"{\"requestedMonthlyIncome\":1,\"payday\":29}", "payday", "must be an integer between 1 and 28"},
                {"{\"requestedMonthlyIncome\":1,\"workDays\":[1]}", "workDays", "invalid value"},
                {"{\"requestedMonthlyIncome\":1,\"expectedMonthlyIncome\":1}", "expectedMonthlyIncome", "unknown or not allowed field"},
                {"{\"requestedMonthlyIncome\":1,\"payAmount\":1}", "payAmount", "unknown or not allowed field"}}) {
            try {
                IncomeRequest.parse(JSON.readTree(c[0]));
                throw new AssertionError("expected 400 for " + c[0]);
            } catch (ApiException e) {
                assertThat(e.errors()).extracting(FieldErrorDetail::field).as(c[0]).containsExactly(c[1]);
                assertThat(e.errors()).extracting(FieldErrorDetail::reason).as(c[0]).containsExactly(c[2]);
            }
        }
    }
}
