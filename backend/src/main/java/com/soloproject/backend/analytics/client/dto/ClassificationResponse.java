package com.soloproject.backend.analytics.client.dto;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

/**
 * 분류 응답 (API §7.2). {@code AnalyticsResponseParser}가 요청과 대조해 검증한 뒤에만 만들어진다.
 * 사용자 확정 대상({@code is_user_overridden = true})은 결과에 없다.
 *
 * @param results transaction_id 오름차순 (Python 결정 ⑤)
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ClassificationResponse(String analyticsVersion, long ledgerVersion, List<Result> results) {

    public ClassificationResponse {
        results = List.copyOf(results);
    }

    /**
     * @param expenseType         FIXED | VARIABLE
     * @param classificationReason CATEGORY_RULE | RECURRING_PATTERN (FIXED), DEFAULT (VARIABLE)
     * @param billingDay          FIXED이면 1~31, VARIABLE이면 null
     */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Result(long transactionId, long version, String expenseType, String classificationReason,
                         Integer billingDay) {
    }
}
