package com.soloproject.backend.runway;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.InputErrorMessages;
import com.soloproject.backend.profile.domain.PayCycle;

import tools.jackson.databind.JsonNode;

/**
 * 런웨이 시뮬레이션 가정값 (API §5.3, SPEC §3.D "가정값 시뮬레이션 입력", P6-0 결정 ⑥·N9). 저장하지 않는다.
 * <p>요청 본문을 이 DTO 범위에서만 엄격하게 읽는다(전역 Jackson 설정은 그대로):
 * <ul>
 *   <li>허용 필드 5개 외의 필드는 값이 null이어도 400. 금지 필드(targetSavings·balanceAsOf·userId·버전)도 같다.</li>
 *   <li>생략과 명시적 null을 구분한다. currentBalance·payCycle·payAmount의 명시적 null은 400.</li>
 *   <li>금액은 JSON 정수(소수·문자열 불가) 0 ~ 999,999,999,999, payday는 정수 1~28, payAnchorDate는 ISO 날짜.</li>
 * </ul>
 * 형식 검증({@link #parse})은 분석을 부르기 전에 하고, 저장된 급여 주기에 따라 달라지는 조합 검증({@link #applyTo})은 프로필을 읽은
 * 뒤에 한다(주기를 생략하면 저장된 주기를 써야 하므로).
 *
 * @param paydayPresent    payday 필드가 요청에 있었는지 (값은 null일 수 있다)
 * @param anchorPresent    payAnchorDate 필드가 요청에 있었는지
 */
public record RunwayAssumptions(Long currentBalance, PayCycle payCycle, Long payAmount, boolean paydayPresent,
                                Integer payday, boolean anchorPresent, LocalDate payAnchorDate) {

    /** 가정값 없음 (GET /runway) */
    public static final RunwayAssumptions NONE = new RunwayAssumptions(null, null, null, false, null, false, null);

    static final Set<String> ALLOWED = Set.of("currentBalance", "payCycle", "payAmount", "payday", "payAnchorDate");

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
        PayCycle cycle = null;
        if (body.has("payCycle")) {
            JsonNode n = body.get("payCycle");
            if (n.isNull()) {
                errors.add(FieldErrorDetail.of("payCycle", "must not be null", InputErrorKind.REQUIRED,
                        InputErrorMessages.required(InputErrorMessages.label("payCycle"))));
            } else if (!n.isString() || !Set.of("MONTHLY", "BIWEEKLY").contains(n.asString())) {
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
        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }
        return new RunwayAssumptions(balance, cycle, pay, body.has("payday"), payday, body.has("payAnchorDate"), anchor);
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
     * 프로필 사본에 가정값을 덮어쓴 새 사본 (원본 불변). 급여 주기 조합 규칙(프로필과 같음, API §3·§5.3):
     * MONTHLY는 payday 필수·payAnchorDate 없음, BIWEEKLY는 반대. 주기를 바꾸면 새 주기에 필요한 필드를 요청에 보내야 하고 반대 주기의
     * 저장값은 버린다. 반대 주기 필드에 null이 아닌 값이면 400. balanceAsOf·version은 바꾸지 않는다.
     */
    public RunwayProfile applyTo(RunwayProfile p) {
        PayCycle cycle = payCycle != null ? payCycle : p.payCycle();
        boolean changed = cycle != p.payCycle();
        List<FieldErrorDetail> errors = new ArrayList<>();
        // default 없는 switch 식: 주기를 추가하면 컴파일 오류 (X10). 오류 순서는 필수 필드 → 비워야 할 필드
        ScheduleFields fields = switch (cycle) {
            case MONTHLY -> {
                Integer d = required("payday", paydayPresent, payday, changed, p.payday(), errors);
                if (anchorPresent && payAnchorDate != null) {
                    errors.add(FieldErrorDetail.of("payAnchorDate", "must be null when payCycle is MONTHLY",
                            InputErrorKind.UNSUPPORTED_VALUE,
                            InputErrorMessages.mustBeEmptyForCycle(InputErrorMessages.label("payAnchorDate"), "MONTHLY")));
                }
                yield new ScheduleFields(d, null);
            }
            case BIWEEKLY -> {
                LocalDate a = required("payAnchorDate", anchorPresent, payAnchorDate, changed, p.payAnchorDate(), errors);
                if (paydayPresent && payday != null) {
                    errors.add(FieldErrorDetail.of("payday", "must be null when payCycle is BIWEEKLY",
                            InputErrorKind.UNSUPPORTED_VALUE,
                            InputErrorMessages.mustBeEmptyForCycle(InputErrorMessages.label("payday"), "BIWEEKLY")));
                }
                yield new ScheduleFields(null, a);
            }
        };
        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }
        return new RunwayProfile(p.version(), currentBalance != null ? currentBalance : p.currentBalance(),
                p.balanceAsOf(), cycle, payAmount != null ? payAmount : p.payAmount(), fields.payday(),
                fields.payAnchorDate(), p.targetSavings());
    }

    /** 병합 뒤 주기에 맞는 지급일 필드 (다른 주기의 필드는 null) */
    private record ScheduleFields(Integer payday, LocalDate payAnchorDate) {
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
