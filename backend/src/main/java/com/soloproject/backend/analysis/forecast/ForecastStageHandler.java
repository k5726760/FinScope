package com.soloproject.backend.analysis.forecast;

import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.AnalyticsException;
import com.soloproject.backend.analytics.client.AnalyticsFailureKind;
import com.soloproject.backend.analytics.client.dto.ForecastRequest;
import com.soloproject.backend.analytics.client.dto.ForecastResponse;
import com.soloproject.backend.outbox.ClaimedEvent;
import com.soloproject.backend.outbox.OutboxErrorCode;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.StageFailure;
import com.soloproject.backend.outbox.StageHandler;
import com.soloproject.backend.outbox.StageOutcome;

import tools.jackson.databind.json.JsonMapper;

/**
 * FORECAST 단계 처리기 ({@code ForecastRequested}, SPEC §3.0·§3.B·§4, P5 5-6). relay 계약(5-3)을 그대로 쓴다.
 * <ul>
 *   <li>prepare (읽기 전용 REPEATABLE READ): 원장·판정 버전, 프로필, 끝나지 않은 분석 단계, 기준 기간·관측 일수, 입력 크기,
 *       입력 거래. 프로필 없음·분석 대기·관측 30일 미만이면 HTTP 없이 건너뛴다(F2·F4). 한도를 넘으면 잘라내지 않고
 *       {@code INPUT_TOO_LARGE}(F11).</li>
 *   <li>call (트랜잭션 밖): {@link AnalyticsClient#forecast} 한 번(나누지 않음). 422는 업무상 Skipped, 금액이 안전 정수 밖이면
 *       {@code FORECAST_OUT_OF_RANGE}, 저장 범위 밖이면 계약 위반(F12·정밀도). 그 밖의 오류는 relay 정책 그대로다.</li>
 *   <li>apply (저장 트랜잭션): {@link ForecastWriter}.</li>
 * </ul>
 * 다음 단계는 없다. 로그에는 건수·시간만 남긴다(거래 설명 없음).
 */
@Component
public class ForecastStageHandler implements StageHandler<ForecastInput, ForecastResults> {

    private static final Logger log = LoggerFactory.getLogger(ForecastStageHandler.class);
    /** {@code monthly_pattern_snapshots.analytics_version VARCHAR(20)}: PostgreSQL은 문자(code point) 수로 센다 */
    static final int ANALYTICS_VERSION_MAX = ForecastResponseChecks.ANALYTICS_VERSION_MAX;
    /** {@code variable_daily_average NUMERIC(17,2)}의 정수부 자릿수 */
    static final int DAILY_AVERAGE_INTEGER_DIGITS = ForecastResponseChecks.DAILY_AVERAGE_INTEGER_DIGITS;
    static final int MIN_OBSERVED_DAYS = 30;

    private final ForecastInputReader reader;
    private final ForecastWriter writer;
    private final PendingAnalysis pending;
    private final AnalyticsClient client;
    private final ForecastConfig.Limits limits;
    private final JsonMapper jsonMapper;

    public ForecastStageHandler(ForecastInputReader reader, ForecastWriter writer, PendingAnalysis pending,
                                AnalyticsClient client, ForecastConfig.Limits limits, JsonMapper jsonMapper) {
        this.reader = reader;
        this.writer = writer;
        this.pending = pending;
        this.client = client;
        this.limits = limits;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public OutboxEventType type() {
        return OutboxEventType.ForecastRequested;
    }

    @Override
    public ForecastInput prepare(ClaimedEvent event) {
        long start = System.nanoTime();
        ForecastInput.Source source;
        try {
            source = reader.parse(event.payload());
        } catch (ForecastInputReader.InvalidPayloadException e) {
            throw new StageFailure(OutboxErrorCode.PAYLOAD_INVALID, "FORECAST " + e.getMessage());
        }
        long userId = event.userId();
        long[] v = reader.versions(userId);
        ForecastInput.Profile profile = reader.profile(userId, false);
        if (profile == null) {
            return skipped(userId, v, null, null, "PROFILE_REQUIRED", source, start);
        }
        if (pending.exists(userId)) {
            return skipped(userId, v, profile, null, "PIPELINE_PENDING", source, start);
        }
        ForecastInput.Period basis = ForecastInput.Period.of(profile.balanceAsOf(), 0);
        ForecastInput.Period period = ForecastInput.Period.of(profile.balanceAsOf(), reader.observedDays(userId, basis));
        if (period.observedDays() < MIN_OBSERVED_DAYS) {
            return skipped(userId, v, profile, period, "INSUFFICIENT_TRANSACTION_DATA", source, start);
        }
        long[] est = reader.estimate(userId, period);
        if (est[0] > limits.maxTransactionsPerRequest() || est[1] > limits.maxRequestBytes()) {
            throw new StageFailure(OutboxErrorCode.INPUT_TOO_LARGE, "FORECAST_REQUEST");   // 읽기 전에 막는다
        }
        List<ForecastRequest.Transaction> txs = reader.transactions(userId, period);
        ForecastRequest request = new ForecastRequest(UUID.randomUUID().toString(), period.asOfDate(), v[0], v[1],
                profile.version(), period.basisStart(), period.basisEnd(), period.observedDays(),
                period.basisCalendarDays(), txs);
        long bytes = jsonMapper.writeValueAsBytes(request).length;
        if (bytes > limits.maxRequestBytes()) {
            throw new StageFailure(OutboxErrorCode.INPUT_TOO_LARGE, "FORECAST_REQUEST");
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        log.info("forecast prepared eventId={} transactions={} observedDays={} bytes={} ms={}", event.eventId(),
                txs.size(), period.observedDays(), bytes, ms);
        return new ForecastInput(userId, v[0], v[1], profile, null, period, request, source,
                new ForecastInput.Stats(txs.size(), bytes, ms));
    }

    private ForecastInput skipped(long userId, long[] v, ForecastInput.Profile profile, ForecastInput.Period period,
                                  String reason, ForecastInput.Source source, long start) {
        return new ForecastInput(userId, v[0], v[1], profile, reason, period, null, source,
                new ForecastInput.Stats(0, 0, (System.nanoTime() - start) / 1_000_000));
    }

    @Override
    public ForecastResults call(ClaimedEvent event, ForecastInput input, Lease lease) {
        if (input.skipReason() != null) {
            return ForecastResults.none();
        }
        long start = System.nanoTime();
        ForecastResponse r;
        try {
            r = client.forecast(input.request());
        } catch (AnalyticsException.Rejected e) {
            if (e.kind() == AnalyticsFailureKind.INSUFFICIENT_TRANSACTION_DATA) {
                // Core는 관측 30일 이상으로 판정했는데 Analytics가 부족하다고 함: 업무 결과로 Skipped, 원인 확인용 로그
                log.warn("forecast analytics reported insufficient data eventId={} observedDays={}", event.eventId(),
                        input.period().observedDays());
                return new ForecastResults(null, true, (System.nanoTime() - start) / 1_000_000);
            }
            throw e;
        }
        validate(r);
        return new ForecastResults(r, false, (System.nanoTime() - start) / 1_000_000);
    }

    /**
     * 저장·외부 표시 범위 (F12·정밀도·안전 정수). 값을 잘라내지 않는다. 검사는 {@link ForecastResponseChecks}(5-7 D11)에 위임하고
     * 여기서는 5-6의 오류 코드·상세로만 바꾼다(동작 변경 없음).
     */
    static void validate(ForecastResponse r) {
        ForecastResponseChecks.check(r).ifPresent(v -> {
            throw switch (v) {
                case AMOUNT_OUT_OF_SAFE_RANGE -> new StageFailure(OutboxErrorCode.FORECAST_OUT_OF_RANGE, "AMOUNT");
                case ANALYTICS_VERSION_TOO_LONG ->
                        new StageFailure(OutboxErrorCode.CONTRACT_VIOLATION, "ANALYTICS_VERSION_TOO_LONG");
                case DAILY_AVERAGE_OUT_OF_RANGE ->
                        new StageFailure(OutboxErrorCode.FORECAST_OUT_OF_RANGE, "DAILY_AVERAGE");
                case COVERAGE_RATIO_OUT_OF_RANGE ->
                        new StageFailure(OutboxErrorCode.CONTRACT_VIOLATION, "COVERAGE_RATIO_RANGE");
            };
        });
    }

    @Override
    public StageOutcome apply(ClaimedEvent event, ForecastInput input, ForecastResults result) {
        return writer.apply(event, input, result);
    }
}
