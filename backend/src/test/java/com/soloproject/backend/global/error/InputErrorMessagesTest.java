package com.soloproject.backend.global.error;

import static org.assertj.core.api.Assertions.assertThat;

import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.income.IncomeRequest;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** WU-A 문구표 규칙 (2026-12-03 P6-7d 개선). Spring·DB 없음. */
class InputErrorMessagesTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static FieldErrorDetail k(InputErrorKind kind) {
        return FieldErrorDetail.of("f", "r", kind, "m");
    }

    @Test
    void topMessageFollowsTheApprovedPolicy() {
        assertThat(InputErrorMessages.topMessage(null)).isEqualTo("입력값이 올바르지 않습니다.");
        assertThat(InputErrorMessages.topMessage(List.of())).isEqualTo("입력값이 올바르지 않습니다.");
        assertThat(InputErrorMessages.topMessage(List.of(k(InputErrorKind.FORMAT)))).isEqualTo("입력 형식이 올바르지 않습니다.");
        assertThat(InputErrorMessages.topMessage(List.of(k(InputErrorKind.RANGE), k(InputErrorKind.RANGE))))
                .isEqualTo("입력값이 허용 범위를 벗어났습니다.");
        assertThat(InputErrorMessages.topMessage(List.of(k(InputErrorKind.REQUIRED))))
                .isEqualTo("필수 입력값이 누락되었습니다. 다시 입력해 주세요.");
        assertThat(InputErrorMessages.topMessage(List.of(k(InputErrorKind.UNSUPPORTED_FIELD))))
                .isEqualTo("지원하지 않는 입력 항목입니다.");
        assertThat(InputErrorMessages.topMessage(List.of(k(InputErrorKind.UNSUPPORTED_VALUE))))
                .isEqualTo("지원하지 않는 입력값입니다.");
        assertThat(InputErrorMessages.topMessage(List.of(k(InputErrorKind.FORMAT), k(InputErrorKind.RANGE))))
                .isEqualTo("입력값을 확인해 주세요.");
        // 유형 없는 오류가 섞이면 임의로 분류하지 않고 기존 일반 문구
        assertThat(InputErrorMessages.topMessage(List.of(k(InputErrorKind.FORMAT), new FieldErrorDetail("h", "r"))))
                .isEqualTo("입력값이 올바르지 않습니다.");
        assertThat(InputErrorKind.SYNTAX_MESSAGE).isEqualTo("요청 본문을 읽을 수 없습니다.");
    }

    @Test
    void koreanParticlesAndWonFormatting() {
        assertThat(InputErrorMessages.josa("현재 잔액", "은", "는")).isEqualTo("현재 잔액은");
        assertThat(InputErrorMessages.josa("급여 주기", "은", "는")).isEqualTo("급여 주기는");
        assertThat(InputErrorMessages.josa("이메일", "을", "를")).isEqualTo("이메일을");
        assertThat(InputErrorMessages.josa("비밀번호", "을", "를")).isEqualTo("비밀번호를");
        assertThat(InputErrorMessages.won(999_999_999_999L)).isEqualTo("999,999,999,999원");
        assertThat(InputErrorMessages.won(0)).isEqualTo("0원");
    }

    @Test
    void jsonNodeAmountCheckKeepsTheSameAcceptedSetAndSplitsFormatFromRange() {
        String reason = "must be an integer between 0 and 999999999999";
        for (String ok : List.of("0", "1", "999999999999")) {
            assertThat(InputErrorMessages.amountError("payAmount", MAPPER.readTree(ok), 0, reason)).as(ok).isNull();
        }
        for (String format : List.of("1.5", "100.0", "1e2", "\"100\"", "true", "[]", "{}")) {
            FieldErrorDetail e = InputErrorMessages.amountError("payAmount", MAPPER.readTree(format), 0, reason);
            assertThat(e.kind()).as(format).isEqualTo(InputErrorKind.FORMAT);
            assertThat(e.reason()).isEqualTo(reason);
        }
        for (String range : List.of("-1", "1000000000000", "9223372036854775808", "-99999999999999999999")) {
            FieldErrorDetail e = InputErrorMessages.amountError("payAmount", MAPPER.readTree(range), 0, reason);
            assertThat(e.kind()).as(range).isEqualTo(InputErrorKind.RANGE);
            assertThat(e.message()).isEqualTo("회당 급여 금액은 0원 이상 999,999,999,999원 이하로 입력해 주세요.");
        }
    }

    @Test
    void incomeRequestErrorsReuseTheSameKindsAndMessages() {
        ApiException e = org.assertj.core.api.Assertions.catchThrowableOfType(ApiException.class,
                () -> IncomeRequest.parse(MAPPER.readTree("{\"requestedMonthlyIncome\":3600000.5,\"extra\":1}")));
        assertThat(e.getMessage()).isEqualTo("입력값을 확인해 주세요.");
        assertThat(e.errors()).extracting(FieldErrorDetail::field, FieldErrorDetail::reason, FieldErrorDetail::message)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("extra", "unknown or not allowed field", "이 요청에서 지원하지 않는 입력 항목입니다."),
                        org.assertj.core.groups.Tuple.tuple("requestedMonthlyIncome", "must be an integer between 0 and 999999999999",
                                "변경할 월 소득은 따옴표·소수점·지수 표기 없이 숫자만 입력해 주세요. (예: 3200000)"));
        ApiException missing = org.assertj.core.api.Assertions.catchThrowableOfType(ApiException.class,
                () -> IncomeRequest.parse(MAPPER.readTree("{}")));
        assertThat(missing.getMessage()).isEqualTo("필수 입력값이 누락되었습니다. 다시 입력해 주세요.");
        assertThat(missing.errors().getFirst().message()).isEqualTo("변경할 월 소득을 입력해 주세요.");
    }
}
