package com.soloproject.backend.global.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.soloproject.backend.auth.dto.LoginRequest;
import com.soloproject.backend.auth.dto.SignupRequest;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.InputErrorMessages;
import com.soloproject.backend.global.money.JsonIntegerAmountDeserializer;
import com.soloproject.backend.global.money.MoneyRounding;
import com.soloproject.backend.profile.dto.ProfileRequest;
import com.soloproject.backend.transaction.dto.CreateTransactionRequest;
import com.soloproject.backend.transaction.dto.ExpenseTypeRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import java.lang.reflect.Field;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.json.JsonMapper;

/**
 * WU-A 입력 오류 분류 (2026-12-03 P6-7d 개선). Spring 컨텍스트·DB 없이 실제 Bean Validation 위반과 실제 Jackson 역직렬화 실패로 확인한다.
 * <ul>
 *   <li>유형은 제약 종류·속성과 예외 타입으로만 정한다. 기존 reason(어노테이션 문구)은 그대로 둔다.</li>
 *   <li>회원가입 비밀번호는 실제 제약(8자 이상, UTF-8 72바이트 이하, 형식 제한 없음)을 안내하고, 로그인 비밀번호는 허용 조건을 안내하지 않는다.</li>
 *   <li>사용자 입력 원문을 사용자용 설명에 넣지 않는다.</li>
 * </ul>
 */
class InputErrorClassifierTest {

    private static final ValidatorFactory FACTORY = Validation.buildDefaultValidatorFactory();
    private static final Validator VALIDATOR = FACTORY.getValidator();
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final LocalDate D = LocalDate.of(2019, 10, 1);

    @AfterAll
    static void close() {
        FACTORY.close();
    }

    private static <T> List<FieldErrorDetail> classify(T dto) {
        Set<ConstraintViolation<T>> vs = VALIDATOR.validate(dto);
        return vs.stream().map(v -> InputErrorClassifier.fromViolation(dto.getClass(),
                v.getPropertyPath().toString(), v, v.getMessage())).toList();
    }

    private static <T> FieldErrorDetail only(T dto, String field) {
        List<FieldErrorDetail> errors = classify(dto).stream().filter(e -> e.field().equals(field)).toList();
        assertThat(errors).as(field).hasSize(1);
        return errors.getFirst();
    }

    private static ProfileRequest profile(Long balance, String cycle, Long pay, Integer payday, Long savings) {
        return new ProfileRequest(balance, D, cycle, pay, payday, null, savings);
    }

    // ================================================================== 금액·정수 범위·열거값 (Bean Validation)

    @Test
    void amountRangeViolationsKeepReasonAndExplainTheRealFieldRangeWithWonUnits() {
        FieldErrorDetail over = only(profile(1L, "MONTHLY", 1_000_000_000_000L, 25, 0L), "payAmount");
        assertThat(over.kind()).isEqualTo(InputErrorKind.RANGE);
        assertThat(over.reason()).isEqualTo("must be less than or equal to 999999999999");
        assertThat(over.message()).isEqualTo("회당 급여 금액은 0원 이상 999,999,999,999원 이하로 입력해 주세요.");

        FieldErrorDetail under = only(profile(-1L, "MONTHLY", 1L, 25, 0L), "currentBalance");
        assertThat(under.kind()).isEqualTo(InputErrorKind.RANGE);
        assertThat(under.reason()).isEqualTo("must be greater than or equal to 0");
        assertThat(under.message()).isEqualTo("현재 잔액은 0원 이상 999,999,999,999원 이하로 입력해 주세요.");

        FieldErrorDetail savings = only(profile(1L, "MONTHLY", 1L, 25, 1_000_000_000_000L), "targetSavings");
        assertThat(savings.message()).isEqualTo("목표 저축액은 0원 이상 999,999,999,999원 이하로 입력해 주세요.");

        FieldErrorDetail tx = only(new CreateTransactionRequest(D, "시장", 0L, "EXPENSE", "Groceries", null), "amount");
        assertThat(tx.kind()).isEqualTo(InputErrorKind.RANGE);
        assertThat(tx.reason()).isEqualTo("must be greater than or equal to 1");
        assertThat(tx.message()).isEqualTo("거래 금액은 1원 이상 999,999,999,999원 이하로 입력해 주세요.");
    }

    @Test
    void amountBoundariesAreStillAccepted() {
        assertThat(classify(profile(0L, "MONTHLY", MoneyRounding.MAX_INPUT_AMOUNT, 25, 0L))).isEmpty();
        assertThat(classify(new CreateTransactionRequest(D, "시장", 1L, "EXPENSE", "Groceries", null))).isEmpty();
        assertThat(classify(new CreateTransactionRequest(D, "시장", MoneyRounding.MAX_INPUT_AMOUNT, "EXPENSE",
                "Groceries", null))).isEmpty();
    }

    @Test
    void nonAmountIntegerRangeUsesItsOwnUnitNotWon() {
        FieldErrorDetail payday = only(profile(1L, "MONTHLY", 1L, 29, 0L), "payday");
        assertThat(payday.kind()).isEqualTo(InputErrorKind.RANGE);
        assertThat(payday.reason()).isEqualTo("must be between 1 and 28");
        assertThat(payday.message()).isEqualTo("급여일은 1일 이상 28일 이하로 입력해 주세요.").doesNotContain("원");
    }

    @Test
    void enumerationPatternsAreUnsupportedValuesListingTheAllowedValues() {
        FieldErrorDetail cycle = only(profile(1L, "YEARLY", 1L, 25, 0L), "payCycle");
        assertThat(cycle.kind()).isEqualTo(InputErrorKind.UNSUPPORTED_VALUE);
        assertThat(cycle.reason()).isEqualTo("must be MONTHLY or BIWEEKLY");
        assertThat(cycle.message()).isEqualTo("급여 주기는 매월 지급, 2주마다 지급, 매주 지급, 근무일마다 지급, 정기 소득 없음, 비정기 소득 중 하나를 선택해 주세요.");

        FieldErrorDetail txType = only(new CreateTransactionRequest(D, "시장", 1L, "TRANSFER", "Groceries", null), "txType");
        assertThat(txType.message()).isEqualTo("거래 유형은 INCOME, EXPENSE 중 하나로 입력해 주세요.");

        FieldErrorDetail expense = only(new ExpenseTypeRequest("UNCLASSIFIED", null), "expenseType");
        assertThat(expense.kind()).isEqualTo(InputErrorKind.UNSUPPORTED_VALUE);
        assertThat(expense.message()).isEqualTo("지출 유형은 FIXED, VARIABLE 중 하나로 입력해 주세요.");
    }

    /** Pattern 표는 실제 정규식과 같아야 한다. 표에 없는 Pattern은 열거값으로 분류하지 않는다 */
    @Test
    void patternTableMatchesTheRealRegexpsAndOtherPatternsStayUnclassified() throws Exception {
        for (Map.Entry<Class<?>, Map<String, List<String>>> e : InputErrorClassifier.PATTERN_VALUES.entrySet()) {
            for (Map.Entry<String, List<String>> f : e.getValue().entrySet()) {
                Pattern p = e.getKey().getDeclaredField(f.getKey()).getAnnotation(Pattern.class);
                assertThat(p).as(e.getKey().getSimpleName() + "." + f.getKey()).isNotNull();
                assertThat(p.regexp()).isEqualTo(String.join("|", f.getValue()));
            }
        }
        // 같은 Pattern 위반이라도 표에 없는 소유 클래스면 분류하지 않는다 (임의 분류 금지)
        ConstraintViolation<ProfileRequest> v = VALIDATOR.validate(profile(1L, "YEARLY", 1L, 25, 0L)).iterator().next();
        FieldErrorDetail unknownOwner = InputErrorClassifier.fromViolation(Object.class, "payCycle", v, v.getMessage());
        assertThat(unknownOwner.kind()).isNull();
        assertThat(unknownOwner.message()).isNull();
        assertThat(unknownOwner.reason()).isEqualTo("must be MONTHLY or BIWEEKLY");
    }

    /** 금액 최솟값 표는 실제 DTO의 @Min, 최댓값은 @Max = MAX_INPUT_AMOUNT와 같아야 한다 */
    @Test
    void amountMinimumTableMatchesEveryStrictIntegerAmountFieldAnnotation() {
        for (Class<?> dto : List.of(ProfileRequest.class, CreateTransactionRequest.class)) {
            for (Field f : dto.getDeclaredFields()) {
                JsonDeserialize jd = f.getAnnotation(JsonDeserialize.class);
                if (jd == null || jd.using() != JsonIntegerAmountDeserializer.class) {
                    continue;
                }
                assertThat(InputErrorMessages.AMOUNT_MIN.get(f.getName())).as(f.getName())
                        .isEqualTo(f.getAnnotation(Min.class).value());
                assertThat(f.getAnnotation(Max.class).value()).as(f.getName()).isEqualTo(MoneyRounding.MAX_INPUT_AMOUNT);
            }
        }
    }

    // ================================================================== 필수·문자열 길이

    @Test
    void requiredAndBlankAndLengthUseFieldSpecificKoreanMessages() {
        FieldErrorDetail missing = only(profile(null, "MONTHLY", 1L, 25, 0L), "currentBalance");
        assertThat(missing.kind()).isEqualTo(InputErrorKind.REQUIRED);
        assertThat(missing.reason()).isEqualTo("must not be null");
        assertThat(missing.message()).isEqualTo("현재 잔액을 입력해 주세요.");

        FieldErrorDetail blank = only(new CreateTransactionRequest(D, "   ", 1L, "EXPENSE", "Groceries", null), "description");
        assertThat(blank.kind()).isEqualTo(InputErrorKind.REQUIRED);
        assertThat(blank.message()).isEqualTo("거래 설명을 입력해 주세요. 비어 있거나 공백만 있는 값은 사용할 수 없습니다.");

        FieldErrorDetail tooLong = only(new CreateTransactionRequest(D, "a".repeat(201), 1L, "EXPENSE", "Groceries", null),
                "description");
        assertThat(tooLong.kind()).isEqualTo(InputErrorKind.RANGE);
        assertThat(tooLong.reason()).isEqualTo("must be at most 200 characters");
        assertThat(tooLong.message()).isEqualTo("거래 설명은 200자 이하로 입력해 주세요.").doesNotContain("원");

        FieldErrorDetail account = only(new CreateTransactionRequest(D, "시장", 1L, "EXPENSE", "Groceries", "a".repeat(51)),
                "accountName");
        assertThat(account.message()).isEqualTo("계좌·카드 이름은 50자 이하로 입력해 주세요.");
    }

    // ================================================================== 회원가입·로그인 (1-A, 1-B)

    /*
     * 회원가입 비밀번호 (2026-12-03 WU-A 보완, 사용자 승인 계약 변경): 8~20자, 공백 제외 출력 가능한 ASCII. 이전 테스트(72바이트 안내,
     * 한글 24자 허용)는 이전 정책의 기대값이었고 승인된 신규 계약으로 바꿨다. 허용·거부 경계 전체는 auth/SignupPasswordPolicyTest.
     */
    @Test
    void signupPasswordLengthViolationsAreRangeErrorsWithoutTechnicalByteDetails() {
        FieldErrorDetail shortPw = only(new SignupRequest("a@example.com", "Ab1!xyz"), "password");   // 7자
        assertThat(shortPw.kind()).isEqualTo(InputErrorKind.RANGE);
        assertThat(shortPw.reason()).isEqualTo("must be at least 8 characters");
        assertThat(shortPw.message()).isEqualTo("비밀번호는 8자 이상으로 입력해 주세요.");

        FieldErrorDetail longPw = only(new SignupRequest("a@example.com", "a".repeat(21)), "password");
        assertThat(longPw.kind()).isEqualTo(InputErrorKind.RANGE);
        assertThat(longPw.reason()).isEqualTo("must be at most 20 characters");
        assertThat(longPw.message()).isEqualTo("비밀번호는 20자 이하로 입력해 주세요.");
        assertThat(shortPw.message() + longPw.message()).doesNotContain("72", "바이트", "Ab1!xyz");
    }

    @Test
    void signupPasswordCharacterViolationIsAFormatErrorNotAnEnumeration() {
        FieldErrorDetail e = only(new SignupRequest("a@example.com", "pass word1"), "password");
        assertThat(e.kind()).isEqualTo(InputErrorKind.FORMAT);
        assertThat(e.reason()).isEqualTo("must contain only ASCII letters, digits and symbols without spaces");
        assertThat(e.message()).isEqualTo("비밀번호는 영문, 숫자, 특수문자만 사용할 수 있습니다.");
        assertThat(e.message()).doesNotContain("pass word1", "중 하나로");
    }

    /** 한글 25자 = 글자 수·허용 문자·내부 바이트 안전장치 세 가지를 모두 위반: 사용자 문구에 내부 정보(72바이트)가 없다 */
    @Test
    void theInternalByteSafetyNetStaysButItsMessageShowsOnlyTheRealPolicy() {
        List<FieldErrorDetail> errors = classify(new SignupRequest("a@example.com", "가".repeat(25)));
        assertThat(errors).extracting(FieldErrorDetail::reason).containsExactlyInAnyOrder("must be at most 20 characters",
                "must contain only ASCII letters, digits and symbols without spaces", "must be at most 72 bytes in UTF-8");
        FieldErrorDetail bytes = errors.stream().filter(x -> x.reason().contains("bytes")).findFirst().orElseThrow();
        assertThat(bytes.kind()).isEqualTo(InputErrorKind.RANGE);
        assertThat(bytes.message()).isEqualTo("영문, 숫자, 특수문자를 사용하여 8~20자로 입력해 주세요.");
        assertThat(errors).allSatisfy(x -> assertThat(x.message()).doesNotContain("72", "바이트", "가"));
        assertThat(InputErrorMessages.topMessage(errors)).isEqualTo("입력값을 확인해 주세요.");   // 범위 + 형식 = 혼합
    }

    @Test
    void signupEmailAndMissingPassword() {
        assertThat(only(new SignupRequest("not-an-email", "Passw0rd!demo"), "email").message())
                .isEqualTo("이메일을 name@example.com 같은 형식으로 입력해 주세요.");
        assertThat(only(new SignupRequest("not-an-email", "Passw0rd!demo"), "email").kind()).isEqualTo(InputErrorKind.FORMAT);
        // 로컬 부분 64자 이하(@Email 규칙)를 지키면서 전체 101자: 길이 제약만 위반한다
        FieldErrorDetail longEmail = only(new SignupRequest("a".repeat(60) + "@" + "b".repeat(36) + ".com", "Passw0rd!demo"),
                "email");
        assertThat(longEmail.message()).isEqualTo("이메일은 100자 이하로 입력해 주세요.");
        assertThat(only(new SignupRequest("a@example.com", null), "password").message()).isEqualTo("비밀번호를 입력해 주세요.");
    }

    @Test
    void loginValidationIsRequiredOnlyAndNeverExplainsPasswordRules() {
        FieldErrorDetail email = only(new LoginRequest(" ", "x"), "email");
        assertThat(email.kind()).isEqualTo(InputErrorKind.REQUIRED);
        assertThat(email.message()).isEqualTo("이메일을 입력해 주세요. 비어 있거나 공백만 있는 값은 사용할 수 없습니다.");
        FieldErrorDetail password = only(new LoginRequest("a@example.com", null), "password");
        assertThat(password.kind()).isEqualTo(InputErrorKind.REQUIRED);
        assertThat(password.message()).isEqualTo("비밀번호를 입력해 주세요.");
        // 기존 로그인 검증은 필수뿐: 짧은 비밀번호·긴 비밀번호·형식이 이메일이 아닌 값도 입력 검증에서 거부하지 않는다(기존 동작 유지)
        assertThat(classify(new LoginRequest("not-an-email", "x"))).isEmpty();
        assertThat(classify(new LoginRequest("a@example.com", "가".repeat(100)))).isEmpty();
    }

    /** 로그인 비밀번호에 필수 외 위반이 생기더라도(현재 제약은 없음) 허용 조건을 안내하지 않고 분류하지 않는다 */
    @Test
    void aNonRequiredLoginPasswordViolationIsGenericAndUnclassified() {
        ConstraintViolation<SignupRequest> size = VALIDATOR.validate(new SignupRequest("a@example.com", "short")).iterator()
                .next();
        FieldErrorDetail e = InputErrorClassifier.fromViolation(LoginRequest.class, "password", size, size.getMessage());
        assertThat(e.kind()).isNull();
        assertThat(e.message()).isEqualTo("비밀번호를 다시 확인해 주세요.");
        assertThat(e.message()).doesNotContain("8", "72", "바이트", "자 이상");
    }

    // ================================================================== 요청 본문 역직렬화

    private static String profileJson(String payAmountRaw) {
        return "{\"currentBalance\":1,\"balanceAsOf\":\"2019-10-01\",\"payCycle\":\"MONTHLY\",\"payAmount\":" + payAmountRaw
                + ",\"payday\":25}";
    }

    private static FieldErrorDetail unreadable(String json, Class<?> type) {
        Throwable t = catchThrowable(() -> MAPPER.readValue(json, type));
        assertThat(t).as(json).isNotNull();
        return InputErrorClassifier.fromUnreadable(t);
    }

    @Test
    void nonIntegerAmountTokensAreFormatErrorsWithTheFieldAndTheExistingParserReason() {
        for (String raw : List.of("3200000.5", "1500000.0", "3e5", "1E+2", "\"3200000\"", "\"\"", "true", "false", "[]",
                "{}", "\"abc\"", "\"12345678\"")) {
            FieldErrorDetail e = unreadable(profileJson(raw), ProfileRequest.class);
            assertThat(e).as(raw).isNotNull();
            assertThat(e.field()).as(raw).isEqualTo("payAmount");
            assertThat(e.kind()).as(raw).isEqualTo(InputErrorKind.FORMAT);
            assertThat(e.reason()).as(raw).isEqualTo("must be an integer between 0 and 999999999999");
            assertThat(e.message()).as(raw).isEqualTo("회당 급여 금액은 따옴표·소수점·지수 표기 없이 숫자만 입력해 주세요. (예: 3200000)");
            // 사용자 입력 원문을 넣지 않는다 (고정 예시 "3200000"과 같은 입력은 구분할 수 없으므로 다른 값으로 확인)
            if (!raw.equals("\"3200000\"") && !raw.equals("\"\"")) {
                assertThat(e.message()).doesNotContain(raw.replace("\"", ""));
            }
        }
    }

    @Test
    void integersOutsideTheLongRangeAreRangeErrorsWithoutTruncation() {
        for (String raw : List.of("9223372036854775808", "99999999999999999999999", "-9223372036854775809")) {
            FieldErrorDetail e = unreadable(profileJson(raw), ProfileRequest.class);
            assertThat(e.kind()).as(raw).isEqualTo(InputErrorKind.RANGE);
            assertThat(e.reason()).isEqualTo("must be an integer between 0 and 999999999999");
            assertThat(e.message()).isEqualTo("회당 급여 금액은 0원 이상 999,999,999,999원 이하로 입력해 주세요.");
        }
        // Long 범위 안의 업무 최댓값 초과는 역직렬화를 통과하고 Bean Validation이 범위 오류로 잡는다(값이 잘리지 않는다)
        ProfileRequest r = MAPPER.readValue(profileJson("9223372036854775807"), ProfileRequest.class);
        assertThat(r.payAmount()).isEqualTo(Long.MAX_VALUE);
        assertThat(only(r, "payAmount").kind()).isEqualTo(InputErrorKind.RANGE);
    }

    @Test
    void transactionAmountFormatErrorUsesItsOwnMinimumOfOneWon() {
        String json = "{\"transactedOn\":\"2019-09-28\",\"description\":\"시장\",\"amount\":1.5,\"txType\":\"EXPENSE\","
                + "\"category\":\"Groceries\"}";
        FieldErrorDetail e = unreadable(json, CreateTransactionRequest.class);
        assertThat(e.field()).isEqualTo("amount");
        assertThat(e.reason()).isEqualTo("must be an integer between 1 and 999999999999");
        assertThat(e.message()).isEqualTo("거래 금액은 따옴표·소수점·지수 표기 없이 숫자만 입력해 주세요. (예: 3200000)");
    }

    @Test
    void validIntegerAmountsStillDeserialize() {
        assertThat(MAPPER.readValue(profileJson("3200000"), ProfileRequest.class).payAmount()).isEqualTo(3_200_000L);
        assertThat(MAPPER.readValue(profileJson("0"), ProfileRequest.class).payAmount()).isZero();
        assertThat(MAPPER.readValue(profileJson("-1"), ProfileRequest.class).payAmount()).isEqualTo(-1L);   // Bean이 범위 오류
    }

    @Test
    void dateFormatErrorsAreFormatErrorsOnThatField() {
        String json = "{\"currentBalance\":1,\"balanceAsOf\":\"2019-13-40\",\"payCycle\":\"MONTHLY\",\"payAmount\":1,\"payday\":25}";
        FieldErrorDetail e = unreadable(json, ProfileRequest.class);
        assertThat(e.field()).isEqualTo("balanceAsOf");
        assertThat(e.kind()).isEqualTo(InputErrorKind.FORMAT);
        assertThat(e.reason()).isEqualTo("must be a date (YYYY-MM-DD)");
        assertThat(e.message()).isEqualTo("잔액 기준일은 YYYY-MM-DD 형식의 날짜로 입력해 주세요. (예: 2026-12-03)");
    }

    @Test
    void realSyntaxErrorsAndErrorsWithoutAPropertyPathAreNotClassified() {
        assertThat(unreadable("{\"currentBalance\":", ProfileRequest.class)).isNull();
        assertThat(unreadable("{currentBalance:1}", ProfileRequest.class)).isNull();
        assertThat(unreadable("[]", ProfileRequest.class)).isNull();
        assertThat(InputErrorClassifier.fromUnreadable(null)).isNull();
        assertThat(InputErrorClassifier.fromUnreadable(new IllegalStateException("x"))).isNull();
    }

    // ================================================================== 쿼리 파라미터

    @Test
    void queryParameterTypeMismatchAndMissingParameterAreClassified() {
        assertThat(InputErrorClassifier.typeMismatch("from", LocalDate.class).message())
                .isEqualTo("조회 시작일은 YYYY-MM-DD 형식의 날짜로 입력해 주세요. (예: 2026-12-03)");
        assertThat(InputErrorClassifier.typeMismatch("isAnomaly", Boolean.class).message())
                .isEqualTo("이상 지출 여부 값은 true 또는 false로 입력해 주세요.");
        FieldErrorDetail limit = InputErrorClassifier.typeMismatch("limit", int.class);
        assertThat(limit.kind()).isEqualTo(InputErrorKind.FORMAT);
        assertThat(limit.reason()).isEqualTo("invalid value");
        assertThat(limit.message()).isEqualTo("조회 건수는 정수로 입력해 주세요.");
        FieldErrorDetail missing = InputErrorClassifier.missingParameter("cursor");
        assertThat(missing.kind()).isEqualTo(InputErrorKind.REQUIRED);
        assertThat(missing.reason()).isEqualTo("required parameter is missing");
    }
}
