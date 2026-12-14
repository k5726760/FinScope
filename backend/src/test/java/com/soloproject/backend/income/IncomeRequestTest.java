package com.soloproject.backend.income;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.runway.RunwayProfile;

import tools.jackson.databind.json.JsonMapper;

/**
 * 소득 시뮬레이션 요청 파싱 (2026-12-03 P6-7d 개선 WU-C, 이전 SalaryRequestTest를 옮김). DB·Spring 없음.
 * 0원·현재 이하 금액도 정상 입력이고, 형식·범위·필수·알 수 없는 필드는 WU-A 오류 유형·문구를 쓴다.
 */
class IncomeRequestTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final RunwayProfile PROFILE = new RunwayProfile(1, 1_000, LocalDate.of(2019, 10, 1), PayCycle.MONTHLY,
            3_000_000, 25, null, 100_000);

    private static IncomeRequest parse(String json) {
        return IncomeRequest.parse(JSON.readTree(json));
    }

    private static ApiException rejected(String json) {
        try {
            IncomeRequest.parse(json == null ? null : JSON.readTree(json));
        } catch (ApiException e) {
            assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
            return e;
        }
        throw new AssertionError("expected 400 for " + json);
    }

    private static String badFields(String json) {
        return rejected(json).errors().stream().map(FieldErrorDetail::field).sorted().reduce((a, b) -> a + "," + b).orElse("");
    }

    @Test
    void zeroAndAnyAmountWithinRangeAreAccepted() {
        for (long v : new long[] {0, 1, 1_400_000, 3_000_000, 999_999_999_999L}) {
            assertThat(parse("{\"requestedMonthlyIncome\":" + v + "}").requestedMonthlyIncome()).isEqualTo(v);
        }
    }

    @Test
    void targetSavingsOmittedNullZeroAndValue() {
        assertThat(parse("{\"requestedMonthlyIncome\":3500000}").appliedTargetSavings(PROFILE)).isEqualTo(100_000);
        assertThat(parse("{\"requestedMonthlyIncome\":3500000,\"targetSavings\":null}").appliedTargetSavings(PROFILE)).isZero();
        assertThat(parse("{\"requestedMonthlyIncome\":3500000,\"targetSavings\":0}").appliedTargetSavings(PROFILE)).isZero();
        assertThat(parse("{\"requestedMonthlyIncome\":3500000,\"targetSavings\":50000}").appliedTargetSavings(PROFILE))
                .isEqualTo(50_000);
        assertThat(PROFILE.targetSavings()).isEqualTo(100_000);   // 프로필 사본은 그대로
    }

    @Test
    void requestedMonthlyIncomeIsRequiredAndMustBeAStrictIntegerInRange() {
        ApiException missing = rejected("{}");
        assertThat(missing.getMessage()).isEqualTo("필수 입력값이 누락되었습니다. 다시 입력해 주세요.");
        assertThat(missing.errors()).extracting(FieldErrorDetail::field, FieldErrorDetail::reason, FieldErrorDetail::kind)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("requestedMonthlyIncome", "must not be null",
                        InputErrorKind.REQUIRED));
        assertThat(missing.errors().getFirst().message()).isEqualTo("변경할 월 소득을 입력해 주세요.");
        assertThat(badFields("{\"requestedMonthlyIncome\":null}")).isEqualTo("requestedMonthlyIncome");

        for (String range : List.of("-1", "1000000000000", "9223372036854775808")) {
            ApiException e = rejected("{\"requestedMonthlyIncome\":" + range + "}");
            assertThat(e.errors().getFirst().kind()).as(range).isEqualTo(InputErrorKind.RANGE);
            assertThat(e.errors().getFirst().reason()).isEqualTo("must be an integer between 0 and 999999999999");
            assertThat(e.errors().getFirst().message()).isEqualTo("변경할 월 소득은 0원 이상 999,999,999,999원 이하로 입력해 주세요.");
        }
        for (String format : List.of("3500000.5", "3500000.0", "1e6", "\"3500000\"", "true", "[]", "{}")) {
            ApiException e = rejected("{\"requestedMonthlyIncome\":" + format + "}");
            assertThat(e.getMessage()).as(format).isEqualTo("입력 형식이 올바르지 않습니다.");
            assertThat(e.errors().getFirst().kind()).isEqualTo(InputErrorKind.FORMAT);
        }
        assertThat(badFields("{\"requestedMonthlyIncome\":1,\"targetSavings\":-1}")).isEqualTo("targetSavings");
        assertThat(badFields("{\"requestedMonthlyIncome\":1,\"targetSavings\":1.5}")).isEqualTo("targetSavings");
        assertThat(badFields("{\"requestedMonthlyIncome\":1,\"targetSavings\":1000000000000}")).isEqualTo("targetSavings");
    }

    @Test
    void forbiddenAndUnknownFieldsAreRejectedEvenWithNullValues() {
        // X12: payCycle·payday·payAnchorDate·workDays는 유형 전환 입력이 되어 이 목록에서 뺐고, 요청 필드가 아닌
        // expectedMonthlyIncome(V1)을 더했다
        for (String f : new String[] {"newMonthlyIncome", "userId", "currentBalance", "balanceAsOf", "payAmount",
                "expectedMonthlyIncome", "profileVersion", "ledgerVersion", "analysisVersion", "foo"}) {
            ApiException e = rejected("{\"requestedMonthlyIncome\":1,\"" + f + "\":null}");
            assertThat(e.errors()).extracting(FieldErrorDetail::field).as(f).containsExactly(f);
            assertThat(e.getMessage()).isEqualTo("지원하지 않는 입력 항목입니다.");
        }
    }

    @Test
    void bodyMustBeAJsonObject() {
        assertThat(badFields(null)).isEqualTo("body");
        for (String s : new String[] {"null", "[]", "\"x\"", "1"}) {
            assertThat(badFields(s)).as(s).isEqualTo("body");
        }
    }
}
