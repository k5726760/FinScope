package com.soloproject.backend.global.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageConverters;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.mock.web.MockHttpServletRequest;

import com.soloproject.backend.account.password.PasswordVerificationRequest;
import com.soloproject.backend.account.withdrawal.WithdrawalRequest;
import com.soloproject.backend.admin.dto.RoleChangeRequest;
import com.soloproject.backend.auth.dto.LoginRequest;
import com.soloproject.backend.maintenance.dto.MaintenanceWindowRequest;
import com.soloproject.backend.maintenance.dto.ServiceModeRequest;
import com.soloproject.backend.notice.dto.NoticeRequest;
import com.soloproject.backend.auth.dto.PasswordChangeRequest;
import com.soloproject.backend.auth.dto.EmailVerificationConfirmRequest;
import com.soloproject.backend.auth.dto.PasswordResetConfirmRequest;
import com.soloproject.backend.auth.dto.PasswordResetRequest;
import com.soloproject.backend.auth.dto.PasswordResetVerificationRequest;
import com.soloproject.backend.auth.dto.SignupRequest;
import com.soloproject.backend.global.error.ErrorResponse;
import com.soloproject.backend.global.error.ErrorResponseFactory;
import com.soloproject.backend.global.exception.GlobalExceptionHandler;
import com.soloproject.backend.global.web.RequestIdFilter;
import com.soloproject.backend.profile.dto.ProfileRequest;
import com.soloproject.backend.transaction.dto.CreateTransactionRequest;
import com.soloproject.backend.transaction.dto.ExpenseTypeRequest;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.exc.PropertyBindingException;
import tools.jackson.databind.json.JsonMapper;

/**
 * 요청 본문 DTO 8종(F7의 5종 + PX X3 비밀번호 변경 + PX X4 비밀번호 재설정 요청·확인)의 알 수 없는 필드 거부 (2026-12-04 P6-7d 개선 F7, 선택지 C) — 단위, Spring 컨텍스트·DB 없음.
 * <p>
 * Boot처럼 알 수 없는 필드를 무시하는 매퍼로 만든 실제 JSON 변환기에 {@link WebConfig#registerStrictMappers}를 적용하고,
 * 실제 {@link GlobalExceptionHandler}로 응답 모양을 확인한다. Boot가 만든 변환기에 실제로 등록되는지(배선)는
 * {@code StrictRequestBodyIntegrationTest}(테스트 전용 DB, HTTP)가 확인한다.
 */
class StrictRequestBodyUnitTest {

    private static final String TRACE = "trace-f7";
    private static final String SIGNUP = "{\"email\":\"f7@example.com\",\"password\":\"Passw0rd!demo\"}";
    private static final String LOGIN = SIGNUP;
    private static final String PROFILE = "{\"currentBalance\":5000000,\"balanceAsOf\":\"2019-10-01\",\"payCycle\":\"MONTHLY\","
            + "\"payAmount\":3000000,\"payday\":25}";
    private static final String TX = "{\"transactedOn\":\"2019-09-28\",\"description\":\"전통시장 현금\",\"amount\":23000,"
            + "\"txType\":\"EXPENSE\",\"category\":\"Groceries\",\"accountName\":\"Cash\"}";
    private static final String EXPENSE_TYPE = "{\"expenseType\":\"FIXED\",\"applyToSimilar\":true}";
    private static final String PASSWORD_CHANGE = "{\"currentPassword\":\"Passw0rd!demo\",\"newPassword\":\"N3w-Passw0rd!\"}";
    private static final String PASSWORD_RESET_REQUEST = "{\"email\":\"x4@example.com\"}";
    private static final String PASSWORD_RESET_CONFIRM = "{\"token\":\"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\",\"newPassword\":\"N3w-Passw0rd!\"}";
    private static final String EMAIL_VERIFICATION_CONFIRM = "{\"token\":\"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\"}";

    /** 알 수 없는 필드를 무시하는 기존(Boot와 같은) 동작의 변환기 */
    private static JacksonJsonHttpMessageConverter lenientConverter() {
        return new JacksonJsonHttpMessageConverter(
                JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build());
    }

    private static JacksonJsonHttpMessageConverter strictConverter() {
        JacksonJsonHttpMessageConverter c = lenientConverter();
        WebConfig.registerStrictMappers(c);
        return c;
    }

    private static MockHttpInputMessage body(String json, MediaType type) {
        MockHttpInputMessage m = new MockHttpInputMessage(json.getBytes(StandardCharsets.UTF_8));
        m.getHeaders().setContentType(type);
        return m;
    }

    @SuppressWarnings("unchecked")
    private static <T> T read(JacksonJsonHttpMessageConverter c, Class<T> type, String json) throws Exception {
        return (T) ((HttpMessageConverter<Object>) (HttpMessageConverter<?>) c).read((Class<Object>) (Class<?>) type,
                body(json, MediaType.APPLICATION_JSON));
    }

    private static HttpMessageNotReadableException readFails(Class<?> type, String json) {
        return catchThrowableOfType(HttpMessageNotReadableException.class, () -> read(strictConverter(), type, json));
    }

    private static ResponseEntity<ErrorResponse> respond(HttpMessageNotReadableException e) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/api/v1/test");
        r.setAttribute(RequestIdFilter.ATTRIBUTE, TRACE);
        GlobalExceptionHandler handler = new GlobalExceptionHandler(
                new ErrorResponseFactory(Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC)));
        return handler.handleUnreadable(e, r);
    }

    private static void assertUnsupportedField(HttpMessageNotReadableException e, String field) {
        assertThat(e).as(field).isNotNull();
        assertThat(e.getCause()).isInstanceOf(PropertyBindingException.class);
        ResponseEntity<ErrorResponse> r = respond(e);
        assertThat(r.getStatusCode().value()).isEqualTo(400);
        ErrorResponse b = r.getBody();
        assertThat(b.code()).isEqualTo("INVALID_REQUEST");
        assertThat(b.message()).isEqualTo("지원하지 않는 입력 항목입니다.");
        assertThat(b.traceId()).isEqualTo(TRACE);
        assertThat(b.errors()).hasSize(1);   // 역직렬화는 첫 오류에서 멈춘다 (승인된 한계)
        assertThat(b.errors().getFirst().field()).isEqualTo(field);
        assertThat(b.errors().getFirst().reason()).isEqualTo("unknown or not allowed field");
        assertThat(b.errors().getFirst().message()).isEqualTo("이 요청에서 지원하지 않는 입력 항목입니다.");
    }

    /** 각 DTO의 정상 본문 끝에 필드를 하나 더 붙인다 */
    private static String plus(String json, String extra) {
        return json.substring(0, json.length() - 1) + "," + extra + "}";
    }

    private static final Map<Class<?>, String> VALID = Map.of(SignupRequest.class, SIGNUP, LoginRequest.class, LOGIN,
            ProfileRequest.class, PROFILE, CreateTransactionRequest.class, TX, ExpenseTypeRequest.class, EXPENSE_TYPE,
            PasswordChangeRequest.class, PASSWORD_CHANGE, PasswordResetRequest.class, PASSWORD_RESET_REQUEST,
            PasswordResetConfirmRequest.class, PASSWORD_RESET_CONFIRM, EmailVerificationConfirmRequest.class, EMAIL_VERIFICATION_CONFIRM,
            PasswordResetVerificationRequest.class, EMAIL_VERIFICATION_CONFIRM);

    // ------------------------------------------------------------------ 등록 범위

    /**
     * 메서드 이름은 기존 결과와 비교하려고 그대로 둔다. PX X5(2026-12-11)부터 승인된 엄격 본문은 9종이었고(이메일 인증 확인 추가),
     * PX X8(2026-12-11 D7, 의도된 변경)에서 X7 역할 변경 요청(등록 누락 보완)과 공지 요청을 더해 11종이다.
     * PX X9(2026-12-13, 의도된 변경)에서 점검 안내 요청과 점검 모드 요청을 더해 13종이다.
     * PY Y3(2026-12-16, 의도된 변경)에서 회원 탈퇴 요청({@code WithdrawalRequest})을 더해 14종이다.
     * 2026-12-24(의도된 변경)에서 현재 비밀번호 확인 요청({@code PasswordVerificationRequest})을 더해 15종이다.
     * 2026-12-28(의도된 변경)에서 재설정 링크 확인 요청({@code PasswordResetVerificationRequest})을 더해 16종이다.
     */
    @Test
    void exactlyTheEightApprovedTypesAreStrict() {
        assertThat(WebConfig.STRICT_BODY_TYPES).containsExactlyInAnyOrder(SignupRequest.class, LoginRequest.class,
                ProfileRequest.class, CreateTransactionRequest.class, ExpenseTypeRequest.class, PasswordChangeRequest.class,
                PasswordResetRequest.class, PasswordResetConfirmRequest.class, EmailVerificationConfirmRequest.class,
                RoleChangeRequest.class, NoticeRequest.class, MaintenanceWindowRequest.class, ServiceModeRequest.class,
                WithdrawalRequest.class, PasswordVerificationRequest.class, PasswordResetVerificationRequest.class);   // PY Y3(2026-12-16, 의도된 변경): 회원 탈퇴 요청을 더해 14종
        JacksonJsonHttpMessageConverter c = strictConverter();
        for (Class<?> t : WebConfig.STRICT_BODY_TYPES) {
            assertThat(c.getMappersForType(t)).as(t.getSimpleName()).containsKeys(MediaType.APPLICATION_JSON);
            assertThat(c.getMappersForType(t).get(MediaType.APPLICATION_JSON)
                    .isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)).isTrue();
            assertThat(c.canRead(t, MediaType.APPLICATION_JSON)).isTrue();
            assertThat(c.canRead(t, MediaType.parseMediaType("application/json;charset=UTF-8"))).isTrue();
        }
        // 기본 매퍼(그 밖의 타입·응답 직렬화)는 그대로 관대하다
        assertThat(c.getMapper().isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)).isFalse();
    }

    /** WebMvc 설정 순서와 관계없이(JSON 변환기를 나중에 지정해도) 최종 JSON 변환기에 적용되고, 다른 변환기는 그대로다 */
    @Test
    void serverBuilderHookRegistersOnTheFinalJsonConverterInEitherOrder() {
        for (boolean configureFirst : new boolean[] {true, false}) {
            JacksonJsonHttpMessageConverter json = lenientConverter();
            HttpMessageConverters.ServerBuilder builder = HttpMessageConverters.forServer();
            if (configureFirst) {
                new WebConfig().configureMessageConverters(builder);
                builder.withJsonConverter(json);
            } else {
                builder.withJsonConverter(json);
                new WebConfig().configureMessageConverters(builder);
            }
            List<HttpMessageConverter<?>> built = new ArrayList<>();
            builder.build().forEach(built::add);
            assertThat(built).as("configureFirst=" + configureFirst).contains(json);
            assertThat(json.getMappersForType(SignupRequest.class)).as("configureFirst=" + configureFirst).isNotEmpty();
        }
        StringHttpMessageConverter text = new StringHttpMessageConverter();
        WebConfig.strictIfJson(text);   // JSON 변환기가 아니면 아무 일도 하지 않는다
        assertThat(text.canRead(String.class, MediaType.TEXT_PLAIN)).isTrue();
    }

    @Test
    void otherTypesStillIgnoreUnknownFields() throws Exception {
        Other o = read(strictConverter(), Other.class, "{\"name\":\"a\",\"unknown\":1}");
        assertThat(o.name()).isEqualTo("a");
    }

    record Other(String name) {
    }

    // ------------------------------------------------------------------ 정상 요청 (8종)

    @Test
    void normalBodiesReadExactlyAsBefore() throws Exception {
        JacksonJsonHttpMessageConverter strict = strictConverter();
        JacksonJsonHttpMessageConverter lenient = lenientConverter();
        for (Map.Entry<Class<?>, String> e : VALID.entrySet()) {
            assertThat(read(strict, e.getKey(), e.getValue())).as(e.getKey().getSimpleName())
                    .isEqualTo(read(lenient, e.getKey(), e.getValue()));
        }
        ProfileRequest p = read(strict, ProfileRequest.class, PROFILE);
        assertThat(p.currentBalance()).isEqualTo(5_000_000L);
        assertThat(p.balanceAsOf()).isEqualTo(LocalDate.of(2019, 10, 1));
        assertThat(p.targetSavings()).isNull();   // 생략은 기존대로 null(서비스가 0으로 본다)
    }

    @Test
    void omittedOptionalFieldsAndExplicitNullForKnownFieldsAreStillAccepted() throws Exception {
        JacksonJsonHttpMessageConverter strict = strictConverter();
        ExpenseTypeRequest noFlag = read(strict, ExpenseTypeRequest.class, "{\"expenseType\":\"VARIABLE\"}");
        assertThat(noFlag.applyToSimilar()).isNull();
        CreateTransactionRequest noAccount = read(strict, CreateTransactionRequest.class, TX.replace(",\"accountName\":\"Cash\"", ""));
        assertThat(noAccount.accountName()).isNull();
        CreateTransactionRequest nullAccount = read(strict, CreateTransactionRequest.class, TX.replace("\"Cash\"", "null"));
        assertThat(nullAccount.accountName()).isNull();
        ProfileRequest nullTarget = read(strict, ProfileRequest.class, plus(PROFILE, "\"targetSavings\":null"));
        assertThat(nullTarget.targetSavings()).isNull();
        // 알려진 필수 필드 누락은 역직렬화가 아니라 기존 Bean Validation이 처리한다(여기서는 null로 읽힌다)
        SignupRequest noPassword = read(strict, SignupRequest.class, "{\"email\":\"f7@example.com\"}");
        assertThat(noPassword.password()).isNull();
    }

    // ------------------------------------------------------------------ 알 수 없는 필드

    @Test
    void unknownFieldIsRejectedForEachType() {
        for (Map.Entry<Class<?>, String> e : VALID.entrySet()) {
            assertUnsupportedField(readFails(e.getKey(), plus(e.getValue(), "\"role\":\"ADMIN\"")), "role");
        }
    }

    /** PX X9: 점검 안내·점검 모드 요청도 알 수 없는 필드(값이 null이어도)를 거부하고, 정상 본문은 관대한 변환기와 같게 읽는다 */
    @Test
    void maintenanceRequestsAreStrict() throws Exception {
        String window = "{\"title\":\"t\",\"body\":\"b\",\"scheduledStartAt\":\"2026-12-20T02:00:00+09:00\","
                + "\"scheduledEndAt\":\"2026-12-20T04:00:00+09:00\"}";
        String mode = "{\"enabled\":true,\"message\":null,\"expectedEndAt\":\"2026-12-20T04:00:00+09:00\"}";
        assertThat(read(strictConverter(), MaintenanceWindowRequest.class, window))
                .isEqualTo(read(lenientConverter(), MaintenanceWindowRequest.class, window));
        assertThat(read(strictConverter(), ServiceModeRequest.class, mode)).isEqualTo(read(lenientConverter(), ServiceModeRequest.class, mode));
        assertUnsupportedField(readFails(MaintenanceWindowRequest.class, plus(window, "\"status\":\"CANCELLED\"")), "status");
        assertUnsupportedField(readFails(MaintenanceWindowRequest.class, plus(window, "\"extra\":null")), "extra");
        assertUnsupportedField(readFails(ServiceModeRequest.class, plus(mode, "\"version\":3")), "version");
        assertUnsupportedField(readFails(ServiceModeRequest.class, plus(mode, "\"updatedBy\":null")), "updatedBy");
    }

    @Test
    void nullValuedUnknownFieldIsRejected() {
        for (Map.Entry<Class<?>, String> e : VALID.entrySet()) {
            assertUnsupportedField(readFails(e.getKey(), plus(e.getValue(), "\"extra\":null")), "extra");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"emial", "Email", "passwrod"})
    void typoInSignupIsReportedWithTheTypedName(String typo) {
        String json = "{\"" + typo + "\":\"f7@example.com\",\"email\":\"f7@example.com\",\"password\":\"Passw0rd!demo\"}";
        assertUnsupportedField(readFails(SignupRequest.class, json), typo);
    }

    @Test
    void typosInOtherTypes() {
        assertUnsupportedField(readFails(ProfileRequest.class, plus(PROFILE, "\"targetSaving\":0")), "targetSaving");
        assertUnsupportedField(readFails(CreateTransactionRequest.class, plus(TX, "\"transactionDate\":\"2019-09-28\"")),
                "transactionDate");
        assertUnsupportedField(readFails(ExpenseTypeRequest.class, "{\"expenseType\":\"FIXED\",\"applyToSimiliar\":true}"),
                "applyToSimiliar");
        assertUnsupportedField(readFails(LoginRequest.class, "{\"email\":\"a@b.c\",\"pw\":\"x\"}"), "pw");
        // PX X3: 비밀번호 변경은 사용자 ID·역할·버전 등 정의되지 않은 필드를 받지 않는다(사용자는 JWT에서만)
        for (String extra : new String[] {"userId", "tokenVersion", "password"}) {
            assertUnsupportedField(readFails(PasswordChangeRequest.class, plus(PASSWORD_CHANGE, "\"" + extra + "\":1")), extra);
        }
        // PX X4: 재설정 요청·확인도 사용자 ID·현재 비밀번호 등 정의되지 않은 필드를 받지 않는다(대상은 이메일·토큰으로만)
        for (String extra : new String[] {"userId", "password"}) {
            assertUnsupportedField(readFails(PasswordResetRequest.class, plus(PASSWORD_RESET_REQUEST, "\"" + extra + "\":1")), extra);
        }
        for (String extra : new String[] {"userId", "currentPassword", "email"}) {
            assertUnsupportedField(readFails(PasswordResetConfirmRequest.class, plus(PASSWORD_RESET_CONFIRM, "\"" + extra + "\":1")),
                    extra);
        }
        // PX X5: 이메일 인증 확인도 사용자 ID·이메일·비밀번호 등 정의되지 않은 필드를 받지 않는다(대상은 토큰으로만)
        for (String extra : new String[] {"userId", "email", "newPassword"}) {
            assertUnsupportedField(readFails(EmailVerificationConfirmRequest.class,
                    plus(EMAIL_VERIFICATION_CONFIRM, "\"" + extra + "\":1")), extra);
        }
        // 읽기 전용·응답 전용 필드도 요청에서는 알 수 없는 필드다
        assertUnsupportedField(readFails(CreateTransactionRequest.class, plus(TX, "\"source\":\"CSV\"")), "source");
        assertUnsupportedField(readFails(ProfileRequest.class, plus(PROFILE, "\"monthlyIncome\":3000000")), "monthlyIncome");
    }

    // ------------------------------------------------------------------ 섞인 오류: 첫 역직렬화 오류 하나만

    /**
     * 섞인 오류는 오류 하나만 돌려준다(승인된 한계). 어느 것이 나오는지는 JSON 순서가 아니라 Jackson 처리 순서가 정한다:
     * record DTO는 알려진 필드 값의 형식 오류(금액·날짜)를 알 수 없는 필드보다 먼저 보고한다(이 테스트로 확인한 동작).
     * 알려진 필드 값이 모두 읽히면 알 수 없는 필드가 보고된다.
     */
    @Test
    void mixedErrorsReportOnlyOneDeserializationError() {
        // 알 수 없는 필드가 JSON에서 먼저여도 알려진 필드의 금액 형식 오류 하나만
        String unknownFirst = "{\"zzz\":1,\"currentBalance\":1.5,\"balanceAsOf\":\"2019-10-01\",\"payCycle\":\"MONTHLY\","
                + "\"payAmount\":3000000,\"payday\":25}";
        ResponseEntity<ErrorResponse> u = respond(readFails(ProfileRequest.class, unknownFirst));
        assertThat(u.getBody().errors()).hasSize(1);
        assertThat(u.getBody().errors().getFirst().field()).isEqualTo("currentBalance");
        assertThat(u.getBody().message()).isEqualTo("입력 형식이 올바르지 않습니다.");

        // 금액 형식 오류가 먼저 → 기존 금액 문구 (필드별 금액 역직렬화기가 엄격한 매퍼에서도 그대로 동작)
        String amountFirst = "{\"currentBalance\":1.5,\"zzz\":1,\"balanceAsOf\":\"2019-10-01\",\"payCycle\":\"MONTHLY\","
                + "\"payAmount\":3000000,\"payday\":25}";
        ResponseEntity<ErrorResponse> r = respond(readFails(ProfileRequest.class, amountFirst));
        assertThat(r.getBody().errors()).hasSize(1);
        assertThat(r.getBody().errors().getFirst().field()).isEqualTo("currentBalance");
        assertThat(r.getBody().errors().getFirst().message())
                .isEqualTo("현재 잔액은 따옴표·소수점·지수 표기 없이 숫자만 입력해 주세요. (예: 3200000)");

        // 날짜 형식 오류가 먼저 → 기존 날짜 문구
        String dateFirst = "{\"transactedOn\":\"2019/09/28\",\"zzz\":1,\"description\":\"a\",\"amount\":1,"
                + "\"txType\":\"EXPENSE\",\"category\":\"Groceries\"}";
        ResponseEntity<ErrorResponse> d = respond(readFails(CreateTransactionRequest.class, dateFirst));
        assertThat(d.getBody().errors().getFirst().field()).isEqualTo("transactedOn");
    }

    @Test
    void rejectedValueIsNotEchoed() {
        HttpMessageNotReadableException e = readFails(SignupRequest.class, plus(SIGNUP, "\"secretCanaryF7\":\"F7CanaryValue\""));
        ResponseEntity<ErrorResponse> r = respond(e);
        assertThat(r.getBody().toString()).doesNotContain("F7CanaryValue");
        assertThat(r.getBody().message()).doesNotContain("F7CanaryValue");
        assertThat(r.getBody().errors().getFirst().message()).doesNotContain("F7CanaryValue");
    }
}
