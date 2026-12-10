package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.validation.DirectFieldBindingResult;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.bind.MethodArgumentNotValidException;

import com.soloproject.backend.auth.dto.PasswordResetConfirmRequest;
import com.soloproject.backend.auth.dto.PasswordResetRequest;
import com.soloproject.backend.auth.dto.SignupRequest;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.error.ErrorResponse;
import com.soloproject.backend.global.error.ErrorResponseFactory;
import com.soloproject.backend.global.exception.GlobalExceptionHandler;
import com.soloproject.backend.global.web.RequestIdFilter;

import tools.jackson.databind.json.JsonMapper;

/**
 * 비밀번호 재설정 요청·확인 입력 검증 (PX X4, API §9.2, 2026-12-10 사용자 확정) — 단위, Spring 컨텍스트·DB 없음. 실제 Bean Validation과
 * 실제 {@link GlobalExceptionHandler}로 확인한다.
 * <ul>
 *   <li>email: 회원가입과 같은 제약({@code @NotBlank}·{@code @Email}·{@code @Size(max = 100)})과 같은 문구</li>
 *   <li>token: null·빈 값·공백만·256자 초과만 {@code 400 INVALID_REQUEST}(필드 token). 257자 미만의 그 밖의 값은 형식 오류가 아니다
 *       (서비스가 INVALID_TOKEN으로 처리). trim하지 않는다</li>
 *   <li>newPassword: 회원가입·비밀번호 변경과 같은 규칙, 문구는 "새 비밀번호는 …"</li>
 *   <li>INVALID_TOKEN 응답 형식과 문구, DTO toString 마스킹, 거부한 값이 응답에 나오지 않음</li>
 * </ul>
 * 알 수 없는 필드 거부는 {@code StrictRequestBodyUnitTest}가 확인한다.
 */
class PasswordResetRequestValidationUnitTest {

    private static final String TRACE = "trace-x4-validation";
    private static final String TOKEN = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_AbCdE";
    private static final String NEW = "N3w-Passw0rd!";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final LocalValidatorFactoryBean VALIDATOR = validator();

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler(
            new ErrorResponseFactory(Clock.fixed(Instant.parse("2026-12-10T00:00:00Z"), ZoneOffset.UTC)));

    private static LocalValidatorFactoryBean validator() {
        LocalValidatorFactoryBean v = new LocalValidatorFactoryBean();
        v.afterPropertiesSet();
        return v;
    }

    @AfterAll
    static void close() {
        VALIDATOR.close();
    }

    @SuppressWarnings("unused")
    private void target(Object body) {
    }

    private static MockHttpServletRequest request() {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/api/v1/auth/password-reset/confirm");
        r.setAttribute(RequestIdFilter.ATTRIBUTE, TRACE);
        return r;
    }

    private static Set<String> reasons(Object dto, String field) {
        return VALIDATOR.getValidator().validate(dto).stream()
                .filter(v -> v.getPropertyPath().toString().equals(field))
                .map(jakarta.validation.ConstraintViolation::getMessage).collect(Collectors.toSet());
    }

    private ResponseEntity<ErrorResponse> respond(Object dto) throws Exception {
        DirectFieldBindingResult br = new DirectFieldBindingResult(dto, "body");
        VALIDATOR.validate(dto, br);
        assertThat(br.hasErrors()).isTrue();
        Method m = PasswordResetRequestValidationUnitTest.class.getDeclaredMethod("target", Object.class);
        return handler.handleValidation(new MethodArgumentNotValidException(new MethodParameter(m, 0), br), request());
    }

    private static List<String> messages(ResponseEntity<ErrorResponse> r, String field) {
        return r.getBody().errors().stream().filter(e -> e.field().equals(field)).map(ErrorResponse.FieldErrorDetail::message)
                .toList();
    }

    // ------------------------------------------------------------------ email (재설정 요청)

    @Test
    void emailHasExactlyTheSignupConstraints() {
        for (String value : List.of("demo@example.com", "", "   ", "not-an-email", "a@" + "b".repeat(98), "a@" + "b".repeat(97),
                "Demo@Example.COM")) {
            Set<String> signup = reasons(new SignupRequest(value, "Passw0rd!demo"), "email");
            assertThat(reasons(new PasswordResetRequest(value), "email")).as(value).isEqualTo(signup);
        }
        assertThat(reasons(new PasswordResetRequest(null), "email")).containsExactly("must not be blank");
        assertThat(reasons(new PasswordResetRequest("demo@example.com"), "email")).isEmpty();
        assertThat(reasons(new PasswordResetRequest("a@" + "b".repeat(99)), "email")).contains("must be at most 100 characters");
    }

    @Test
    void emailMessagesAreTheExistingOnes() throws Exception {
        assertThat(messages(respond(new PasswordResetRequest("not-an-email")), "email"))
                .containsExactly("이메일을 name@example.com 같은 형식으로 입력해 주세요.");
        assertThat(messages(respond(new PasswordResetRequest(" ")), "email"))
                .contains("이메일을 입력해 주세요. 비어 있거나 공백만 있는 값은 사용할 수 없습니다.");
        ResponseEntity<ErrorResponse> r = respond(new PasswordResetRequest(null));
        assertThat(r.getStatusCode().value()).isEqualTo(400);
        assertThat(r.getBody().code()).isEqualTo("INVALID_REQUEST");
        assertThat(r.getBody().traceId()).isEqualTo(TRACE);
    }

    // ------------------------------------------------------------------ token (재설정 확인)

    @Test
    void tokenNullEmptyBlankAndOver256AreInvalidRequestOnTheTokenField() {
        assertThat(reasons(new PasswordResetConfirmRequest(null, NEW), "token")).containsExactly("must not be blank");
        assertThat(reasons(new PasswordResetConfirmRequest("", NEW), "token")).containsExactly("must not be blank");
        assertThat(reasons(new PasswordResetConfirmRequest("   ", NEW), "token")).containsExactly("must not be blank");
        assertThat(reasons(new PasswordResetConfirmRequest("\t\n", NEW), "token")).containsExactly("must not be blank");
        assertThat(reasons(new PasswordResetConfirmRequest("x".repeat(257), NEW), "token"))
                .containsExactly("must be at most 256 characters");
        assertThat(PasswordResetConfirmRequest.TOKEN_MAX_LENGTH).isEqualTo(256);
    }

    @Test
    void otherTokenValuesPassValidationAndAreLeftToTheService() {
        // 형식이 발급 토큰과 달라도 입력 검증 오류가 아니다(원인을 구분하지 않고 서비스가 INVALID_TOKEN으로 처리)
        for (String value : List.of(TOKEN, "x".repeat(256), "a", " " + TOKEN, TOKEN + " ", "가나다", "abc=def", "../etc")) {
            assertThat(reasons(new PasswordResetConfirmRequest(value, NEW), "token")).as(value).isEmpty();
        }
    }

    @Test
    void tokenMessagesUseTheTokenLabel() throws Exception {
        ResponseEntity<ErrorResponse> blank = respond(new PasswordResetConfirmRequest(" ", NEW));
        assertThat(messages(blank, "token")).containsExactly("인증 토큰을 입력해 주세요. 비어 있거나 공백만 있는 값은 사용할 수 없습니다.");
        assertThat(blank.getBody().code()).isEqualTo("INVALID_REQUEST");
        assertThat(blank.getBody().errors()).extracting(ErrorResponse.FieldErrorDetail::field).containsExactly("token");

        ResponseEntity<ErrorResponse> tooLong = respond(new PasswordResetConfirmRequest("y".repeat(257), NEW));
        assertThat(messages(tooLong, "token")).containsExactly("인증 토큰은 256자 이하로 입력해 주세요.");
        assertThat(MAPPER.writeValueAsString(tooLong.getBody())).doesNotContain("y".repeat(20));
    }

    // ------------------------------------------------------------------ newPassword (재설정 확인)

    @Test
    void newPasswordHasTheSameConstraintsAsSignup() {
        for (String value : List.of("a".repeat(7), "a".repeat(8), "a".repeat(20), "a".repeat(21), "가".repeat(24),
                "abc defg", "Passw0rd!demo", "", " abcdefgh", "abcdefg😀")) {
            Set<String> signup = reasons(new SignupRequest("user@example.com", value), "password");
            assertThat(reasons(new PasswordResetConfirmRequest(TOKEN, value), "newPassword")).as(value).isEqualTo(signup);
        }
        assertThat(reasons(new PasswordResetConfirmRequest(TOKEN, null), "newPassword")).containsExactly("must not be null");
    }

    @Test
    void newPasswordMessagesSayNewPassword() throws Exception {
        assertThat(messages(respond(new PasswordResetConfirmRequest(TOKEN, "a".repeat(7))), "newPassword"))
                .containsExactly("새 비밀번호는 8자 이상으로 입력해 주세요.");
        assertThat(messages(respond(new PasswordResetConfirmRequest(TOKEN, "a".repeat(21))), "newPassword"))
                .containsExactly("새 비밀번호는 20자 이하로 입력해 주세요.");
        assertThat(messages(respond(new PasswordResetConfirmRequest(TOKEN, "abc defg")), "newPassword"))
                .containsExactly("새 비밀번호는 영문, 숫자, 특수문자만 사용할 수 있습니다.");
        assertThat(messages(respond(new PasswordResetConfirmRequest(TOKEN, null)), "newPassword"))
                .containsExactly("새 비밀번호를 입력해 주세요.");
        ResponseEntity<ErrorResponse> korean = respond(new PasswordResetConfirmRequest(TOKEN, "가".repeat(25)));
        assertThat(messages(korean, "newPassword")).allSatisfy(m -> assertThat(m).doesNotContain("72", "바이트"));
    }

    @Test
    void rejectedValuesAreNotEchoed() throws Exception {
        ResponseEntity<ErrorResponse> r = respond(new PasswordResetConfirmRequest("Canary-token " + "z".repeat(250), "Secret 가나다 Canary"));
        String body = MAPPER.writeValueAsString(r.getBody());
        assertThat(body).doesNotContain("Canary", "가나다", "zzzzzzzzzz", "\"kind\"", "Exception", "java.");
    }

    // ------------------------------------------------------------------ INVALID_TOKEN·마스킹

    @Test
    void invalidTokenResponseFollowsTheConfirmedContract() {
        ResponseEntity<ErrorResponse> r = handler.handleApi(new ApiException(ErrorCode.INVALID_TOKEN), request());
        assertThat(r.getStatusCode().value()).isEqualTo(400);
        assertThat(r.getBody().code()).isEqualTo("INVALID_TOKEN");
        assertThat(r.getBody().message()).isEqualTo("유효하지 않거나 만료된 인증 토큰입니다.");
        assertThat(r.getBody().traceId()).isEqualTo(TRACE);
        assertThat(r.getBody().errors()).isNull();
        assertThat(r.getHeaders().containsHeader("Retry-After")).isFalse();
    }

    @Test
    void toStringMasksEmailTokenAndPassword() {
        assertThat(new PasswordResetRequest("x4-mask@example.com").toString())
                .isEqualTo("PasswordResetRequest[email=***]").doesNotContain("x4-mask");
        assertThat(new PasswordResetConfirmRequest(TOKEN, NEW).toString())
                .isEqualTo("PasswordResetConfirmRequest[token=***, newPassword=***]").doesNotContain(TOKEN, NEW);
    }

    @Test
    void valuesAreKeptExactlyAsSent() {
        // trim·정규화하지 않는다(서비스는 받은 값 그대로 해시·비교한다)
        assertThat(new PasswordResetConfirmRequest(" " + TOKEN, NEW).token()).isEqualTo(" " + TOKEN);
        assertThat(new PasswordResetRequest(" Demo@Example.com ").email()).isEqualTo(" Demo@Example.com ");
    }
}
