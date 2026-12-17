package com.soloproject.backend.account.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.text.Normalizer;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * PY Y1 닉네임 정규화·검증 단위 테스트 (SPEC §11.2, 설계 §5.2·§10.1). Spring·DB 없음. 기대값은 설계 문서의 처리 순서·예시·문구표다.
 */
class NicknamePolicyY1UnitTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    private static String ok(String raw) {
        NicknamePolicy.Result r = NicknamePolicy.evaluate(raw);
        assertThat(r.valid()).as("[" + raw + "] → " + r.reason()).isTrue();
        return r.value();
    }

    private static String reason(String raw) {
        NicknamePolicy.Result r = NicknamePolicy.evaluate(raw);
        assertThat(r.valid()).as("[" + raw + "]").isFalse();
        return r.reason();
    }

    // ------------------------------------------------------------------ 1. 타입

    @Test
    void onlyJsonStringOrNullIsAccepted() {
        assertThat(NicknamePolicy.evaluate((JsonNode) null).value()).isNull();                 // 필드 없음
        assertThat(NicknamePolicy.evaluate(F.nullNode()).valid()).isTrue();
        assertThat(NicknamePolicy.evaluate(F.nullNode()).value()).isNull();
        assertThat(NicknamePolicy.evaluate(F.stringNode("핀플래너")).value()).isEqualTo("핀플래너");
        for (JsonNode bad : List.of(F.numberNode(12), F.numberNode(1.5), F.booleanNode(true), F.booleanNode(false),
                F.objectNode(), F.arrayNode(), MAPPER.readTree("[\"ab\"]"), MAPPER.readTree("{\"v\":\"ab\"}"))) {
            NicknamePolicy.Result r = NicknamePolicy.evaluate(bad);
            assertThat(r.valid()).as(bad.toString()).isFalse();
            assertThat(r.reason()).as(bad.toString()).isEqualTo(NicknamePolicy.REASON_NOT_STRING);
        }
    }

    // ------------------------------------------------------------------ 2~4. NFC·앞뒤 공백·빈 값

    @Test
    void decomposedHangulIsNormalizedToNfcBeforeLengthAndStorage() {
        String nfd = Normalizer.normalize("핀플래너", Normalizer.Form.NFD);
        assertThat(nfd.codePointCount(0, nfd.length())).isGreaterThan(4);       // 분해형은 자모 코드 포인트가 더 많다
        assertThat(ok(nfd)).isEqualTo("핀플래너");
        assertThat(Normalizer.isNormalized(ok(nfd), Normalizer.Form.NFC)).isTrue();
        // 분해형 12자(코드 포인트는 12보다 많음)도 NFC 기준 12자면 통과
        String twelve = "가".repeat(12);
        assertThat(ok(Normalizer.normalize(twelve, Normalizer.Form.NFD))).isEqualTo(twelve);
    }

    @Test
    void leadingAndTrailingWhitespaceIsStrippedIncludingFullWidthSpace() {
        assertThat(ok("  핀플래너  ")).isEqualTo("핀플래너");
        assertThat(ok("\t핀플래너\n")).isEqualTo("핀플래너");
        assertThat(ok("　핀플래너　")).isEqualTo("핀플래너");          // 전각 공백
        assertThat(ok(" ab ")).isEqualTo("ab");
    }

    @Test
    void emptyOrBlankBecomesNull() {
        assertThat(ok(null)).isNull();
        assertThat(ok("")).isNull();
        assertThat(ok("   ")).isNull();
        assertThat(ok("　\t\n")).isNull();
        assertThat(NicknamePolicy.evaluate(F.stringNode("  ")).value()).isNull();
    }

    // ------------------------------------------------------------------ 5. 내부 공백

    @ParameterizedTest
    @ValueSource(strings = {"핀 플래너", "a b", "가\t나", "가\n나", "가　나", "가 나", " 가나"})
    void internalWhitespaceIsRejected(String raw) {
        assertThat(reason(raw)).isEqualTo(NicknamePolicy.REASON_SPACES);
    }

    // ------------------------------------------------------------------ 6. 길이 (코드 포인트)

    @Test
    void lengthBoundariesAreCountedInCodePoints() {
        assertThat(reason("가")).isEqualTo(NicknamePolicy.REASON_LENGTH);                 // 1
        assertThat(reason("a")).isEqualTo(NicknamePolicy.REASON_LENGTH);
        assertThat(ok("가나")).isEqualTo("가나");                                          // 2
        assertThat(ok("ab")).isEqualTo("ab");
        assertThat(ok("가".repeat(12))).isEqualTo("가".repeat(12));                         // 12
        assertThat(ok("a".repeat(12))).isEqualTo("a".repeat(12));
        assertThat(reason("가".repeat(13))).isEqualTo(NicknamePolicy.REASON_LENGTH);      // 13
        assertThat(reason("a".repeat(13))).isEqualTo(NicknamePolicy.REASON_LENGTH);
        assertThat(ok("  " + "a".repeat(12) + "  ")).hasSize(12);                          // 앞뒤 공백 제거 뒤 길이
    }

    // ------------------------------------------------------------------ 7. 허용 문자

    @Test
    void onlyHangulSyllablesAsciiLettersDigitsUnderscoreAndHyphenAreAllowed() {
        assertThat(ok("a_b-1")).isEqualTo("a_b-1");
        assertThat(ok("Kim_01")).isEqualTo("Kim_01");
        assertThat(ok("가나다-ABC_123")).isEqualTo("가나다-ABC_123");
        assertThat(ok("__")).isEqualTo("__");
        assertThat(ok("12")).isEqualTo("12");
        for (String bad : new String[] {"ㄱㄴ", "가ㅏ", "ａｂ", "ab!", "a.b", "a@b", "😀😀", "a😀", "가\u0000나", "é가", "漢字", "あい", "a/b"}) {
            assertThat(reason(bad)).as(bad).isEqualTo(NicknamePolicy.REASON_CHARS);
        }
        // 서로게이트 쌍(이모지)은 코드 포인트 하나로 센다: 길이 통과 후 허용 문자에서 거부
        assertThat("😀😀".codePointCount(0, 4)).isEqualTo(2);
    }

    // ------------------------------------------------------------------ 8. 예약어 9개 (설계 §10.1 예시)

    @Test
    void theReservedListHasExactlyNineWords() {
        assertThat(ReservedNicknames.ALL).containsExactly("관리자", "운영자", "시스템", "핀스코프", "FinScope", "admin", "administrator",
                "system", "operator");
    }

    @ParameterizedTest
    @ValueSource(strings = {"관리자", "김관리자", "관리자님", "관리자kim", "운영자", "운영자123", "시스템", "시스템_01", "핀스코프", "핀스코프_01",
            "FinScope", "finscope", "FINSCOPE", "finscope_adm", "fin_admin", "FinScope2", "admin", "Admin01", "ADMIN", "admin-kim",
            "system", "SYSTEM", "sys_system", "operator", "operator-1", "Operator"})
    void reservedWordsAreBlocked(String raw) {
        assertThat(reason(raw)).isEqualTo(NicknamePolicy.REASON_RESERVED);
    }

    /**
     * 설계 §10.1 거부 예시 중 12자를 넘는 값(finscope_admin 14자·administrator 13자)은 처리 순서(길이 → 문자 → 예약어)대로 길이 사유로 먼저
     * 거부된다. 예약어 토큰 규칙 자체는 {@link ReservedNicknames#isReserved}로 확인한다(administrator는 13자라 정책 단계에서 예약어 사유로 나올 수 없다).
     */
    @Test
    void reservedExamplesLongerThanTwelveAreRejectedByLengthFirst() {
        for (String raw : new String[] {"finscope_admin", "administrator", "Administrator_1"}) {
            assertThat(reason(raw)).as(raw).isEqualTo(NicknamePolicy.REASON_LENGTH);
            assertThat(ReservedNicknames.isReserved(raw)).as(raw).isTrue();
        }
        assertThat(ReservedNicknames.isReserved("administrators")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"시스템공학도", "핀스코프팬", "finscopefan", "badminton", "adminkim", "systematic", "cooperator", "관리", "운영",
            "시스", "핀스", "adm1n", "operators", "administer", "김운영", "운영진"})
    void substringsAndLookAlikesAreNotOverBlocked(String raw) {
        assertThat(ok(raw)).isEqualTo(raw);
    }

    @Test
    void tokensSplitOnSeparatorsDigitsAndScriptChanges() {
        assertThat(ReservedNicknames.tokens("FinScope_Admin01")).containsExactly("finscope", "admin");
        assertThat(ReservedNicknames.tokens("관리자kim")).containsExactly("관리자", "kim");
        assertThat(ReservedNicknames.tokens("a-b_c1d")).containsExactly("a", "b", "c", "d");
        assertThat(ReservedNicknames.tokens("핀스코프2fan")).containsExactly("핀스코프", "fan");
    }

    // ------------------------------------------------------------------ 처리 순서·문구

    @Test
    void theFirstFailingStepWins() {
        assertThat(reason("a b c d e f g h")).isEqualTo(NicknamePolicy.REASON_SPACES);         // 공백이 길이보다 먼저
        assertThat(reason("a!".repeat(7))).isEqualTo(NicknamePolicy.REASON_LENGTH);            // 길이가 문자보다 먼저
        assertThat(reason("관리자!")).isEqualTo(NicknamePolicy.REASON_CHARS);                  // 문자가 예약어보다 먼저
        assertThat(reason("관 리자")).isEqualTo(NicknamePolicy.REASON_SPACES);
    }

    @Test
    void errorsHaveTheConfirmedKindsAndKoreanMessagesWithoutTheInput() {
        assertError(NicknamePolicy.REASON_MISSING, InputErrorKind.REQUIRED, "변경할 닉네임을 입력해 주세요.");
        assertError(NicknamePolicy.REASON_NOT_STRING, InputErrorKind.FORMAT, "닉네임을 올바른 형식으로 입력해 주세요.");
        assertError(NicknamePolicy.REASON_SPACES, InputErrorKind.FORMAT, "닉네임 중간에는 공백을 사용할 수 없습니다.");
        assertError(NicknamePolicy.REASON_LENGTH, InputErrorKind.RANGE, "닉네임은 2~12자로 입력해 주세요.");
        assertError(NicknamePolicy.REASON_CHARS, InputErrorKind.FORMAT, "닉네임에는 한글, 영문, 숫자, 밑줄(_), 하이픈(-)만 사용할 수 있습니다.");
        assertError(NicknamePolicy.REASON_RESERVED, InputErrorKind.UNSUPPORTED_VALUE, "사용할 수 없는 닉네임입니다. 다른 닉네임을 입력해 주세요.");
        FieldErrorDetail e = NicknamePolicy.evaluate("관리자").error("nickname");
        assertThat(e.message()).doesNotContain("관리자");
        assertThat(e.reason()).isEqualTo("is reserved");
    }

    private static void assertError(String reason, InputErrorKind kind, String message) {
        FieldErrorDetail e = NicknamePolicy.error("nickname", reason);
        assertThat(e.field()).isEqualTo("nickname");
        assertThat(e.reason()).isEqualTo(reason);
        assertThat(e.kind()).isEqualTo(kind);
        assertThat(e.message()).isEqualTo(message);
    }
}
