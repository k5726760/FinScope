package com.soloproject.backend.account.profile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;

import tools.jackson.databind.json.JsonMapper;

/** PY Y1 {@code PATCH /api/v1/me} 본문 해석 (API §10.1, 설계 §5.3). 누락과 null을 구분하고 다른 필드는 거부한다. Spring·DB 없음 */
class NicknamePatchY1UnitTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static NicknamePatch parse(String json) {
        return NicknamePatch.parse(MAPPER.readTree(json));
    }

    private static ApiException fail(String json) {
        ApiException e = catchThrowableOfType(ApiException.class, () -> parse(json));
        assertThat(e).as(json).isNotNull();
        assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
        return e;
    }

    @Test
    void presentValuesAreNormalizedAndNullOrBlankClears() {
        assertThat(parse("{\"nickname\":\"  핀플래너  \"}").value()).isEqualTo("핀플래너");
        assertThat(parse("{\"nickname\":null}").value()).isNull();
        assertThat(parse("{\"nickname\":\"\"}").value()).isNull();
        assertThat(parse("{\"nickname\":\"   \"}").value()).isNull();
    }

    @Test
    void aMissingNicknameIs400MustBePresent() {
        ApiException e = fail("{}");
        assertThat(e.errors()).singleElement().satisfies(f -> {
            assertThat(f.field()).isEqualTo("nickname");
            assertThat(f.reason()).isEqualTo("must be present");
            assertThat(f.kind()).isEqualTo(InputErrorKind.REQUIRED);
            assertThat(f.message()).isEqualTo("변경할 닉네임 정보를 보내 주세요.");
        });
        assertThat(e.getMessage()).isEqualTo(InputErrorKind.REQUIRED.topMessage());
    }

    @Test
    void unknownFieldsAreRejectedLikeStrictDtosAndCollectedWithOtherErrors() {
        ApiException e = fail("{\"nickname\":\"핀플래너\",\"email\":\"x@example.com\"}");
        assertThat(e.errors()).singleElement().satisfies(f -> {
            assertThat(f.field()).isEqualTo("email");
            assertThat(f.reason()).isEqualTo("unknown or not allowed field");
            assertThat(f.kind()).isEqualTo(InputErrorKind.UNSUPPORTED_FIELD);
            assertThat(f.message()).isEqualTo("이 요청에서 지원하지 않는 입력 항목입니다.");
        });
        ApiException both = fail("{\"profileVersion\":3,\"role\":\"ROLE_ADMIN\"}");
        assertThat(both.errors()).extracting(FieldErrorDetail::field).containsExactlyInAnyOrder("profileVersion", "role", "nickname");
        ApiException invalidAndUnknown = fail("{\"nickname\":\"a\",\"x\":1}");
        assertThat(invalidAndUnknown.errors()).extracting(FieldErrorDetail::reason)
                .containsExactlyInAnyOrder("unknown or not allowed field", "must be between 2 and 12 characters");
    }

    @Test
    void wrongTypesAndRuleViolationsAre400() {
        for (String v : new String[] {"12", "true", "{}", "[]", "[\"ab\"]"}) {
            assertThat(fail("{\"nickname\":" + v + "}").errors()).singleElement()
                    .satisfies(f -> assertThat(f.reason()).isEqualTo("must be a string"));
        }
        assertThat(fail("{\"nickname\":\"a b\"}").errors().get(0).reason()).isEqualTo("must not contain spaces");
        assertThat(fail("{\"nickname\":\"a\"}").errors().get(0).reason()).isEqualTo("must be between 2 and 12 characters");
        assertThat(fail("{\"nickname\":\"a!\"}").errors().get(0).reason()).isEqualTo("must contain only Korean, letters, digits, '_' or '-'");
        assertThat(fail("{\"nickname\":\"핀스코프\"}").errors().get(0).reason()).isEqualTo("is reserved");
    }

    @Test
    void aNonObjectBodyIs400() {
        for (String body : new String[] {"[]", "\"핀플래너\"", "null", "1"}) {
            assertThat(fail(body).errors()).singleElement().satisfies(f -> {
                assertThat(f.field()).isEqualTo("body");
                assertThat(f.reason()).isEqualTo("must be a JSON object");
            });
        }
    }

    @Test
    void toStringDoesNotContainTheNickname() {
        assertThat(parse("{\"nickname\":\"핀플래너\"}").toString()).doesNotContain("핀플래너");
    }
}
