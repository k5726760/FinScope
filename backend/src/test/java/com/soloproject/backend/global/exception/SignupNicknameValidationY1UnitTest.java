package com.soloproject.backend.global.exception;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.auth.dto.SignupRequest;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * PY Y1 회원가입 선택 닉네임 (SPEC §11.2, API §2.4, 설계 §5.3). 실제 Jackson 역직렬화(JSON 값 그대로)와 실제 Bean Validation·분류기로
 * 확인한다. Spring·DB 없음. 필수 입력은 이메일·비밀번호 그대로이고 닉네임 오류는 다른 필드 오류와 함께 나온다.
 */
class SignupNicknameValidationY1UnitTest {

    private static final ValidatorFactory FACTORY = Validation.buildDefaultValidatorFactory();
    private static final Validator VALIDATOR = FACTORY.getValidator();
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String OK = "\"email\":\"y1@example.com\",\"password\":\"Passw0rd!demo\"";

    @AfterAll
    static void close() {
        FACTORY.close();
    }

    private static SignupRequest read(String extra) {
        return MAPPER.readValue("{" + OK + (extra.isEmpty() ? "" : "," + extra) + "}", SignupRequest.class);
    }

    private static List<FieldErrorDetail> classify(SignupRequest r) {
        Set<ConstraintViolation<SignupRequest>> vs = VALIDATOR.validate(r);
        return vs.stream().map(v -> InputErrorClassifier.fromViolation(SignupRequest.class, v.getPropertyPath().toString(), v,
                v.getMessage())).toList();
    }

    @Test
    void missingNullOrBlankNicknameMeansNotRegistered() {
        for (String extra : new String[] {"", "\"nickname\":null", "\"nickname\":\"\"", "\"nickname\":\"   \""}) {
            SignupRequest r = read(extra);
            assertThat(classify(r)).as(extra).isEmpty();
            assertThat(r.normalizedNickname()).as(extra).isNull();
        }
        assertThat(new SignupRequest("y1@example.com", "Passw0rd!demo").normalizedNickname()).isNull();
    }

    @Test
    void aValidNicknameIsNormalizedForStorage() {
        SignupRequest r = read("\"nickname\":\"  핀플래너  \"");
        assertThat(classify(r)).isEmpty();
        assertThat(r.normalizedNickname()).isEqualTo("핀플래너");
        assertThat(r.toString()).doesNotContain("핀플래너").doesNotContain("Passw0rd");
    }

    @Test
    void ruleViolationsAndWrongTypesGetTheConfirmedReasonKindAndMessage() {
        assertOne("\"nickname\":\"a\"", "must be between 2 and 12 characters", InputErrorKind.RANGE, "닉네임은 2~12자로 입력해 주세요.");
        assertOne("\"nickname\":\"a b\"", "must not contain spaces", InputErrorKind.FORMAT, "닉네임 중간에는 공백을 사용할 수 없습니다.");
        assertOne("\"nickname\":\"ab!\"", "must contain only Korean, letters, digits, '_' or '-'", InputErrorKind.FORMAT,
                "닉네임에는 한글, 영문, 숫자, 밑줄(_), 하이픈(-)만 사용할 수 있습니다.");
        assertOne("\"nickname\":\"Admin01\"", "is reserved", InputErrorKind.UNSUPPORTED_VALUE, "사용할 수 없는 닉네임입니다. 다른 닉네임을 입력해 주세요.");
        for (String v : new String[] {"12", "true", "{}", "[\"ab\"]"}) {      // 문자열로 바꿔 받지 않는다
            assertOne("\"nickname\":" + v, "must be a string", InputErrorKind.FORMAT, "닉네임을 올바른 형식으로 입력해 주세요.");
        }
    }

    @Test
    void nicknameErrorsComeTogetherWithOtherFieldErrors() {
        SignupRequest r = MAPPER.readValue("{\"email\":\"not-an-email\",\"password\":\"short\",\"nickname\":\"관리자\"}", SignupRequest.class);
        assertThat(classify(r)).extracting(FieldErrorDetail::field).containsExactlyInAnyOrder("email", "password", "nickname");
    }

    private static void assertOne(String extra, String reason, InputErrorKind kind, String message) {
        List<FieldErrorDetail> errors = classify(read(extra));
        assertThat(errors).as(extra).singleElement().satisfies(e -> {
            assertThat(e.field()).isEqualTo("nickname");
            assertThat(e.reason()).isEqualTo(reason);
            assertThat(e.kind()).isEqualTo(kind);
            assertThat(e.message()).isEqualTo(message);
        });
    }
}
