package com.soloproject.backend.global.exception;

import com.soloproject.backend.account.profile.NicknamePolicy;
import com.soloproject.backend.account.profile.ValidNickname;
import com.soloproject.backend.auth.dto.LoginRequest;
import com.soloproject.backend.auth.dto.PasswordChangeRequest;
import com.soloproject.backend.auth.dto.PasswordResetConfirmRequest;
import com.soloproject.backend.auth.dto.SignupRequest;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.InputErrorMessages;
import com.soloproject.backend.global.money.InvalidAmountInputException;
import com.soloproject.backend.global.money.MoneyRounding;
import com.soloproject.backend.global.validation.Utf8MaxBytes;
import com.soloproject.backend.profile.dto.ProfileRequest;
import com.soloproject.backend.transaction.dto.CreateTransactionRequest;
import com.soloproject.backend.transaction.dto.ExpenseTypeRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import jakarta.validation.metadata.ConstraintDescriptor;
import java.lang.annotation.Annotation;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import tools.jackson.databind.JsonNode;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.exc.PropertyBindingException;

/**
 * 프레임워크 예외의 입력 오류를 유형·사용자용 설명이 있는 필드 오류로 바꾼다 (2026-12-03 P6-7d 개선 WU-A, 결정 D1).
 * <p>
 * 판정 근거는 <b>예외 타입과 제약 어노테이션·속성</b>뿐이다. 기존 {@code reason} 문자열을 해석하지 않고 그대로 둔다(D2).
 * 확인할 수 없으면 유형·설명 없이 둔다(분류 불가 → 기존 일반 문구). 사용자 입력 원문·Java 타입·Jackson 메시지는 쓰지 않는다.
 */
final class InputErrorClassifier {

    /** {@code @Pattern}이 열거값 목록인 필드만 (그 밖의 Pattern은 분류하지 않는다). 정규식과 일치하는지 단위 테스트가 대조한다 */
    static final Map<Class<?>, Map<String, List<String>>> PATTERN_VALUES = Map.of(
            ProfileRequest.class, Map.of("payCycle", List.of("MONTHLY", "BIWEEKLY", "WEEKLY", "DAILY", "NONE", "IRREGULAR")),
            CreateTransactionRequest.class, Map.of("txType", List.of("INCOME", "EXPENSE")),
            ExpenseTypeRequest.class, Map.of("expenseType", List.of("FIXED", "VARIABLE")));

    /** 금액이 아닌 정수 범위 필드: {최솟값, 최댓값, 단위} */
    private static final Map<String, Object[]> INT_RANGES = Map.of(
            "payday", new Object[] {1L, 28L, "일"},
            "limit", new Object[] {1L, 100L, "개"});

    private InputErrorClassifier() {
    }

    // ================================================================== Bean Validation (요청 본문 DTO, 쿼리·경로 파라미터)

    /**
     * @param owner     제약이 붙은 DTO·컨트롤러 클래스 (회원가입·로그인 비밀번호 정책, Pattern 표 구분용)
     * @param field     요청 필드·파라미터 이름
     * @param violation 제약 위반 (없으면 분류 불가)
     * @param reason    기존 기계 판독용 사유 (그대로 둔다)
     */
    static FieldErrorDetail fromViolation(Class<?> owner, String field, ConstraintViolation<?> violation, String reason) {
        if (violation == null) {
            return new FieldErrorDetail(field, reason);
        }
        ConstraintDescriptor<?> d = violation.getConstraintDescriptor();
        Class<? extends Annotation> type = d.getAnnotation().annotationType();
        Map<String, Object> attrs = d.getAttributes();
        String label = InputErrorMessages.label(field);
        boolean passwordField = "password".equals(field);

        if (type == ValidNickname.class) {
            // PY Y1: 사유 문자열을 해석하지 않고 같은 정책을 검사 대상 값에 다시 적용해 유형·문구를 정한다(값은 응답·로그에 쓰지 않는다)
            NicknamePolicy.Result result = NicknamePolicy.evaluate((JsonNode) violation.getInvalidValue());
            return result.valid() ? new FieldErrorDetail(field, reason) : result.error(field);
        }
        if (type == NotNull.class) {
            return FieldErrorDetail.of(field, reason, InputErrorKind.REQUIRED, InputErrorMessages.required(label));
        }
        if (type == NotBlank.class) {
            return FieldErrorDetail.of(field, reason, InputErrorKind.REQUIRED, InputErrorMessages.requiredNotBlank(label));
        }
        if (passwordField && owner == SignupRequest.class) {
            return signupPassword(field, type, attrs, reason);
        }
        if (passwordField && owner == LoginRequest.class) {
            // 1-B: 로그인에서는 비밀번호 허용 조건(길이·형식·바이트)을 안내하지 않는다. 현재 로그인 비밀번호에는 필수 검사만 있다.
            return new FieldErrorDetail(field, reason, InputErrorMessages.loginPasswordGeneric(), null);
        }
        if ((owner == PasswordChangeRequest.class || owner == PasswordResetConfirmRequest.class) && "newPassword".equals(field)) {
            return newPassword(field, type, attrs, reason);   // PX X3·X4: 회원가입 규칙, "새 비밀번호는 …" 문구
        }
        if (owner == PasswordChangeRequest.class && "currentPassword".equals(field)) {
            // PX X3: 현재 비밀번호는 로그인과 같다. 지금은 필수 검사만 있고, 그 밖의 제약이 생겨도 허용 조건을 안내하지 않는다.
            return new FieldErrorDetail(field, reason, InputErrorMessages.loginPasswordGeneric(), null);
        }
        if (type == Min.class || type == Max.class) {
            long bound = ((Number) attrs.get("value")).longValue();
            Long amountMin = InputErrorMessages.AMOUNT_MIN.get(field);
            if (amountMin != null) {
                return FieldErrorDetail.of(field, reason, InputErrorKind.RANGE,
                        InputErrorMessages.amountRange(label, amountMin));
            }
            Object[] r = INT_RANGES.get(field);
            String message = r != null ? InputErrorMessages.intRange(label, (Long) r[0], (Long) r[1], (String) r[2])
                    : type == Min.class ? InputErrorMessages.atLeast(label, bound) : InputErrorMessages.atMost(label, bound);
            return FieldErrorDetail.of(field, reason, InputErrorKind.RANGE, message);
        }
        if (type == Size.class) {
            int min = ((Number) attrs.get("min")).intValue();
            int max = ((Number) attrs.get("max")).intValue();
            int maxOrNone = max == Integer.MAX_VALUE ? -1 : max;
            Object value = violation.getInvalidValue();   // 타입 판별만 한다(값은 응답·로그에 쓰지 않는다)
            boolean items = value instanceof Collection<?> || value instanceof Map<?, ?> || (value != null && value.getClass().isArray());
            return FieldErrorDetail.of(field, reason, InputErrorKind.RANGE,
                    items ? InputErrorMessages.count(label, min, maxOrNone) : InputErrorMessages.length(label, min, maxOrNone));
        }
        if (type == Utf8MaxBytes.class) {
            int maxBytes = ((Number) attrs.get("value")).intValue();
            return FieldErrorDetail.of(field, reason, InputErrorKind.RANGE, InputErrorMessages.utf8Bytes(label, maxBytes));
        }
        if (type == Email.class) {
            return FieldErrorDetail.of(field, reason, InputErrorKind.FORMAT, InputErrorMessages.email());
        }
        if (type == Pattern.class) {
            List<String> values = PATTERN_VALUES.getOrDefault(owner, Map.of()).get(field);
            if (values != null) {
                // 급여 주기만 한국어 이름으로 안내한다 (F6). 다른 enum 필드의 문구는 그대로
                return FieldErrorDetail.of(field, reason, InputErrorKind.UNSUPPORTED_VALUE, "payCycle".equals(field)
                        ? InputErrorMessages.payCycleValues() : InputErrorMessages.allowedValues(label, values));
            }
        }
        return new FieldErrorDetail(field, reason);   // 분류 불가: 기존 형태
    }

    /**
     * 회원가입 비밀번호 (2026-12-03 WU-A 보완, 사용자 승인 정책: 8~20자, 공백 제외 출력 가능한 ASCII). 필수 누락은 위에서 처리한다.
     * 길이는 RANGE, 허용 문자({@code @Pattern})는 FORMAT(열거값 아님), 내부 바이트 안전장치는 내부 정보 없이 실제 허용 조건을 안내한다.
     */
    private static FieldErrorDetail signupPassword(String field, Class<? extends Annotation> type, Map<String, Object> attrs,
                                                   String reason) {
        if (type == Size.class) {
            int min = ((Number) attrs.get("min")).intValue();
            int max = ((Number) attrs.get("max")).intValue();
            String message = max != Integer.MAX_VALUE ? InputErrorMessages.signupPasswordMaxLength(max)
                    : InputErrorMessages.signupPasswordMinLength(min);
            return FieldErrorDetail.of(field, reason, InputErrorKind.RANGE, message);
        }
        if (type == Pattern.class) {
            return FieldErrorDetail.of(field, reason, InputErrorKind.FORMAT, InputErrorMessages.signupPasswordChars());
        }
        if (type == Utf8MaxBytes.class) {
            return FieldErrorDetail.of(field, reason, InputErrorKind.RANGE, InputErrorMessages.signupPasswordPolicy(
                    SignupRequest.PASSWORD_MIN_LENGTH, SignupRequest.PASSWORD_MAX_LENGTH));
        }
        return new FieldErrorDetail(field, reason);   // 그 밖의 제약은 분류하지 않는다
    }

    /**
     * 비밀번호 변경의 새 비밀번호 (PX X3, 2026-12-10 사용자 확정): 회원가입 비밀번호와 같은 유형 판정이고 문구만 "새 비밀번호는 …"이다.
     * 필수 누락은 위의 공통 처리("새 비밀번호를 입력해 주세요.")를 쓴다.
     */
    private static FieldErrorDetail newPassword(String field, Class<? extends Annotation> type, Map<String, Object> attrs,
                                                String reason) {
        if (type == Size.class) {
            int min = ((Number) attrs.get("min")).intValue();
            int max = ((Number) attrs.get("max")).intValue();
            String message = max != Integer.MAX_VALUE ? InputErrorMessages.newPasswordMaxLength(max)
                    : InputErrorMessages.newPasswordMinLength(min);
            return FieldErrorDetail.of(field, reason, InputErrorKind.RANGE, message);
        }
        if (type == Pattern.class) {
            return FieldErrorDetail.of(field, reason, InputErrorKind.FORMAT, InputErrorMessages.newPasswordChars());
        }
        if (type == Utf8MaxBytes.class) {
            return FieldErrorDetail.of(field, reason, InputErrorKind.RANGE, InputErrorMessages.newPasswordPolicy(
                    SignupRequest.PASSWORD_MIN_LENGTH, SignupRequest.PASSWORD_MAX_LENGTH));
        }
        return new FieldErrorDetail(field, reason);   // 그 밖의 제약은 분류하지 않는다
    }

    // ================================================================== 요청 본문 역직렬화

    /** 요청 본문을 읽지 못한 원인에서 분류할 수 있는 필드 오류. 실제 JSON 문법 오류·경로 없는 오류는 {@code null} */
    static FieldErrorDetail fromUnreadable(Throwable cause) {
        for (Throwable t = cause; t != null; t = t.getCause()) {
            if (t instanceof InvalidAmountInputException a) {
                String field = path(a);
                Long min = field == null ? null : InputErrorMessages.AMOUNT_MIN.get(field);
                if (min == null) {
                    return null;
                }
                // 기존 JsonNode 파서와 같은 기계 판독용 사유 (D2: 새 문자열을 만들지 않는다)
                String reason = "must be an integer between " + min + " and " + MoneyRounding.MAX_INPUT_AMOUNT;
                String label = InputErrorMessages.label(field);
                return a.kind() == InputErrorKind.RANGE
                        ? FieldErrorDetail.of(field, reason, InputErrorKind.RANGE, InputErrorMessages.amountRange(label, min))
                        : FieldErrorDetail.of(field, reason, InputErrorKind.FORMAT, InputErrorMessages.amountFormat(label));
            }
            if (t instanceof PropertyBindingException p) {
                String field = p.getPropertyName();
                return field == null ? null : FieldErrorDetail.of(field, "unknown or not allowed field",
                        InputErrorKind.UNSUPPORTED_FIELD, InputErrorMessages.unsupportedField());
            }
            if (t instanceof MismatchedInputException m) {
                String field = path(m);
                if (field == null) {
                    return null;
                }
                String label = InputErrorMessages.label(field);
                return m.getTargetType() == LocalDate.class
                        ? FieldErrorDetail.of(field, "must be a date (YYYY-MM-DD)", InputErrorKind.FORMAT,
                                InputErrorMessages.date(label))
                        : FieldErrorDetail.of(field, "invalid value", InputErrorKind.FORMAT, InputErrorMessages.typeFormat(label));
            }
        }
        return null;
    }

    /** Jackson 경로의 속성 이름 (중첩이면 점으로 잇는다). 속성이 없으면 {@code null} */
    private static String path(JacksonException e) {
        StringJoiner j = new StringJoiner(".");
        for (JacksonException.Reference r : e.getPath()) {
            if (r.getPropertyName() != null) {
                j.add(r.getPropertyName());
            }
        }
        String s = j.toString();
        return s.isEmpty() ? null : s;
    }

    // ================================================================== 파라미터 타입 불일치·누락

    static FieldErrorDetail typeMismatch(String name, Class<?> requiredType) {
        String label = InputErrorMessages.label(name);
        String message;
        if (requiredType == LocalDate.class) {
            message = InputErrorMessages.date(label);
        } else if (requiredType == Boolean.class || requiredType == boolean.class) {
            message = InputErrorMessages.booleanValue(label);
        } else if (requiredType == Integer.class || requiredType == int.class || requiredType == Long.class
                || requiredType == long.class) {
            message = InputErrorMessages.integerFormat(label);
        } else {
            message = InputErrorMessages.typeFormat(label);
        }
        return FieldErrorDetail.of(name, "invalid value", InputErrorKind.FORMAT, message);
    }

    static FieldErrorDetail missingParameter(String name) {
        return FieldErrorDetail.of(name, "required parameter is missing", InputErrorKind.REQUIRED,
                InputErrorMessages.required(InputErrorMessages.label(name)));
    }
}
