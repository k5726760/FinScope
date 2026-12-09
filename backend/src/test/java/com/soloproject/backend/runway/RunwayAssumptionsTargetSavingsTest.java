package com.soloproject.backend.runway;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.profile.domain.PayCycle;

import tools.jackson.databind.json.JsonMapper;

/**
 * P6-4 승인 1줄 변경 확인: 런웨이 가정값 사본({@link RunwayAssumptions#applyTo})이 프로필의 목표 저축액을 보존한다
 * (0으로 바꾸지 않는다). 런웨이 계산에는 목표 저축액을 쓰지 않는다.
 */
class RunwayAssumptionsTargetSavingsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void assumptionCopiesKeepTheStoredTargetSavings() {
        RunwayProfile p = new RunwayProfile(3, 1_000, LocalDate.of(2019, 10, 1), PayCycle.MONTHLY, 3_000_000, 25, null,
                123_456);
        for (String body : new String[] {"{}", "{\"currentBalance\":0}", "{\"payAmount\":1,\"payday\":2}",
                "{\"payCycle\":\"BIWEEKLY\",\"payAnchorDate\":\"2019-09-27\"}"}) {
            RunwayProfile a = RunwayAssumptions.parse(JSON.readTree(body)).applyTo(p);
            assertThat(a.targetSavings()).as(body).isEqualTo(123_456);
        }
        assertThat(RunwayAssumptions.NONE.applyTo(p)).isEqualTo(p);
        assertThat(p.targetSavings()).isEqualTo(123_456);   // 원본 불변
    }
}
