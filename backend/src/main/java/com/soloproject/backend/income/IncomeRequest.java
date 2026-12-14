package com.soloproject.backend.income;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.InputErrorMessages;
import com.soloproject.backend.runway.RunwayAssumptions;
import com.soloproject.backend.runway.RunwayProfile;

import tools.jackson.databind.JsonNode;

/**
 * 소득 시뮬레이션 요청 (API §5.4, SPEC §3.E, 2026-12-03 P6-7d 개선 WU-C). 런웨이 시뮬레이션({@code RunwayAssumptions})과 같은 방식으로
 * 이 요청 범위에서만 엄격하게 읽는다(전역 Jackson 설정 그대로). 형식 검증은 분석을 부르기 전에 하며, 오류 유형·한국어 설명은 WU-A 규칙을 쓴다.
 * <ul>
 *   <li>허용 필드: {@code requestedMonthlyIncome}(필수), {@code targetSavings}(선택). 그 밖의 필드는 값이 null이어도 400.</li>
 *   <li>{@code requestedMonthlyIncome}: JSON 정수 0 ~ 999,999,999,999. 생략·null → 필수 오류, 음수·상한 초과·Long 밖 → 범위 오류,
 *       소수·지수·문자열·불리언·배열·객체 → 형식 오류. 0원(소득 중단)과 현재 이하 금액(유지·감소)도 정상 입력이다.</li>
 *   <li>{@code targetSavings}: 생략 = 프로필 값, 명시적 null = 0, 그 밖은 JSON 정수 0 ~ 999,999,999,999 (이전 급여 시뮬레이션과 같음).</li>
 *   <li>PX X12 유형 전환(R24, V3): 선택 필드 {@code payCycle}·{@code payday}·{@code payAnchorDate}·{@code workDays}. 형식 검증은 런웨이
 *       가정 시뮬레이션과 같은 {@link RunwayAssumptions#scheduleFields}이고, 저장된 프로필과의 병합(필수·금지·상속)도 같은
 *       {@link RunwayAssumptions#applyTo}를 쓴다. 회당 금액·잔액·예상 월 소득 필드는 받지 않는다(회당 금액은 대상 유형의 역환산).</li>
 * </ul>
 *
 * @param targetSavingsPresent targetSavings 필드가 요청에 있었는지 (값은 null일 수 있다)
 * @param schedule             지급 유형·일정 가정값 (일정 필드만, 없으면 {@link RunwayAssumptions#NONE})
 */
public record IncomeRequest(long requestedMonthlyIncome, boolean targetSavingsPresent, Long targetSavings,
                            RunwayAssumptions schedule) {

    static final String INCOME = "requestedMonthlyIncome";
    static final String SAVINGS = "targetSavings";
    static final Set<String> ALLOWED = Set.of(INCOME, SAVINGS, "payCycle", "payday", "payAnchorDate", "workDays");

    public IncomeRequest {
        Objects.requireNonNull(schedule, "schedule");
    }

    /** 유형 전환이 없는 요청 (X11까지의 형태) */
    public IncomeRequest(long requestedMonthlyIncome, boolean targetSavingsPresent, Long targetSavings) {
        this(requestedMonthlyIncome, targetSavingsPresent, targetSavings, RunwayAssumptions.NONE);
    }
    private static final String AMOUNT_REASON = "must be an integer between 0 and 999999999999";

    public static IncomeRequest parse(JsonNode body) {
        if (body == null || body.isMissingNode() || body.isNull() || !body.isObject()) {
            throw ApiException.invalid(FieldErrorDetail.of("body", "must be a JSON object", InputErrorKind.FORMAT,
                    InputErrorMessages.jsonObject()));
        }
        List<FieldErrorDetail> errors = new ArrayList<>();
        for (String name : body.propertyNames()) {
            if (!ALLOWED.contains(name)) {
                errors.add(FieldErrorDetail.of(name, "unknown or not allowed field", InputErrorKind.UNSUPPORTED_FIELD,
                        InputErrorMessages.unsupportedField()));
            }
        }
        Long income = null;
        JsonNode n = body.get(INCOME);
        if (n == null || n.isNull()) {
            errors.add(FieldErrorDetail.of(INCOME, "must not be null", InputErrorKind.REQUIRED,
                    InputErrorMessages.required(InputErrorMessages.label(INCOME))));
        } else {
            FieldErrorDetail e = InputErrorMessages.amountError(INCOME, n, 0, AMOUNT_REASON);
            if (e != null) {
                errors.add(e);
            } else {
                income = n.longValue();
            }
        }
        Long savings = null;
        JsonNode s = body.get(SAVINGS);
        if (s != null && !s.isNull()) {
            FieldErrorDetail e = InputErrorMessages.amountError(SAVINGS, s, 0, AMOUNT_REASON);
            if (e != null) {
                errors.add(e);
            } else {
                savings = s.longValue();
            }
        }
        RunwayAssumptions schedule = RunwayAssumptions.scheduleFields(body, errors);
        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }
        return new IncomeRequest(income, body.has(SAVINGS), savings, schedule);
    }

    /** 실제로 적용할 목표 저축액: 생략 = 프로필 값, 명시적 null = 0, 값 = 그 값 (프로필에 저장하지 않는다) */
    public long appliedTargetSavings(RunwayProfile profile) {
        if (!targetSavingsPresent) {
            return profile.targetSavings();
        }
        return targetSavings == null ? 0 : targetSavings;
    }
}
