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

import com.soloproject.backend.auth.dto.EmailVerificationAcceptedResponse;
import com.soloproject.backend.auth.dto.EmailVerificationConfirmRequest;
import com.soloproject.backend.auth.dto.PasswordResetConfirmRequest;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.error.ErrorResponse;
import com.soloproject.backend.global.error.ErrorResponseFactory;
import com.soloproject.backend.global.exception.GlobalExceptionHandler;
import com.soloproject.backend.global.web.RequestIdFilter;
import tools.jackson.databind.json.JsonMapper;

/**
 * 이메일 인증 확인 입력 검증과 응답 문구 (PX X5, API §9.2, 2026-12-11 결정 1·2) — 단위, Spring 컨텍스트·DB 없음. 실제 Bean Validation과
 * 실제 {@link GlobalExceptionHandler}로 확인한다.
 * <ul>
 *   <li>token: X4 재설정 확인과 같은 제약·문구. null·빈 값·공백만·256자 초과만 {@code 400 INVALID_REQUEST}(필드 token), 그 밖은 서비스가
 *       INVALID_TOKEN으로 처리. trim하지 않는다</li>
 *   <li>INVALID_TOKEN 응답 형식·공통 문구, 202 접수 본문(필드 하나·확정 문구), DTO toString 마스킹, 거부한 값이 응답에 나오지 않음</li>
 * </ul>
 * 알 수 없는 필드 거부는 {@code StrictRequestBodyUnitTest}가 확인한다.
 */
class EmailVerificationRequestValidationUnitTest {

    private static final String TRACE = "trace-x5-validation";
    private static final String TOKEN = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_AbCdE";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final LocalValidatorFactoryBean VALIDATOR = validator();

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler(
            new ErrorResponseFactory(Clock.fixed(Instant.parse("2026-12-11T00:00:00Z"), ZoneOffset.UTC)));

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
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/api/v1/auth/email-verification/confirm");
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
        Method m = EmailVerificationRequestValidationUnitTest.class.getDeclaredMethod("target", Object.class);
        return handler.handleValidation(new MethodArgumentNotValidException(new MethodParameter(m, 0), br), request());
    }

    private static List<String> messages(ResponseEntity<ErrorResponse> r, String field) {
        return r.getBody().errors().stream().filter(e -> e.field().equals(field)).map(ErrorResponse.FieldErrorDetail::message)
                .toList();
    }

    @Test
    void tokenNullEmptyBlankAndOver256AreInvalidRequestOnTheTokenField() {
        assertThat(reasons(new EmailVerificationConfirmRequest(null), "token")).containsExactly("must not be blank");
        assertThat(reasons(new EmailVerificationConfirmRequest(""), "token")).containsExactly("must not be blank");
        assertThat(reasons(new EmailVerificationConfirmRequest("   "), "token")).containsExactly("must not be blank");
        assertThat(reasons(new EmailVerificationConfirmRequest("\t\n"), "token")).containsExactly("must not be blank");
        assertThat(reasons(new EmailVerificationConfirmRequest("x".repeat(257)), "token"))
                .containsExactly("must be at most 256 characters");
        assertThat(EmailVerificationConfirmRequest.TOKEN_MAX_LENGTH).isEqualTo(256);
    }

    @Test
    void theTokenConstraintsAreTheSameAsX4ResetConfirm() {
        for (String value : List.of(TOKEN, "", "   ", "x".repeat(256), "x".repeat(257), "a", " " + TOKEN, "가나다")) {
            assertThat(reasons(new EmailVerificationConfirmRequest(value), "token")).as(value)
                    .isEqualTo(reasons(new PasswordResetConfirmRequest(value, "N3w-Passw0rd!"), "token"));
        }
        assertThat(EmailVerificationConfirmRequest.TOKEN_MAX_LENGTH).isEqualTo(PasswordResetConfirmRequest.TOKEN_MAX_LENGTH);
    }

    @Test
    void otherTokenValuesPassValidationAndAreLeftToTheService() {
        for (String value : List.of(TOKEN, "x".repeat(256), "a", " " + TOKEN, TOKEN + " ", "가나다", "abc=def", "../etc")) {
            assertThat(reasons(new EmailVerificationConfirmRequest(value), "token")).as(value).isEmpty();
        }
    }

    @Test
    void tokenMessagesUseTheTokenLabel() throws Exception {
        ResponseEntity<ErrorResponse> blank = respond(new EmailVerificationConfirmRequest(" "));
        assertThat(blank.getStatusCode().value()).isEqualTo(400);
        assertThat(messages(blank, "token")).containsExactly("인증 토큰을 입력해 주세요. 비어 있거나 공백만 있는 값은 사용할 수 없습니다.");
        assertThat(blank.getBody().code()).isEqualTo("INVALID_REQUEST");
        assertThat(blank.getBody().traceId()).isEqualTo(TRACE);
        assertThat(blank.getBody().errors()).extracting(ErrorResponse.FieldErrorDetail::field).containsExactly("token");

        ResponseEntity<ErrorResponse> tooLong = respond(new EmailVerificationConfirmRequest("y".repeat(257)));
        assertThat(messages(tooLong, "token")).containsExactly("인증 토큰은 256자 이하로 입력해 주세요.");
        assertThat(MAPPER.writeValueAsString(tooLong.getBody())).doesNotContain("y".repeat(20));
    }

    @Test
    void rejectedValuesAreNotEchoed() throws Exception {
        ResponseEntity<ErrorResponse> r = respond(new EmailVerificationConfirmRequest("Canary-token " + "z".repeat(250)));
        String body = MAPPER.writeValueAsString(r.getBody());
        assertThat(body).doesNotContain("Canary", "zzzzzzzzzz", "\"kind\"", "Exception", "java.");
    }

    @Test
    void invalidTokenResponseUsesTheSharedMessage() {
        ResponseEntity<ErrorResponse> r = handler.handleApi(EmailVerificationWriter.invalidToken(), request());
        assertThat(r.getStatusCode().value()).isEqualTo(400);
        assertThat(r.getBody().code()).isEqualTo("INVALID_TOKEN");
        assertThat(r.getBody().message()).isEqualTo("유효하지 않거나 만료된 인증 토큰입니다.");
        assertThat(r.getBody().traceId()).isEqualTo(TRACE);
        assertThat(r.getBody().errors()).isNull();
        assertThat(r.getHeaders().containsHeader("Retry-After")).isFalse();
        assertThat(EmailVerificationWriter.invalidToken().errorCode()).isEqualTo(ErrorCode.INVALID_TOKEN);
    }

    @Test
    void theAcceptedBodyIsOneFieldWithTheConfirmedMessage() throws Exception {
        assertThat(EmailVerificationAcceptedResponse.MESSAGE).isEqualTo("인증 메일 발송을 요청했습니다. 메일이 오지 않으면 스팸 메일함을 확인하거나 "
                + "1분 후 다시 요청해 주세요. 인증 메일은 1시간 이내 최대 3회 발급할 수 있습니다.");
        String json = MAPPER.writeValueAsString(EmailVerificationAcceptedResponse.ACCEPTED);
        assertThat(MAPPER.readTree(json).size()).isEqualTo(1);
        assertThat(MAPPER.readTree(json).get("message").asString()).isEqualTo(EmailVerificationAcceptedResponse.MESSAGE);
    }

    @Test
    void toStringMasksTheToken() {
        assertThat(new EmailVerificationConfirmRequest(TOKEN).toString())
                .isEqualTo("EmailVerificationConfirmRequest[token=***]").doesNotContain(TOKEN);
    }

    @Test
    void valuesAreKeptExactlyAsSent() {
        assertThat(new EmailVerificationConfirmRequest(" " + TOKEN).token()).isEqualTo(" " + TOKEN);
    }

    @Test
    void tooManyRequestsKeepsItsSharedMessage() {
        // 사용자별 발급 제한의 종류별 문구는 승인 대기(EmailVerificationService.limitMessage). 공통 429 문구는 바꾸지 않는다
        ApiException e = ApiException.withRetryAfter(ErrorCode.TOO_MANY_REQUESTS, 42);
        ResponseEntity<ErrorResponse> r = handler.handleApi(e, request());
        assertThat(r.getStatusCode().value()).isEqualTo(429);
        assertThat(r.getBody().message()).isEqualTo("시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.");
        assertThat(r.getHeaders().getFirst("Retry-After")).isEqualTo("42");
    }
}
