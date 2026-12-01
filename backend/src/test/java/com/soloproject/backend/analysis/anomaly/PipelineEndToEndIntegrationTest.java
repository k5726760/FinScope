package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.github.tomakehurst.wiremock.stubbing.ServeEvent;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * P5 5-9 전체 분석 파이프라인 (기본 빌드, WireMock). 공개 API부터 {@code ForecastProvider}까지 실제 Core 경로를 돌고
 * Analytics 세 엔드포인트만 WireMock 가짜다({@code FakeClassifier}·{@code FakeDetector}·오라클 예측).
 * <b>이 결과는 실제 Python 분석의 검증이 아니다</b>: 가짜가 기대값과 같은 규칙으로 답하므로 Core의 연결·버전·이벤트·저장·알림
 * 정합성을 본다. 실제 Python은 {@link PipelineEndToEndMeasurement}(선택 실행)가 같은 시나리오로 확인한다.
 * 추가로 WireMock이 받은 모든 분석 요청이 한 사용자의 거래만 담는지(다른 사용자 데이터 혼입 없음) 본다.
 */
class PipelineEndToEndIntegrationTest extends PipelineWireMockSupport {

    /** 각 분석 요청의 거래 id가 한 사용자에게만 속하는가 */
    private void requestsDoNotMixUsers(String phase) {
        int checked = 0;
        for (ServeEvent e : server.getAllServeEvents()) {
            JsonNode req = JsonMapper.builder().build().readTree(e.getRequest().getBodyAsString());
            List<Long> ids = new ArrayList<>();
            for (String part : List.of("targets", "baseline", "transactions", "history")) {
                JsonNode arr = req.get(part);
                if (arr != null && arr.isArray()) {
                    arr.forEach(t -> ids.add(t.get("transaction_id").longValue()));
                }
            }
            if (ids.isEmpty()) {
                continue;
            }
            Set<Long> owners = new HashSet<>(jdbcTemplate.queryForList(
                    "SELECT DISTINCT user_id FROM transactions WHERE id = ANY(?)", Long.class,
                    (Object) ids.toArray(new Long[0])));
            assertThat(owners).as("%s request %s mixes users", phase, e.getRequest().getUrl()).hasSize(1);
            checked++;
        }
        assertThat(checked).isPositive();
    }

    @Test
    void theWholePipelineFromThePublicApiToTheForecastProviderMatchesTheExpectedValues() {
        runScenario(this::requestsDoNotMixUsers);
    }

}
