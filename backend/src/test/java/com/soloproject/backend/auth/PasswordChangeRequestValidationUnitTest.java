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
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.validation.DirectFieldBindingResult;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.bind.MethodArgumentNotValidException;

import com.soloproject.backend.auth.dto.PasswordChangeRequest;
import com.soloproject.backend.auth.dto.SignupRequest;
import com.soloproject.backend.global.config.SecurityConfig;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.error.ErrorResponse;
import com.soloproject.backend.global.error.ErrorResponseFactory;
import com.soloproject.backend.global.exception.GlobalExceptionHandler;
import com.soloproject.backend.global.web.RequestIdFilter;

import tools.jackson.databind.json.JsonMapper;

/**
 * 비밀번호 변경 요청 검증 (PX X3, API §9.2·§2.4, 2026-12-10 사용자 확정) — 단위, Spring 컨텍스트·DB 없음. 실제 Bean Validation·실제
 * {@link GlobalExceptionHandler}·운영과 같은 강도의 BCrypt로 확인한다.
 * <ul>
 *   <li>newPassword: 회원가입과 같은 규칙(8~20자, 공백 제외 출력 가능한 ASCII, UTF-8 72바이트), 문구는 "새 비밀번호는 …"</li>
 *   <li>currentPassword: 로그인과 같이 필수만. 이전 정책의 비밀번호(한글·20자 초과·공백)와 72바이트 초과 입력도 형식 오류가 아니다</li>
 *   <li>회원가입 문구("비밀번호는 …")는 그대로, 원문은 응답에 나오지 않는다. 알 수 없는 필드 거부는 {@code StrictRequestBodyUnitTest}</li>
 * </ul>
 */
class PasswordChangeRequestValidationUnitTest {

    private static final String TRACE = "trace-x3-validation";
    private static final String CURRENT = "Passw0rd!old";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final LocalValidatorFactoryBean VALIDATOR = validator();
    private static final PasswordEncoder BCRYPT = new BCryptPasswordEncoder(SecurityConfig.BCRYPT_STRENGTH);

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
    private void target(PasswordChangeRequest body) {
    }

    private static MockHttpServletRequest request() {
        MockHttpServletRequest r = new MockHttpServletRequest("PUT", "/api/v1/me/password");
        r.setAttribute(RequestIdFilter.ATTRIBUTE, TRACE);
        return r;
    }

    /** 위반한 필드별 기계 판독용 사유 */
    private static Set<String> reasons(PasswordChangeRequest dto, String field) {
        return VALIDATOR.getValidator().validate(dto).stream()
                .filter(v -> v.getPropertyPath().toString().equals(field))
                .map(jakarta.validation.ConstraintViolation::getMessage).collect(Collectors.toSet());
    }

    private static Set<String> newReasons(String next) {
        return reasons(new PasswordChangeRequest(CURRENT, next), "newPassword");
    }

    /** 실제 핸들러의 400 응답 (@Valid 실패와 같은 경로) */
    private ResponseEntity<ErrorResponse> respond(PasswordChangeRequest dto) throws Exception {
        DirectFieldBindingResult br = new DirectFieldBindingResult(dto, "passwordChangeRequest");
        VALIDATOR.validate(dto, br);
        assertThat(br.hasErrors()).isTrue();
        Method m = PasswordChangeRequestValidationUnitTest.class.getDeclaredMethod("target", PasswordChangeRequest.class);
        return handler.handleValidation(new MethodArgumentNotValidException(new MethodParameter(m, 0), br), request());
    }

    private static List<String> messages(ResponseEntity<ErrorResponse> r, String field) {
        return r.getBody().errors().stream().filter(e -> e.field().equals(field)).map(ErrorResponse.FieldErrorDetail::message)
                .toList();
    }

    // ------------------------------------------------------------------ newPassword: 회원가입과 같은 규칙

    @Test
    void newPasswordLengthBoundariesAreEightToTwenty() {
        assertThat(newReasons("a".repeat(7))).containsExactly("must be at least 8 characters");
        assertThat(newReasons("a".repeat(8))).isEmpty();
        assertThat(newReasons("a".repeat(20))).isEmpty();
        assertThat(newReasons("a".repeat(21))).containsExactly("must be at most 20 characters");
        assertThat(newReasons("")).containsExactly("must be at least 8 characters");
    }

    @Test
    void newPasswordAllowsOnlyPrintableAsciiWithoutSpaces() {
        String chars = "must contain only ASCII letters, digits and symbols without spaces";
        for (String ok : List.of("abcdefgh", "12345678", "!@#$%^&*", "Ab1!Ab1!", "N3w-Passw0rd!", "~".repeat(20))) {
            assertThat(newReasons(ok)).as(ok).isEmpty();
        }
        for (String bad : List.of("abcdefg가", "abc defg", "abc\tdefg", " abcdefgh", "abcdefgh ", "abcdefgé", "abcdefg😀")) {
            assertThat(newReasons(bad)).as(bad.codePoints().mapToObj(Integer::toHexString).toList().toString()).contains(chars);
        }
    }

    @Test
    void newPasswordHasTheSameConstraintsAsSignup() {
        for (String value : List.of("a".repeat(7), "a".repeat(8), "a".repeat(20), "a".repeat(21), "가".repeat(24),
                "abc defg", "Passw0rd!demo", "")) {
            Set<String> signup = VALIDATOR.getValidator().validate(new SignupRequest("user@example.com", value)).stream()
                    .filter(v -> v.getPropertyPath().toString().equals("password"))
                    .map(jakarta.validation.ConstraintViolation::getMessage).collect(Collectors.toSet());
            assertThat(newReasons(value)).as(value).isEqualTo(signup);
        }
    }

    @Test
    void newPasswordMessagesSayNewPasswordAndSignupMessagesAreUnchanged() throws Exception {
        assertThat(messages(respond(new PasswordChangeRequest(CURRENT, "a".repeat(7))), "newPassword"))
                .containsExactly("새 비밀번호는 8자 이상으로 입력해 주세요.");
        assertThat(messages(respond(new PasswordChangeRequest(CURRENT, "a".repeat(21))), "newPassword"))
                .containsExactly("새 비밀번호는 20자 이하로 입력해 주세요.");
        assertThat(messages(respond(new PasswordChangeRequest(CURRENT, "abc defg")), "newPassword"))
                .containsExactly("새 비밀번호는 영문, 숫자, 특수문자만 사용할 수 있습니다.");
        ResponseEntity<ErrorResponse> korean = respond(new PasswordChangeRequest(CURRENT, "가".repeat(25)));   // 75바이트
        assertThat(messages(korean, "newPassword")).contains("새 비밀번호는 영문, 숫자, 특수문자만 사용할 수 있습니다.",
                "새 비밀번호는 20자 이하로 입력해 주세요.", "새 비밀번호는 영문, 숫자, 특수문자를 사용하여 8~20자로 입력해 주세요.");
        assertThat(messages(korean, "newPassword")).allSatisfy(m -> assertThat(m).doesNotContain("72", "바이트"));
        assertThat(messages(respond(new PasswordChangeRequest(CURRENT, null)), "newPassword"))
                .containsExactly("새 비밀번호를 입력해 주세요.");

        ResponseEntity<ErrorResponse> r = respond(new PasswordChangeRequest(CURRENT, "a".repeat(7)));
        assertThat(r.getStatusCode().value()).isEqualTo(400);
        assertThat(r.getBody().code()).isEqualTo("INVALID_REQUEST");
        assertThat(r.getBody().message()).isEqualTo("입력값이 허용 범위를 벗어났습니다.");
        assertThat(r.getBody().traceId()).isEqualTo(TRACE);
        assertThat(r.getBody().errors()).extracting(ErrorResponse.FieldErrorDetail::reason)
                .containsExactly("must be at least 8 characters");

        // 회원가입 문구는 바뀌지 않는다 (같은 핸들러, SignupRequest)
        DirectFieldBindingResult br = new DirectFieldBindingResult(new SignupRequest("user@example.com", "a".repeat(21)),
                "signupRequest");
        VALIDATOR.validate(br.getTarget(), br);
        Method m = PasswordChangeRequestValidationUnitTest.class.getDeclaredMethod("target", PasswordChangeRequest.class);
        ResponseEntity<ErrorResponse> signup =
                handler.handleValidation(new MethodArgumentNotValidException(new MethodParameter(m, 0), br), request());
        assertThat(signup.getBody().errors()).extracting(ErrorResponse.FieldErrorDetail::message)
                .containsExactly("비밀번호는 20자 이하로 입력해 주세요.");
    }

    @Test
    void rejectedPasswordValuesAreNotEchoed() throws Exception {
        String secretNew = "Secret 가나다 Canary";
        ResponseEntity<ErrorResponse> r = respond(new PasswordChangeRequest(null, secretNew));
        String body = MAPPER.writeValueAsString(r.getBody());
        assertThat(body).doesNotContain("Canary", "가나다", "\"kind\"", "Exception", "java.");
    }

    // ------------------------------------------------------------------ currentPassword: 로그인과 같은 입력 계약

    @Test
    void currentPasswordIsRequiredWithTheRequiredMessage() throws Exception {
        assertThat(reasons(new PasswordChangeRequest(null, "N3w-Passw0rd!"), "currentPassword")).containsExactly("must not be null");
        ResponseEntity<ErrorResponse> r = respond(new PasswordChangeRequest(null, "N3w-Passw0rd!"));
        assertThat(messages(r, "currentPassword")).containsExactly("현재 비밀번호를 입력해 주세요.");
        assertThat(r.getBody().message()).isEqualTo("필수 입력값이 누락되었습니다. 다시 입력해 주세요.");
    }

    @Test
    void currentPasswordDoesNotGetTheNewPasswordPolicy() {
        // 이전 정책(한글·20자 초과·공백)과 정책 밖 짧은 값·빈 문자열·72바이트 초과도 형식 오류가 아니다(로그인과 같다)
        for (String legacy : List.of("가".repeat(24), "Legacy-password-longer-than-20", "pass word 123", "short", "",
                "a".repeat(100), "가".repeat(30))) {
            assertThat(reasons(new PasswordChangeRequest(legacy, "N3w-Passw0rd!"), "currentPassword")).as(legacy).isEmpty();
        }
    }

    /**
     * 현재 비밀번호의 경계 입력은 로그인과 같은 {@code PasswordEncoder.matches} 동작을 그대로 따른다(운영 코드 추가 처리 없음).
     * 이 프로젝트가 쓰는 Spring Security BCrypt는 비교할 때 72바이트를 넘는 입력에 예외를 내지 않고 앞 72바이트로 비교한다(BCrypt 한도).
     * 저장된 해시는 모두 72바이트 이하 비밀번호로 만들어졌다(회원가입 @Utf8MaxBytes(72)).
     */
    @Test
    void currentPasswordBoundaryInputsBehaveLikeLogin() {
        String seventyTwo = "a".repeat(72);
        String hash72 = BCRYPT.encode(seventyTwo);
        assertThat(BCRYPT.matches(seventyTwo, hash72)).isTrue();
        assertThat(BCRYPT.matches(seventyTwo + "b", hash72)).isTrue();          // 73바이트: 예외 없이 앞 72바이트로 비교
        assertThat(BCRYPT.matches("a".repeat(71), hash72)).isFalse();
        String korean = "가".repeat(24);                                          // 이전 정책 72바이트
        assertThat(BCRYPT.matches(korean, BCRYPT.encode(korean))).isTrue();
        assertThat(BCRYPT.matches("", BCRYPT.encode(CURRENT))).isFalse();        // 빈 문자열: 불일치(예외 아님)
        assertThat(BCRYPT.matches("가".repeat(30), BCRYPT.encode(CURRENT))).isFalse();   // 90바이트: 불일치(예외 아님)
    }

    // ------------------------------------------------------------------ 오류 코드

    @Test
    void mismatchAndSamePasswordResponsesFollowTheConfirmedContract() {
        ResponseEntity<ErrorResponse> mismatch = handler.handleApi(new ApiException(ErrorCode.CURRENT_PASSWORD_MISMATCH), request());
        assertThat(mismatch.getStatusCode().value()).isEqualTo(400);
        assertThat(mismatch.getBody().code()).isEqualTo("CURRENT_PASSWORD_MISMATCH");
        assertThat(mismatch.getBody().message()).isEqualTo("현재 비밀번호와 일치하지 않습니다. 다시 입력해 주세요.");
        assertThat(mismatch.getBody().errors()).isNull();

        ResponseEntity<ErrorResponse> same = handler.handleApi(ApiException.invalidWithFieldMessage(
                "현재 비밀번호와 다른 비밀번호를 입력해 주세요.", "newPassword", PasswordChangeService.SAME_PASSWORD_REASON), request());
        assertThat(same.getStatusCode().value()).isEqualTo(400);
        assertThat(same.getBody().code()).isEqualTo("INVALID_REQUEST");
        assertThat(same.getBody().message()).isEqualTo("현재 비밀번호와 다른 비밀번호를 입력해 주세요.");
        assertThat(same.getBody().errors()).hasSize(1);
        ErrorResponse.FieldErrorDetail e = same.getBody().errors().getFirst();
        assertThat(e.field()).isEqualTo("newPassword");
        assertThat(e.reason()).isEqualTo("must differ from the current password");
        assertThat(e.message()).isEqualTo("현재 비밀번호와 다른 비밀번호를 입력해 주세요.");
    }
}
