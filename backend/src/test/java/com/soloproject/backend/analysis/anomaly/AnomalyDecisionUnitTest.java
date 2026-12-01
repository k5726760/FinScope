package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

/** 판정 비교·알림 메시지 (DB 없음, P5 K1·K2·K9) */
class AnomalyDecisionUnitTest {

    private static BigDecimal bd(String s) {
        return s == null ? null : new BigDecimal(s);
    }

    private static boolean differs(boolean a0, String r0, String s0, boolean a1, String r1, String s1) {
        return AnomalyWriter.differs(a0, r0, bd(s0), a1, r1, bd(s1));
    }

    @Test
    void decisionTable() {
        assertThat(differs(false, null, "1.250", false, null, "1.250")).isFalse();              // 같음
        assertThat(differs(false, null, "1.25", false, null, "1.250")).isFalse();               // 값 비교(compareTo)
        assertThat(differs(false, null, "1.250", true, "Z_SCORE", "2.600")).isTrue();           // 정상 → 이상
        assertThat(differs(true, "Z_SCORE", "2.600", false, null, "1.100")).isTrue();           // 이상 → 정상
        assertThat(differs(true, "Z_SCORE", "2.600", true, "Z_SCORE", "2.700")).isTrue();       // 점수만
        assertThat(differs(false, "INSUFFICIENT_SAMPLES", null, false, "ZERO_VARIANCE", null)).isTrue(); // 사유만
        assertThat(differs(false, null, "-0.500", false, null, "-0.500")).isFalse();            // 음수 보존
        assertThat(differs(false, null, "-0.500", false, null, "0.500")).isTrue();
        assertThat(differs(false, null, null, false, "BASELINE_TOO_LARGE", null)).isTrue();     // 처음 판정
        assertThat(differs(false, "BASELINE_TOO_LARGE", null, false, "BASELINE_TOO_LARGE", null)).isFalse();
        assertThat(differs(false, null, "0.000", false, null, null)).isTrue();                  // null ≠ 0
    }

    @Test
    void alertMessageHasNoDescriptionAndFitsTheColumn() {
        assertThat(AnomalyAlertWriter.message("Restaurants", 176330)).isEqualTo("이상 지출이 감지되었습니다: Restaurants 176,330원");
        String longCategory = "카".repeat(50);                                   // category VARCHAR(50)
        String m = AnomalyAlertWriter.message(longCategory, Long.MAX_VALUE);
        assertThat(m.codePointCount(0, m.length())).isLessThanOrEqualTo(AnomalyAlertWriter.MESSAGE_MAX);
        String emoji = "😀".repeat(300);                                // 보조 평면 문자: 쌍을 가르지 않는다
        String cut = AnomalyAlertWriter.message(emoji, 1);
        assertThat(cut.codePointCount(0, cut.length())).isEqualTo(AnomalyAlertWriter.MESSAGE_MAX);
        assertThat(Character.isHighSurrogate(cut.charAt(cut.length() - 1))).isFalse();
    }
}
