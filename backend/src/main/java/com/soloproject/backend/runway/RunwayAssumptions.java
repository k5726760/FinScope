package com.soloproject.backend.runway;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.InputErrorMessages;
import com.soloproject.backend.profile.ProfileService;
import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.profile.domain.WorkDays;

import tools.jackson.databind.JsonNode;

/**
 * 런웨이 시뮬레이션 가정값 (API §5.3, SPEC §3.D "가정값 시뮬레이션 입력", P6-0 결정 ⑥·N9). 저장하지 않는다.
 * <p>요청 본문을 이 DTO 범위에서만 엄격하게 읽는다(전역 Jackson 설정은 그대로):
 * <ul>
 *   <li>허용 필드 7개(PX X11에서 workDays, X12에서 expectedMonthlyIncome 추가) 외의 필드는 값이 null이어도 400. 금지 필드(targetSavings·balanceAsOf·userId·버전)도 같다.</li>
 *   <li>생략과 명시적 null을 구분한다. currentBalance·payCycle·payAmount의 명시적 null은 400.</li>
 *   <li>금액은 JSON 정수(소수·문자열 불가) 0 ~ 999,999,999,999, payday는 정수 1~28, payAnchorDate는 ISO 날짜, workDays는 JSON
 *       문자열 배열(배열이 아니거나 문자열이 아닌 요소는 형식 오류, 값 규칙은 주기를 정한 뒤 {@link #applyTo}에서 본다).</li>
 * </ul>
 * 형식 검증({@link #parse})은 분석을 부르기 전에 하고, 저장된 급여 주기에 따라 달라지는 조합 검증({@link #applyTo})은 프로필을 읽은
 * 뒤에 한다(주기를 생략하면 저장된 주기를 써야 하므로).
 *
 * @param paydayPresent    payday 필드가 요청에 있었는지 (값은 null일 수 있다)
 * @param anchorPresent    payAnchorDate 필드가 요청에 있었는지
 * @param workDaysPresent  workDays 필드가 요청에 있었는지 (PX X11)
 * @param workDays         요청의 요일 코드 그대로 (검증 전, 값이 null일 수 있다)
 * @param expectedPresent  expectedMonthlyIncome 필드가 요청에 있었는지 (PX X12, 값은 null일 수 있다: 명시적 null = 예상 소득 입력 안 함)
 * @param expectedMonthlyIncome 예상 월 소득 가정값 (IRREGULAR만, PX X12 V6)
 */
public record RunwayAssumptions(Long currentBalance, PayCycle payCycle, Long payAmount, boolean paydayPresent,
                                Integer payday, boolean anchorPresent, LocalDate payAnchorDate, boolean workDaysPresent,
                                List<String> workDays, boolean expectedPresent, Long expectedMonthlyIncome) {

    /** 가정값 없음 (GET /runway) */
    public static final RunwayAssumptions NONE = new RunwayAssumptions(null, null, null, false, null, false, null);

    static final Set<String> ALLOWED = Set.of("currentBalance", "payCycle", "payAmount", "payday", "payAnchorDate", "workDays",
            "expectedMonthlyIncome");

    private static final String EXPECTED = "expectedMonthlyIncome";
    private static final String AMOUNT_REASON = "must be an integer between 0 and 999999999999";

    /** 지원하는 급여 주기 값 (PX X11: 다섯 유형, X12: 여섯 유형) */
    private static final Set<String> CYCLE_VALUES = Set.copyOf(Arrays.stream(PayCycle.values()).map(Enum::name).toList());

    public RunwayAssumptions {
        workDays = workDays == null ? null : List.copyOf(workDays);
    }

    /** 근무 요일 가정값이 없는 형태 (X10까지의 생성자, 호환 유지) */
    public RunwayAssumptions(Long currentBalance, PayCycle payCycle, Long payAmount, boolean paydayPresent, Integer payday,
                             boolean anchorPresent, LocalDate payAnchorDate) {
        this(currentBalance, payCycle, payAmount, paydayPresent, payday, anchorPresent, payAnchorDate, false, null);
    }

    /** 예상 월 소득 가정값이 없는 형태 (X11까지의 생성자, 호환 유지) */
    public RunwayAssumptions(Long currentBalance, PayCycle payCycle, Long payAmount, boolean paydayPresent, Integer payday,
                             boolean anchorPresent, LocalDate payAnchorDate, boolean workDaysPresent, List<String> workDays) {
        this(currentBalance, payCycle, payAmount, paydayPresent, payday, anchorPresent, payAnchorDate, workDaysPresent,
                workDays, false, null);
    }

    /** 요청 본문 형식 검증. 오류는 모아서 400 INVALID_REQUEST */
    public static RunwayAssumptions parse(JsonNode body) {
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
        Long balance = amount(body, "currentBalance", errors);
        Long pay = amount(body, "payAmount", errors);
        RunwayAssumptions schedule = scheduleFields(body, errors);
        Long expected = null;
        if (body.has(EXPECTED) && !body.get(EXPECTED).isNull()) {   // 명시적 null은 "예상 소득 입력 안 함" (V6)
            FieldErrorDetail e = InputErrorMessages.amountError(EXPECTED, body.get(EXPECTED), 0, AMOUNT_REASON);
            if (e != null) {
                errors.add(e);
            } else {
                expected = body.get(EXPECTED).longValue();
            }
        }
        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }
        return new RunwayAssumptions(balance, schedule.payCycle(), pay, schedule.paydayPresent(), schedule.payday(),
                schedule.anchorPresent(), schedule.payAnchorDate(), schedule.workDaysPresent(), schedule.workDays(),
                body.has(EXPECTED), expected);
    }

    /**
     * 지급 일정 가정값(payCycle·payday·payAnchorDate·workDays)의 형식 검증 (PX X12 V3: 소득 시뮬레이션과 같은 규칙을 쓴다). 오류는
     * {@code errors}에 더하고, 결과는 일정 필드만 있는 가정값이다(잔액·회당 금액·예상 소득 없음). 오류가 있으면 결과를 쓰지 않는다.
     */
    public static RunwayAssumptions scheduleFields(JsonNode body, List<FieldErrorDetail> errors) {
        PayCycle cycle = null;
        if (body.has("payCycle")) {
            JsonNode n = body.get("payCycle");
            if (n.isNull()) {
                errors.add(FieldErrorDetail.of("payCycle", "must not be null", InputErrorKind.REQUIRED,
                        InputErrorMessages.required(InputErrorMessages.label("payCycle"))));
            } else if (!n.isString() || !CYCLE_VALUES.contains(n.asString())) {
                errors.add(FieldErrorDetail.of("payCycle", "must be MONTHLY or BIWEEKLY",
                        n.isString() ? InputErrorKind.UNSUPPORTED_VALUE : InputErrorKind.FORMAT,
                        InputErrorMessages.payCycleValues()));   // F6: 한국어 이름으로 안내
            } else {
                cycle = PayCycle.valueOf(n.asString());
            }
        }
        Integer payday = null;
        if (body.has("payday") && !body.get("payday").isNull()) {
            JsonNode n = body.get("payday");
            if (!n.isIntegralNumber() || !n.canConvertToInt() || n.intValue() < 1 || n.intValue() > 28) {
                // 판정 집합은 그대로, 유형만 나눈다: 정수 토큰이 아니면 형식, 정수지만 범위 밖이면 범위
                errors.add(FieldErrorDetail.of("payday", "must be an integer between 1 and 28",
                        n.isIntegralNumber() ? InputErrorKind.RANGE : InputErrorKind.FORMAT,
                        n.isIntegralNumber() ? InputErrorMessages.intRange(InputErrorMessages.label("payday"), 1, 28, "일")
                                : InputErrorMessages.integerFormat(InputErrorMessages.label("payday"))));
            } else {
                payday = n.intValue();
            }
        }
        LocalDate anchor = null;
        if (body.has("payAnchorDate") && !body.get("payAnchorDate").isNull()) {
            JsonNode n = body.get("payAnchorDate");
            try {
                if (!n.isString()) {
                    throw new DateTimeParseException("not a string", "", 0);
                }
                anchor = LocalDate.parse(n.asString());
            } catch (DateTimeParseException e) {
                errors.add(FieldErrorDetail.of("payAnchorDate", "must be an ISO date (yyyy-MM-dd)", InputErrorKind.FORMAT,
                        InputErrorMessages.date(InputErrorMessages.label("payAnchorDate"))));
            }
        }
        List<String> workDays = null;
        if (body.has("workDays") && !body.get("workDays").isNull()) {
            workDays = workDayCodes(body.get("workDays"));
            if (workDays == null) {
                errors.add(FieldErrorDetail.of("workDays", "invalid value", InputErrorKind.FORMAT,
                        InputErrorMessages.typeFormat(InputErrorMessages.label("workDays"))));
            }
        }
        return new RunwayAssumptions(null, cycle, null, body.has("payday"), payday, body.has("payAnchorDate"), anchor,
                body.has("workDays"), workDays);
    }

    /** JSON 배열이고 모든 요소가 JSON 문자열이면 그 문자열 목록, 아니면 null (숫자·null 요소를 문자열로 바꾸지 않는다) */
    private static List<String> workDayCodes(JsonNode n) {
        if (!n.isArray()) {
            return null;
        }
        List<String> codes = new ArrayList<>(n.size());
        for (JsonNode e : n) {
            if (!e.isString()) {
                return null;
            }
            codes.add(e.asString());
        }
        return codes;
    }

    private static Long amount(JsonNode body, String field, List<FieldErrorDetail> errors) {
        if (!body.has(field)) {
            return null;
        }
        JsonNode n = body.get(field);
        if (n.isNull()) {
            errors.add(FieldErrorDetail.of(field, "must not be null", InputErrorKind.REQUIRED,
                    InputErrorMessages.required(InputErrorMessages.label(field))));
            return null;
        }
        // 판정 집합은 기존과 같다(정수 토큰, Long 범위 안, 0 ~ 최댓값). 유형만 형식·범위로 나눈다
        FieldErrorDetail amountError = InputErrorMessages.amountError(field, n, 0, "must be an integer between 0 and 999999999999");
        if (amountError != null) {
            errors.add(amountError);
            return null;
        }
        return n.longValue();
    }

    /**
     * 프로필 사본에 가정값을 덮어쓴 새 사본 (원본 불변). 급여 주기 조합 규칙(프로필과 같음, API §3·§5.3·§9.5):
     * MONTHLY는 payday, BIWEEKLY·WEEKLY는 payAnchorDate, DAILY는 workDays가 필수이고 NONE은 지급 일정 필드가 없다. 주기를 바꾸면 새
     * 주기에 필요한 필드를 요청에 보내야 하고 다른 주기의 저장값은 버린다. 그 주기에서 쓰지 않는 필드에 null이 아닌 값이면 400.
     * NONE으로 바꾸면 저장된 회당 금액을 물려받지 않고 0이며, 0이 아닌 payAmount를 보내면 400이다(PX X11 U4). IRREGULAR도 같다(X12).
     * 예상 월 소득(X12 V6): IRREGULAR를 유지하면서 생략하면 저장값을 물려받고, 명시적 null은 "입력 안 함", 0은 0원이다. 다른 유형에서
     * IRREGULAR로 바꾸면 보낸 값만 쓰고(생략이면 null), IRREGULAR가 아닌 대상 유형에서는 물려받지 않으며 null이 아닌 값을 보내면 400이다.
     * 오류 순서: 필수 필드(DAILY는 근무 요일 값 포함) → 비워야 할 필드(payday → payAnchorDate → workDays → expectedMonthlyIncome)
     * → NONE·IRREGULAR의 payAmount. balanceAsOf·version은 바꾸지 않는다.
     */
    public RunwayProfile applyTo(RunwayProfile p) {
        PayCycle cycle = payCycle != null ? payCycle : p.payCycle();
        boolean changed = cycle != p.payCycle();
        List<FieldErrorDetail> errors = new ArrayList<>();
        // default 없는 switch 식: 주기를 추가하면 컴파일 오류 (X10)
        ScheduleFields fields = switch (cycle) {
            case MONTHLY -> {
                Integer d = required("payday", paydayPresent, payday, changed, p.payday(), errors);
                forbidden(cycle, "payAnchorDate", anchorPresent && payAnchorDate != null, errors);
                forbidden(cycle, "workDays", workDaysPresent && workDays != null, errors);
                forbiddenExpected(cycle, errors);
                yield new ScheduleFields(d, null, null);
            }
            case BIWEEKLY, WEEKLY -> {
                LocalDate a = required("payAnchorDate", anchorPresent, payAnchorDate, changed, p.payAnchorDate(), errors);
                forbidden(cycle, "payday", paydayPresent && payday != null, errors);
                forbidden(cycle, "workDays", workDaysPresent && workDays != null, errors);
                forbiddenExpected(cycle, errors);
                yield new ScheduleFields(null, a, null);
            }
            case DAILY -> {
                WorkDays w = requiredWorkDays(changed, p.workDays(), errors);
                forbidden(cycle, "payday", paydayPresent && payday != null, errors);
                forbidden(cycle, "payAnchorDate", anchorPresent && payAnchorDate != null, errors);
                forbiddenExpected(cycle, errors);
                yield new ScheduleFields(null, null, w);
            }
            case NONE -> {
                forbidden(cycle, "payday", paydayPresent && payday != null, errors);
                forbidden(cycle, "payAnchorDate", anchorPresent && payAnchorDate != null, errors);
                forbidden(cycle, "workDays", workDaysPresent && workDays != null, errors);
                forbiddenExpected(cycle, errors);
                yield new ScheduleFields(null, null, null);
            }
            case IRREGULAR -> {
                forbidden(cycle, "payday", paydayPresent && payday != null, errors);
                forbidden(cycle, "payAnchorDate", anchorPresent && payAnchorDate != null, errors);
                forbidden(cycle, "workDays", workDaysPresent && workDays != null, errors);
                yield new ScheduleFields(null, null, null);
            }
        };
        long pay;
        if (cycle == PayCycle.NONE || cycle == PayCycle.IRREGULAR) {
            if (payAmount != null && payAmount != 0) {
                errors.add(FieldErrorDetail.of("payAmount", "must be 0 when payCycle is " + cycle.name(),
                        InputErrorKind.UNSUPPORTED_VALUE,
                        InputErrorMessages.mustBeZeroForCycle(InputErrorMessages.label("payAmount"), cycle.name())));
            }
            pay = 0;   // 저장된 회당 금액을 물려받지 않는다 (U4, X12)
        } else {
            pay = payAmount != null ? payAmount : p.payAmount();
        }
        Long expected;
        if (cycle == PayCycle.IRREGULAR) {
            // V6: 보냈으면 그 값(명시적 null 포함), 생략하고 IRREGULAR 유지면 저장값, 다른 유형에서 바꾸면 null(임의로 만들지 않는다)
            expected = expectedPresent ? expectedMonthlyIncome : (changed ? null : p.expectedMonthlyIncome());
        } else {
            expected = null;   // IRREGULAR가 아닌 유형은 예상 소득이 없다 (값을 보냈으면 위에서 400)
        }
        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }
        return new RunwayProfile(p.version(), currentBalance != null ? currentBalance : p.currentBalance(),
                p.balanceAsOf(), cycle, pay, fields.payday(), fields.payAnchorDate(), p.targetSavings(), fields.workDays(),
                expected);
    }

    /** IRREGULAR가 아닌 유형에 예상 월 소득 값 → 지원하지 않는 값 오류 (비워야 할 필드의 마지막, X12) */
    private void forbiddenExpected(PayCycle cycle, List<FieldErrorDetail> errors) {
        forbidden(cycle, EXPECTED, expectedPresent && expectedMonthlyIncome != null, errors);
    }

    /** 병합 뒤 주기에 맞는 지급 일정 필드 (다른 주기의 필드는 null) */
    private record ScheduleFields(Integer payday, LocalDate payAnchorDate, WorkDays workDays) {
    }

    /** 이 주기에서 쓰지 않는 필드에 null이 아닌 값 → 지원하지 않는 값 오류 */
    private static void forbidden(PayCycle cycle, String field, boolean present, List<FieldErrorDetail> errors) {
        if (present) {
            errors.add(FieldErrorDetail.of(field, "must be null when payCycle is " + cycle.name(),
                    InputErrorKind.UNSUPPORTED_VALUE,
                    InputErrorMessages.mustBeEmptyForCycle(InputErrorMessages.label(field), cycle.name())));
        }
    }

    /** DAILY의 근무 요일: 필수 규칙은 {@link #required}와 같고, 보낸 값이 요일 규칙에 맞지 않으면 지원하지 않는 값 오류 */
    private WorkDays requiredWorkDays(boolean cycleChanged, WorkDays stored, List<FieldErrorDetail> errors) {
        List<String> codes = required("workDays", workDaysPresent, workDays, cycleChanged,
                stored == null ? null : stored.codes(), errors);
        if (codes == null) {
            return null;
        }
        if (!WorkDays.isValidCodes(codes)) {
            errors.add(FieldErrorDetail.of("workDays", ProfileService.WORK_DAYS_REASON, InputErrorKind.UNSUPPORTED_VALUE,
                    InputErrorMessages.workDaysValues()));
            return null;
        }
        return WorkDays.fromCodes(codes);
    }

    private static <T> T required(String field, boolean present, T value, boolean cycleChanged, T stored,
                                  List<FieldErrorDetail> errors) {
        if (present) {
            if (value == null) {
                errors.add(FieldErrorDetail.of(field, "must not be null for this payCycle", InputErrorKind.REQUIRED,
                        InputErrorMessages.required(InputErrorMessages.label(field))));
            }
            return value;
        }
        if (cycleChanged || stored == null) {
            errors.add(FieldErrorDetail.of(field, "is required when payCycle changes", InputErrorKind.REQUIRED,
                    InputErrorMessages.requiredWhenCycleChanges(InputErrorMessages.label(field))));
            return null;
        }
        return stored;
    }
}
