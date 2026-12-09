package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.soloproject.backend.auth.dto.LoginRequest;
import com.soloproject.backend.auth.dto.SignupRequest;
import com.soloproject.backend.global.config.SecurityConfig;
import com.soloproject.backend.global.validation.Utf8MaxBytes;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * 회원가입 비밀번호 정책 (2026-12-03 P6-7d 개선 WU-A 보완, 사용자 승인 계약 변경). Spring 컨텍스트·DB 없이 실제 Bean Validation과
 * 운영과 같은 강도의 BCrypt로 확인한다.
 * <ul>
 *   <li>8~20자, 영문 대소문자·숫자·공백 제외 출력 가능한 ASCII 특수문자만. 문자 조합 강제 없음.</li>
 *   <li>대소문자 구분, 값 변환 없음. UTF-8 72바이트 내부 안전장치 유지.</li>
 *   <li>로그인 검증(필수만)은 바뀌지 않고 이전 정책의 비밀번호 해시도 그대로 인증된다.</li>
 * </ul>
 */
class SignupPasswordPolicyTest {

    private static final ValidatorFactory FACTORY = Validation.buildDefaultValidatorFactory();
    private static final Validator VALIDATOR = FACTORY.getValidator();
    private static final PasswordEncoder BCRYPT = new BCryptPasswordEncoder(SecurityConfig.BCRYPT_STRENGTH);

    @AfterAll
    static void close() {
        FACTORY.close();
    }

    /** 비밀번호 필드 위반의 기계 판독용 사유 집합 */
    private static Set<String> signupReasons(String password) {
        return VALIDATOR.validate(new SignupRequest("user@example.com", password)).stream()
                .filter(v -> v.getPropertyPath().toString().equals("password"))
                .map(ConstraintViolation::getMessage).collect(Collectors.toSet());
    }

    @Test
    void anyCombinationWithinLengthAndAllowedCharactersIsAccepted() {
        for (String ok : List.of("abcdefgh", "ABCDEFGH", "12345678", "!@#$%^&*", "abc12345", "Abc12345", "Ab1!Ab1!",
                "AbCdEfGh", "p@ss-w0rd_~", "a".repeat(20), "Z".repeat(8), "9".repeat(20), "Passw0rd!demo")) {
            assertThat(signupReasons(ok)).as(ok).isEmpty();
        }
    }

    @Test
    void everyPrintableAsciiCharacterExceptSpaceIsAllowed() {
        for (char c = 0x21; c <= 0x7E; c++) {
            assertThat(signupReasons(String.valueOf(c).repeat(8))).as("char 0x%02X", (int) c).isEmpty();
        }
        assertThat(signupReasons(" ".repeat(8))).as("space").isNotEmpty();
        assertThat(signupReasons(String.valueOf((char) 0x7F).repeat(8))).as("DEL").isNotEmpty();
    }

    @Test
    void lengthBoundariesAreEightToTwenty() {
        assertThat(signupReasons("a".repeat(7))).containsExactly("must be at least 8 characters");
        assertThat(signupReasons("a".repeat(8))).isEmpty();
        assertThat(signupReasons("a".repeat(20))).isEmpty();
        assertThat(signupReasons("a".repeat(21))).containsExactly("must be at most 20 characters");
        assertThat(signupReasons("")).containsExactly("must be at least 8 characters");
    }

    @Test
    void disallowedCharactersAreRejected() {
        String chars = "must contain only ASCII letters, digits and symbols without spaces";
        for (String bad : List.of("abcdefg가", "abcdefg😀", "abc defg", "abc\tdefg", "abc\ndefg", "abc\rdefg",
                "abcdefgé", "abcdefg ", "abcdefg　", "abcdefgａ", "abcdefg\u0000", " abcdefgh", "abcdefgh ")) {
            assertThat(signupReasons(bad)).as(bad.codePoints().mapToObj(Integer::toHexString).toList().toString())
                    .contains(chars);
        }
    }

    @Test
    void missingPasswordIsRequired() {
        assertThat(signupReasons(null)).containsExactly("must not be null");
    }

    /** 공백이 앞뒤에 있어도 잘라 내지 않고 거부한다(값 변환 없음). 대소문자도 바꾸지 않는다 */
    @Test
    void passwordIsNotTrimmedOrCaseNormalized() {
        SignupRequest r = new SignupRequest("user@example.com", "Password123");
        assertThat(r.password()).isEqualTo("Password123");
        assertThat(signupReasons(" Password123")).isNotEmpty();
    }

    @Test
    void bcryptIsCaseSensitive() {
        String hash = BCRYPT.encode("Password123");
        assertThat(BCRYPT.matches("Password123", hash)).isTrue();
        assertThat(BCRYPT.matches("password123", hash)).isFalse();
        assertThat(BCRYPT.matches("PASSWORD123", hash)).isFalse();
    }

    /** 이전 정책으로 저장된 해시(한글·20자 초과·공백 포함)는 로그인 검증을 통과하고 BCrypt로 인증된다 */
    @Test
    void legacyPasswordsStillPassLoginValidationAndMatch() {
        for (String legacy : List.of("가".repeat(24), "Legacy-password-longer-than-20", "pass word 123", "short")) {
            assertThat(VALIDATOR.validate(new LoginRequest("user@example.com", legacy))).as(legacy).isEmpty();
            assertThat(BCRYPT.matches(legacy, BCRYPT.encode(legacy))).as(legacy).isTrue();
        }
    }

    @Test
    void loginValidationIsUnchangedAndOnlyRequiresAPassword() {
        assertThat(VALIDATOR.validate(new LoginRequest("user@example.com", "a".repeat(100)))).isEmpty();
        assertThat(VALIDATOR.validate(new LoginRequest("user@example.com", "1"))).isEmpty();
        assertThat(VALIDATOR.validate(new LoginRequest("user@example.com", null)))
                .extracting(ConstraintViolation::getMessage).containsExactly("must not be null");
    }

    /** BCrypt 입력 한도 안전장치(@Utf8MaxBytes(72))와 BCrypt 강도는 그대로다 */
    @Test
    void internalBcryptSafetyNetIsKept() throws Exception {
        Utf8MaxBytes bytes = SignupRequest.class.getDeclaredField("password").getAnnotation(Utf8MaxBytes.class);
        assertThat(bytes).isNotNull();
        assertThat(bytes.value()).isEqualTo(72);
        assertThat(SecurityConfig.BCRYPT_STRENGTH).isEqualTo(10);
        assertThat(SignupRequest.PASSWORD_MIN_LENGTH).isEqualTo(8);
        assertThat(SignupRequest.PASSWORD_MAX_LENGTH).isEqualTo(20);
    }

    @Test
    void toStringNeverShowsThePassword() {
        assertThat(new SignupRequest("user@example.com", "Secret-123").toString()).doesNotContain("Secret-123");
        assertThat(new LoginRequest("user@example.com", "Secret-123").toString()).doesNotContain("Secret-123");
    }
}
