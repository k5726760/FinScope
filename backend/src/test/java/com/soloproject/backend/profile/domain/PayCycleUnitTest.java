package com.soloproject.backend.profile.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * X10 DB 값 변환 계약 (SPEC §10.9): 코드가 아는 값만 받고, 모르는 값은 다른 주기로 대신 계산하지 않고 실패한다.
 * 예외 종류는 기존 {@code PayCycle.valueOf}와 같은 {@link IllegalArgumentException}(API 500·Outbox UNEXPECTED_ERROR 처리 유지),
 * NULL은 {@link NullPointerException}. 문구에 저장된 값을 넣지 않는다. Spring·DB 없음.
 */
class PayCycleUnitTest {

    @Test
    void knownStoredValuesMapToTheSameCycle() {
        for (PayCycle cycle : PayCycle.values()) {
            assertThat(PayCycle.fromDatabase(cycle.name())).isSameAs(cycle);
        }
        assertThat(PayCycle.fromDatabase("MONTHLY")).isSameAs(PayCycle.MONTHLY);
        assertThat(PayCycle.fromDatabase("BIWEEKLY")).isSameAs(PayCycle.BIWEEKLY);
    }

    @Test
    void unknownStoredValuesFailWithoutFallingBackToAnotherCycle() {
        for (String stored : new String[] {"YEARLY", "SEASONAL", "irregular", "weekly", "Daily", "monthly", " MONTHLY", "BIWEEKLY ", ""}) {
            assertThatThrownBy(() -> PayCycle.fromDatabase(stored))
                    .as("stored value [%s]", stored)
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("pay_cycle contract violation: unsupported stored value");
        }
    }

    @Test
    void sameExceptionTypeAsThePreviousValueOf() {
        // 기존 경로(valueOf)와 예외 종류가 같아야 Outbox 실패 기록(UNEXPECTED_ERROR:IllegalArgumentException)과 API 500이 그대로다
        // X12: IRREGULAR가 지원 값이 되어 지원하지 않는 값의 예시를 합성 유형 YEARLY로 바꿨다(검증 의도 동일)
        assertThatThrownBy(() -> PayCycle.valueOf("YEARLY")).isExactlyInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PayCycle.fromDatabase("YEARLY")).isExactlyInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PayCycle.valueOf(null)).isExactlyInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> PayCycle.fromDatabase(null)).isExactlyInstanceOf(NullPointerException.class);
    }
}
