package com.soloproject.backend.global.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorResponse;
import com.soloproject.backend.global.error.ErrorResponseFactory;
import com.soloproject.backend.global.web.RequestIdFilter;
import com.soloproject.backend.profile.dto.ProfileRequest;
import com.soloproject.backend.runway.RunwayAssumptions;
import com.soloproject.backend.transaction.PatchFields;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.validation.DirectFieldBindingResult;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.databind.json.JsonMapper;

/**
 * WU-A 오류 응답 (2026-12-03 P6-7d 개선): 실제 {@link GlobalExceptionHandler}를 Spring 컨텍스트·DB 없이 호출해 최상위 문구,
 * errors[].message, 기존 code·reason·상태·traceId 유지, 내부 정보 미노출을 확인한다.
 */
class GlobalExceptionHandlerInputErrorTest {

    private static final String TRACE = "trace-wu-a-1";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final LocalValidatorFactoryBean VALIDATOR = validator();

    private final GlobalExceptionHandler handler =
            new GlobalExceptionHandler(new ErrorResponseFactory(Clock.fixed(Instant.parse("2026-12-03T00:00:00Z"), ZoneOffset.UTC)));

    private static LocalValidatorFactoryBean validator() {
        LocalValidatorFactoryBean v = new LocalValidatorFactoryBean();
        v.afterPropertiesSet();
        return v;
    }

    @AfterAll
    static void close() {
        VALIDATOR.close();
    }

    private static MockHttpServletRequest request() {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setAttribute(RequestIdFilter.ATTRIBUTE, TRACE);
        return r;
    }

    /** 응답 본문 JSON (직렬화 결과로 kind 미노출·내부 정보 미노출을 본다) */
    private static String json(ResponseEntity<ErrorResponse> r) {
        return MAPPER.writeValueAsString(r.getBody());
    }

    private static void assertCommon(ResponseEntity<ErrorResponse> r) {
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(r.getBody().code()).isEqualTo("INVALID_REQUEST");
        assertThat(r.getBody().traceId()).isEqualTo(TRACE);
        String body = json(r);
        assertThat(body).doesNotContain("\"kind\"", "Exception", "jackson", "java.", "at com.", "Long");
    }

    @SuppressWarnings("unused")
    private void target(ProfileRequest body, int limit) {
    }

    private static MethodParameter param(int index) throws NoSuchMethodException {
        Method m = GlobalExceptionHandlerInputErrorTest.class.getDeclaredMethod("target", ProfileRequest.class, int.class);
        return new MethodParameter(m, index);
    }

    private ResponseEntity<ErrorResponse> beanValidation(ProfileRequest dto) throws Exception {
        DirectFieldBindingResult br = new DirectFieldBindingResult(dto, "profileRequest");
        VALIDATOR.validate(dto, br);
        assertThat(br.hasErrors()).isTrue();
        return handler.handleValidation(new MethodArgumentNotValidException(param(0), br), request());
    }

    private ResponseEntity<ErrorResponse> unreadable(String json) {
        Throwable cause = catchThrowable(() -> MAPPER.readValue(json, ProfileRequest.class));
        return handler.handleUnreadable(new HttpMessageNotReadableException("unreadable", cause,
                new MockHttpInputMessage(new byte[0])), request());
    }

    @Test
    void realJsonSyntaxErrorKeepsTheExistingMessageWithoutErrors() {
        ResponseEntity<ErrorResponse> r = unreadable("{\"currentBalance\":");
        assertCommon(r);
        assertThat(r.getBody().message()).isEqualTo("요청 본문을 읽을 수 없습니다.");
        assertThat(r.getBody().errors()).isNull();
        assertThat(json(r)).doesNotContain("\"errors\"");
    }

    @Test
    void amountFormatErrorNowNamesTheFieldWithAKoreanFieldMessage() {
        ResponseEntity<ErrorResponse> r = unreadable(
                "{\"currentBalance\":1,\"balanceAsOf\":\"2019-10-01\",\"payCycle\":\"MONTHLY\",\"payAmount\":3200000.5,\"payday\":25}");
        assertCommon(r);
        assertThat(r.getBody().message()).isEqualTo("입력 형식이 올바르지 않습니다.");
        ErrorResponse.FieldErrorDetail e = r.getBody().errors().getFirst();
        assertThat(e.field()).isEqualTo("payAmount");
        assertThat(e.reason()).isEqualTo("must be an integer between 0 and 999999999999");
        assertThat(e.message()).isEqualTo("회당 급여 금액은 따옴표·소수점·지수 표기 없이 숫자만 입력해 주세요. (예: 3200000)");
        assertThat(json(r)).doesNotContain("3200000.5");
    }

    @Test
    void longOverflowIsARangeError() {
        ResponseEntity<ErrorResponse> r = unreadable(
                "{\"currentBalance\":99999999999999999999999,\"balanceAsOf\":\"2019-10-01\",\"payCycle\":\"MONTHLY\",\"payAmount\":1,\"payday\":25}");
        assertCommon(r);
        assertThat(r.getBody().message()).isEqualTo("입력값이 허용 범위를 벗어났습니다.");
        assertThat(r.getBody().errors().getFirst().message()).isEqualTo("현재 잔액은 0원 이상 999,999,999,999원 이하로 입력해 주세요.");
        assertThat(json(r)).doesNotContain("99999999999999999999999");
    }

    @Test
    void beanRangeErrorExampleFromTheApprovedContract() throws Exception {
        ResponseEntity<ErrorResponse> r = beanValidation(
                new ProfileRequest(1L, LocalDate.of(2019, 10, 1), "MONTHLY", 1_000_000_000_000L, 25, null, 0L));
        assertCommon(r);
        assertThat(r.getBody().message()).isEqualTo("입력값이 허용 범위를 벗어났습니다.");
        ErrorResponse.FieldErrorDetail e = r.getBody().errors().getFirst();
        assertThat(e.field()).isEqualTo("payAmount");
        assertThat(e.reason()).isEqualTo("must be less than or equal to 999999999999");
        assertThat(e.message()).isEqualTo("회당 급여 금액은 0원 이상 999,999,999,999원 이하로 입력해 주세요.");
        assertThat(json(r)).contains("\"field\":\"payAmount\"", "\"reason\":\"must be less than or equal to 999999999999\"",
                "\"message\":\"회당 급여 금액은 0원 이상 999,999,999,999원 이하로 입력해 주세요.\"");
    }

    @Test
    void requiredAndUnsupportedValueAndMixedTopMessages() throws Exception {
        ResponseEntity<ErrorResponse> required = beanValidation(
                new ProfileRequest(null, LocalDate.of(2019, 10, 1), "MONTHLY", null, 25, null, 0L));
        assertThat(required.getBody().message()).isEqualTo("필수 입력값이 누락되었습니다. 다시 입력해 주세요.");
        assertThat(required.getBody().errors()).hasSize(2)
                .allSatisfy(e -> assertThat(e.message()).endsWith("입력해 주세요."));

        ResponseEntity<ErrorResponse> value = beanValidation(
                new ProfileRequest(1L, LocalDate.of(2019, 10, 1), "YEARLY", 1L, 25, null, 0L));
        assertThat(value.getBody().message()).isEqualTo("지원하지 않는 입력값입니다.");

        ResponseEntity<ErrorResponse> mixed = beanValidation(
                new ProfileRequest(null, LocalDate.of(2019, 10, 1), "YEARLY", 1_000_000_000_000L, 25, null, 0L));
        assertThat(mixed.getBody().message()).isEqualTo("입력값을 확인해 주세요.");
        assertThat(mixed.getBody().errors()).hasSize(3).allSatisfy(e -> assertThat(e.message()).isNotBlank());
    }

    @Test
    void jsonNodeParserErrorsUseTheSameKindsAndKeepTheirReasons() {
        ApiException unknown = (ApiException) catchThrowable(() -> RunwayAssumptions.parse(MAPPER.readTree("{\"targetSavings\":0}")));
        ResponseEntity<ErrorResponse> r = handler.handleApi(unknown, request());
        assertCommon(r);
        assertThat(r.getBody().message()).isEqualTo("지원하지 않는 입력 항목입니다.");
        assertThat(r.getBody().errors().getFirst().reason()).isEqualTo("unknown or not allowed field");
        assertThat(r.getBody().errors().getFirst().message()).isEqualTo("이 요청에서 지원하지 않는 입력 항목입니다.");

        ApiException decimal = (ApiException) catchThrowable(() -> RunwayAssumptions.parse(MAPPER.readTree("{\"currentBalance\":1000000.5}")));
        ResponseEntity<ErrorResponse> d = handler.handleApi(decimal, request());
        assertThat(d.getBody().message()).isEqualTo("입력 형식이 올바르지 않습니다.");
        assertThat(d.getBody().errors().getFirst().reason()).isEqualTo("must be an integer between 0 and 999999999999");
        assertThat(d.getBody().errors().getFirst().message()).isEqualTo("현재 잔액은 따옴표·소수점·지수 표기 없이 숫자만 입력해 주세요. (예: 3200000)");

        ApiException range = (ApiException) catchThrowable(() -> RunwayAssumptions.parse(MAPPER.readTree("{\"payAmount\":-1}")));
        assertThat(handler.handleApi(range, request()).getBody().message()).isEqualTo("입력값이 허용 범위를 벗어났습니다.");

        ApiException mixed = (ApiException) catchThrowable(() -> RunwayAssumptions.parse(
                MAPPER.readTree("{\"targetSavings\":0,\"currentBalance\":1.5}")));
        assertThat(handler.handleApi(mixed, request()).getBody().message()).isEqualTo("입력값을 확인해 주세요.");

        ApiException patch = (ApiException) catchThrowable(() -> PatchFields.parse(MAPPER.readTree("{\"amount\":0}")));
        ErrorResponse.FieldErrorDetail p = handler.handleApi(patch, request()).getBody().errors().getFirst();
        assertThat(p.reason()).isEqualTo("must be an integer between 1 and 999999999999");
        assertThat(p.message()).isEqualTo("거래 금액은 1원 이상 999,999,999,999원 이하로 입력해 주세요.");
    }

    @Test
    void headerErrorsKeepTheirExistingMessageAndHaveNoFieldMessage() throws Exception {
        ResponseEntity<ErrorResponse> r = handler.handleMissingHeader(new MissingRequestHeaderException("Idempotency-Key",
                param(0)), request());
        assertCommon(r);
        assertThat(r.getBody().message()).isEqualTo("입력값이 올바르지 않습니다.");
        assertThat(r.getBody().errors()).containsExactly(new ErrorResponse.FieldErrorDetail("Idempotency-Key",
                "required header is missing"));
        assertThat(json(r)).doesNotContain("\"message\":\"Idempotency");
    }

    @Test
    void approvedUploadMessageIsKeptAndReusedAsTheFieldMessage() {
        ApiException e = ApiException.invalidWithFieldMessage("환율은 0보다 큰 숫자로, 정수 8자리·소수 4자리 이내로 입력해 주세요.",
                "exchangeRate", "must be a positive decimal with up to 8 integer and 4 fraction digits");
        ResponseEntity<ErrorResponse> r = handler.handleApi(e, request());
        assertCommon(r);
        assertThat(r.getBody().message()).isEqualTo("환율은 0보다 큰 숫자로, 정수 8자리·소수 4자리 이내로 입력해 주세요.");
        assertThat(r.getBody().errors().getFirst().reason())
                .isEqualTo("must be a positive decimal with up to 8 integer and 4 fraction digits");
        assertThat(r.getBody().errors().getFirst().message()).isEqualTo(r.getBody().message());
    }

    @Test
    void queryTypeMismatchIsAFormatError() throws Exception {
        ResponseEntity<ErrorResponse> r = handler.handleTypeMismatch(new MethodArgumentTypeMismatchException("abc", int.class,
                "limit", param(1), new NumberFormatException("abc")), request());
        assertCommon(r);
        assertThat(r.getBody().message()).isEqualTo("입력 형식이 올바르지 않습니다.");
        assertThat(r.getBody().errors()).extracting(ErrorResponse.FieldErrorDetail::reason).containsExactly("invalid value");
        assertThat(json(r)).doesNotContain("abc");
    }

    @Test
    void unclassifiedErrorsKeepTheGenericTopMessage() {
        ApiException legacy = ApiException.invalid(List.of(new ErrorResponse.FieldErrorDetail("x", "some reason")));
        assertThat(handler.handleApi(legacy, request()).getBody().message()).isEqualTo("입력값이 올바르지 않습니다.");
    }
}
