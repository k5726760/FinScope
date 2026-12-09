package com.soloproject.backend.runway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.profile.domain.PayCycle;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** P6-3 시뮬레이션 가정값 파싱·병합 (API §5.3, SPEC §3.D) — 단위, Spring 없음 */
class RunwayAssumptionsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static RunwayAssumptions parse(String json) {
        return RunwayAssumptions.parse(JSON.readTree(json));
    }

    private static String badField(Runnable r) {
        try {
            r.run();
        } catch (ApiException e) {
            assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
            return e.errors().stream().map(FieldErrorDetail::field).sorted().reduce((a, b) -> a + "," + b).orElse("");
        }
        throw new AssertionError("expected 400");
    }

    // ------------------------------------------------------------------ 형식 (분석 호출 전)

    @Test
    void emptyObjectKeepsTheProfile() {
        RunwayProfile p = RunwayTestViews.monthly(3, 1_000);
        assertThat(parse("{}")).isEqualTo(RunwayAssumptions.NONE);
        assertThat(parse("{}").applyTo(p)).isEqualTo(p);
    }

    @Test
    void bodyMustBeAJsonObject() {
        assertThat(badField(() -> RunwayAssumptions.parse(null))).isEqualTo("body");
        for (String s : new String[] {"null", "[]", "\"x\"", "1"}) {
            assertThat(badField(() -> parse(s))).as(s).isEqualTo("body");
        }
    }

    @Test
    void unknownAndForbiddenFieldsAreRejectedEvenWithNullValues() {
        for (String f : new String[] {"targetSavings", "balanceAsOf", "userId", "ledgerVersion", "analysisVersion",
                "profileVersion", "version", "foo"}) {
            assertThat(badField(() -> parse("{\"" + f + "\":null}"))).as(f).isEqualTo(f);
            assertThat(badField(() -> parse("{\"" + f + "\":1}"))).as(f).isEqualTo(f);
        }
    }

    @Test
    void requiredValuesMustNotBeExplicitNull() {
        assertThat(badField(() -> parse("{\"currentBalance\":null,\"payCycle\":null,\"payAmount\":null}")))
                .isEqualTo("currentBalance,payAmount,payCycle");
    }

    @Test
    void typesAndRangesAreChecked() {
        assertThat(badField(() -> parse("{\"currentBalance\":1.5}"))).isEqualTo("currentBalance");      // 소수
        assertThat(badField(() -> parse("{\"currentBalance\":1.0}"))).isEqualTo("currentBalance");      // 소수 표기
        assertThat(badField(() -> parse("{\"currentBalance\":\"100\"}"))).isEqualTo("currentBalance");  // 문자열
        assertThat(badField(() -> parse("{\"currentBalance\":-1}"))).isEqualTo("currentBalance");
        assertThat(badField(() -> parse("{\"payAmount\":1000000000000}"))).isEqualTo("payAmount");      // 1조
        assertThat(parse("{\"payAmount\":999999999999}").payAmount()).isEqualTo(999_999_999_999L);
        assertThat(badField(() -> parse("{\"payCycle\":\"WEEKLY\"}"))).isEqualTo("payCycle");
        assertThat(badField(() -> parse("{\"payday\":29}"))).isEqualTo("payday");
        assertThat(badField(() -> parse("{\"payday\":0}"))).isEqualTo("payday");
        assertThat(badField(() -> parse("{\"payday\":2.5}"))).isEqualTo("payday");
        assertThat(badField(() -> parse("{\"payAnchorDate\":\"2019-13-01\"}"))).isEqualTo("payAnchorDate");
        assertThat(badField(() -> parse("{\"payAnchorDate\":20190927}"))).isEqualTo("payAnchorDate");
    }

    // ------------------------------------------------------------------ 병합 (프로필 읽은 뒤)

    @Test
    void omittedFieldsUseTheProfileAndOverridesDoNotTouchIt() {
        RunwayProfile p = RunwayTestViews.monthly(3, 1_000);
        RunwayProfile a = parse("{\"currentBalance\":0,\"payAmount\":2000000,\"payday\":10}").applyTo(p);
        assertThat(a).isEqualTo(new RunwayProfile(3, 0, p.balanceAsOf(), PayCycle.MONTHLY, 2_000_000, 10, null, 0));
        assertThat(p).isEqualTo(RunwayTestViews.monthly(3, 1_000));   // 원본 불변
    }

    @Test
    void monthlyToBiweeklyNeedsTheAnchorAndDropsThePayday() {
        RunwayProfile p = RunwayTestViews.monthly(3, 1_000);
        RunwayProfile a = parse("{\"payCycle\":\"BIWEEKLY\",\"payAnchorDate\":\"2019-09-27\"}").applyTo(p);
        assertThat(a.payCycle()).isEqualTo(PayCycle.BIWEEKLY);
        assertThat(a.payday()).isNull();                              // 반대 주기 저장값은 버림
        assertThat(a.payAnchorDate()).isEqualTo(LocalDate.of(2019, 9, 27));
        // 반대 주기 필드에 명시적 null은 허용
        assertThat(parse("{\"payCycle\":\"BIWEEKLY\",\"payAnchorDate\":\"2019-09-27\",\"payday\":null}").applyTo(p))
                .isEqualTo(a);
        assertThat(badField(() -> parse("{\"payCycle\":\"BIWEEKLY\"}").applyTo(p))).isEqualTo("payAnchorDate");
        assertThat(badField(() -> parse("{\"payCycle\":\"BIWEEKLY\",\"payAnchorDate\":null}").applyTo(p)))
                .isEqualTo("payAnchorDate");
        assertThat(badField(() -> parse("{\"payCycle\":\"BIWEEKLY\",\"payAnchorDate\":\"2019-09-27\",\"payday\":25}")
                .applyTo(p))).isEqualTo("payday");
    }

    @Test
    void f14BiweeklyPaydayMessageChangedWhileFieldReasonAndOtherMessagesStay() {
        RunwayProfile p = RunwayTestViews.monthly(3, 1_000);
        ApiException e = org.assertj.core.api.Assertions.catchThrowableOfType(ApiException.class,
                () -> parse("{\"payCycle\":\"BIWEEKLY\",\"payAnchorDate\":\"2019-09-27\",\"payday\":25}").applyTo(p));
        assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
        assertThat(e.errors()).singleElement().satisfies(d -> {
            assertThat(d.field()).isEqualTo("payday");
            assertThat(d.reason()).isEqualTo("must be null when payCycle is BIWEEKLY");
            assertThat(d.message()).isEqualTo("급여를 2주마다 받는 경우 급여일을 비워 주세요.");
        });
        // 두 조건 동시 위반: 기존처럼 두 오류, payAnchorDate 문구·reason은 그대로(주기 변경 안내)
        ApiException both = org.assertj.core.api.Assertions.catchThrowableOfType(ApiException.class,
                () -> parse("{\"payCycle\":\"BIWEEKLY\",\"payday\":25}").applyTo(p));
        assertThat(both.errors()).extracting(FieldErrorDetail::field).containsExactly("payAnchorDate", "payday");
        assertThat(both.errors()).extracting(FieldErrorDetail::reason).containsExactly(
                "is required when payCycle changes", "must be null when payCycle is BIWEEKLY");
        assertThat(both.errors()).extracting(FieldErrorDetail::message).containsExactly(
                "급여 주기를 바꾸면 새 주기에 필요한 기준 지급일을 함께 입력해 주세요.",
                "급여를 2주마다 받는 경우 급여일을 비워 주세요.");
    }

    @Test
    void biweeklyToMonthlyNeedsThePaydayAndDropsTheAnchor() {
        RunwayProfile p = RunwayTestViews.biweekly(3, 1_000);
        RunwayProfile a = parse("{\"payCycle\":\"MONTHLY\",\"payAmount\":2000000,\"payday\":25,\"payAnchorDate\":null}")
                .applyTo(p);
        assertThat(a).isEqualTo(new RunwayProfile(3, 1_000, p.balanceAsOf(), PayCycle.MONTHLY, 2_000_000, 25, null, 0));
        assertThat(badField(() -> parse("{\"payCycle\":\"MONTHLY\"}").applyTo(p))).isEqualTo("payday");
        assertThat(badField(() -> parse("{\"payCycle\":\"MONTHLY\",\"payday\":25,\"payAnchorDate\":\"2019-09-27\"}")
                .applyTo(p))).isEqualTo("payAnchorDate");
    }

    @Test
    void keepingTheCycleStillAppliesTheCombinationRules() {
        RunwayProfile monthly = RunwayTestViews.monthly(3, 1_000);
        assertThat(parse("{\"payCycle\":\"MONTHLY\"}").applyTo(monthly)).isEqualTo(monthly);   // 같은 주기: 저장된 payday
        assertThat(badField(() -> parse("{\"payday\":null}").applyTo(monthly))).isEqualTo("payday");
        assertThat(badField(() -> parse("{\"payAnchorDate\":\"2019-09-27\"}").applyTo(monthly))).isEqualTo("payAnchorDate");
        assertThat(parse("{\"payAnchorDate\":null}").applyTo(monthly)).isEqualTo(monthly);

        RunwayProfile biweekly = RunwayTestViews.biweekly(3, 1_000);
        assertThat(parse("{\"payAnchorDate\":\"2019-10-04\"}").applyTo(biweekly).payAnchorDate())
                .isEqualTo(LocalDate.of(2019, 10, 4));
        assertThat(badField(() -> parse("{\"payday\":25}").applyTo(biweekly))).isEqualTo("payday");
        assertThat(badField(() -> parse("{\"payAnchorDate\":null}").applyTo(biweekly))).isEqualTo("payAnchorDate");
    }

    @Test
    void balanceAsOfAndVersionAreNeverChanged() {
        RunwayProfile p = RunwayTestViews.biweekly(7, 1_000);
        RunwayProfile a = parse("{\"currentBalance\":5,\"payCycle\":\"MONTHLY\",\"payday\":1}").applyTo(p);
        assertThat(a.balanceAsOf()).isEqualTo(p.balanceAsOf());
        assertThat(a.version()).isEqualTo(7);
        assertThatThrownBy(() -> parse("{\"balanceAsOf\":\"2020-01-01\"}")).isInstanceOf(ApiException.class);
    }
}
