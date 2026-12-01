package com.soloproject.backend.analysis.forecast;

import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.AnalyticsException;
import com.soloproject.backend.analytics.client.AnalyticsFailureKind;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.analytics.client.dto.ForecastRequest;
import com.soloproject.backend.analytics.client.dto.ForecastResponse;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.recovery.AnalysisIntegrityReader;

import tools.jackson.databind.json.JsonMapper;

/**
 * 예측이 필요한 조회용 동기 예측 (SPEC §1.4 폴백, P5 5-7). 내부 서비스이며 외부 API·런웨이는 P6이다.
 * <h2>호출 계약</h2>
 * <ul>
 *   <li>{@code userId}는 호출자가 인증 주체에서 얻는다. 그 사용자의 데이터만 읽고 다른 사용자 데이터로 폴백하지 않는다.</li>
 *   <li>DB 트랜잭션 밖에서만 부른다. 호출자가 트랜잭션을 열고 부르면 DB에 접근하기 전에 {@link IllegalStateException}(500).
 *       안에서 HTTP를 보내기 때문이다(AGENTS §2).</li>
 *   <li>쓰기·잠금이 없다: 스냅샷·알림·Outbox 이벤트·버전·프로필·거래를 바꾸지 않는다. 저장은 FORECAST 처리기만 한다(SPEC §4).</li>
 * </ul>
 * <h2>흐름</h2>
 * <ol>
 *   <li>읽기 전용 REPEATABLE READ 트랜잭션 하나에서 버전·프로필·분석 대기·관측 일수·입력 크기·입력 거래를 읽는다(5-6과 같은 규칙,
 *       {@link ForecastInputReader}). 프로필 없음 → 422 PROFILE_REQUIRED, 분석 대기 → {@code Unavailable(ANALYSIS_PENDING)}(HTTP 없음,
 *       D9), 관측 30일 미만 → 422, 입력 한도 초과 → HTTP 없이 폴백(D7).</li>
 *   <li>트랜잭션 밖에서 {@link AnalyticsClient#forecast} 한 번. 클라이언트 자체 Retry·CircuitBreaker 위에 재시도를 더하지 않는다.
 *       장애(연결 실패·타임아웃·5xx·서킷 OPEN)만 폴백한다. 422는 그대로 전달, 400·401·그 밖 4xx·계약 위반·설정 오류는 내부 오류(D8).</li>
 *   <li>응답 범위 검사({@link ForecastResponseChecks}): 금액 범위 초과 → 422 AMOUNT_OUT_OF_RANGE, 그 밖 → 내부 오류.</li>
 *   <li>새 읽기 트랜잭션에서 세 버전·기준일·분석 대기를 다시 읽는다(D10). 같으면 결과, 분석 대기면 {@code ANALYSIS_PENDING},
 *       바뀌었으면 응답을 버리고 1번부터 <b>한 번만</b> 다시 계산한다. 두 번째도 바뀌면 {@code Unavailable(DATA_CHANGED)}.</li>
 *   <li>폴백: 새 읽기 트랜잭션 하나에서 프로필·분석 대기·관측 일수를 다시 확인하고 스냅샷({@link SnapshotSelector}) → 단순 평균
 *       ({@link SimpleAverageForecast}, SQL 집계 한 번). 폴백에 들어간 뒤에는 Python을 다시 부르지 않는다.</li>
 * </ol>
 * 데이터 정합성은 마지막 확인 시점의 일관된 DB 상태 기준이다. 그 직후 다른 트랜잭션이 데이터를 바꿀 가능성까지 없앤 것은 아니다.
 * <p>
 * 최종 {@code 503}(모든 단계 불가)은 지금 구조에서 도달하지 않는다: 폴백 진입 뒤 프로필이 있고 관측 30일 이상이면 단순 평균은 항상
 * 계산된다(0원 포함). 그 밖은 422·분석 대기·내부 오류로 끝난다. 단순 평균 집계가 DB 오류로 실패하면 장애 폴백이 아니라 500이다.
 */
@Component
public class ForecastProvider {

    private static final Logger log = LoggerFactory.getLogger(ForecastProvider.class);
    /** 데이터 변경으로 인한 계산 횟수 상한: 처음 1회 + 재계산 1회 (D10). HTTP Retry와 별개다 */
    static final int MAX_COMPUTATIONS = 2;

    private final ForecastInputReader reader;
    private final ForecastFallbackReader fallbackReader;
    private final PendingAnalysis pending;
    private final AnalyticsClient client;
    private final ForecastConfig.Limits limits;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final TransactionTemplate readTx;
    private final AnalysisIntegrityReader integrity;

    public ForecastProvider(ForecastInputReader reader, ForecastFallbackReader fallbackReader, PendingAnalysis pending,
                            AnalyticsClient client, ForecastConfig.Limits limits, JsonMapper jsonMapper, Clock clock,
                            PlatformTransactionManager transactionManager, AnalysisIntegrityReader integrity) {
        this.integrity = integrity;
        this.reader = reader;
        this.fallbackReader = fallbackReader;
        this.pending = pending;
        this.client = client;
        this.limits = limits;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setReadOnly(true);
        this.readTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);   // OutboxRelay.readTx와 같음
    }

    public ForecastOutcome forecast(long userId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalStateException("ForecastProvider must not be called inside a database transaction");
        }
        for (int computation = 1; computation <= MAX_COMPUTATIONS; computation++) {
            Prepared p = readTx.execute(s -> prepare(userId));
            if (p.kind() == Prepared.Kind.ANALYSIS_PENDING) {
                log.info("forecast unavailable reason=ANALYSIS_PENDING computation={}", computation);
                return new ForecastOutcome.Unavailable(ForecastOutcome.UnavailableReason.ANALYSIS_PENDING);
            }
            if (p.kind() == Prepared.Kind.INPUT_LIMIT) {
                log.info("forecast input over the single request limit, falling back without HTTP");
                return fallback(userId, ForecastView.FallbackReason.INPUT_LIMIT);
            }
            ForecastResponse r;
            try {
                r = client.forecast(p.request());
            } catch (AnalyticsException e) {
                if (outage(e)) {
                    log.warn("forecast analytics outage kind={} httpAttempts={} requestId={}, falling back", e.kind(),
                            e.httpAttempts(), e.requestId());
                    return fallback(userId, ForecastView.FallbackReason.ANALYTICS_OUTAGE);
                }
                if (e.kind() == AnalyticsFailureKind.INSUFFICIENT_TRANSACTION_DATA) {
                    // Core는 30일 이상으로 판정했는데 Analytics가 부족하다고 함: 업무 결과 그대로 (SPEC §1.4)
                    log.warn("forecast analytics reported insufficient data observedDays={} requestId={}",
                            p.period().observedDays(), e.requestId());
                    throw new ApiException(ErrorCode.INSUFFICIENT_TRANSACTION_DATA);
                }
                throw e;   // 400·401·그 밖 4xx·계약 위반·설정 오류·트랜잭션 안 호출: 내부 오류 (D8)
            }
            checkResponse(r, p.request().requestId());
            Current now = readTx.execute(s -> current(userId));
            if (now.pending()) {
                log.info("forecast unavailable reason=ANALYSIS_PENDING after the call computation={}", computation);
                return new ForecastOutcome.Unavailable(ForecastOutcome.UnavailableReason.ANALYSIS_PENDING);
            }
            if (now.matches(p)) {
                return new ForecastOutcome.Available(analyticsView(p, r, now.integrity()));
            }
            log.info("forecast data changed during the call, discarding computation={}", computation);
        }
        return new ForecastOutcome.Unavailable(ForecastOutcome.UnavailableReason.DATA_CHANGED);
    }

    private static ForecastView.AnalysisIntegrity integrity(AnalysisIntegrityReader.State state) {
        return state.analysisUnresolved() ? ForecastView.AnalysisIntegrity.UNRESOLVED : ForecastView.AnalysisIntegrity.OK;
    }

    private static boolean outage(AnalyticsException e) {
        return e.kind().transientFailure() || e.kind() == AnalyticsFailureKind.CIRCUIT_OPEN;
    }

    // ================================================================== 정식 예측 입력 (읽기 트랜잭션 안)

    record Prepared(Kind kind, ForecastView.DataVersions versions, ForecastInput.Period period,
                    ForecastRequest request) {
        enum Kind { READY, ANALYSIS_PENDING, INPUT_LIMIT }
    }

    private Prepared prepare(long userId) {
        long[] v = reader.versions(userId);
        ForecastInput.Profile profile = requireProfile(userId);
        ForecastView.DataVersions versions = new ForecastView.DataVersions(v[0], v[1], profile.version());
        if (pending.exists(userId)) {
            return new Prepared(Prepared.Kind.ANALYSIS_PENDING, versions, null, null);
        }
        ForecastInput.Period period = observedPeriod(userId, profile);
        long[] est = reader.estimate(userId, period);
        if (est[0] > limits.maxTransactionsPerRequest() || est[1] > limits.maxRequestBytes()) {
            return new Prepared(Prepared.Kind.INPUT_LIMIT, versions, period, null);   // 거래를 읽기 전에 막는다
        }
        List<ForecastRequest.Transaction> txs = reader.transactions(userId, period);
        ForecastRequest request = new ForecastRequest(HttpAnalyticsClient.newRequestId(), period.asOfDate(), v[0], v[1],
                profile.version(), period.basisStart(), period.basisEnd(), period.observedDays(),
                period.basisCalendarDays(), txs);
        if (jsonMapper.writeValueAsBytes(request).length > limits.maxRequestBytes()) {
            return new Prepared(Prepared.Kind.INPUT_LIMIT, versions, period, null);   // 실제 직렬화 크기
        }
        return new Prepared(Prepared.Kind.READY, versions, period, request);
    }

    private ForecastInput.Profile requireProfile(long userId) {
        ForecastInput.Profile profile = reader.profile(userId, false);
        if (profile == null) {
            throw new ApiException(ErrorCode.PROFILE_REQUIRED);
        }
        return profile;
    }

    private ForecastInput.Period observedPeriod(long userId, ForecastInput.Profile profile) {
        ForecastInput.Period basis = ForecastInput.Period.of(profile.balanceAsOf(), 0);
        ForecastInput.Period period = ForecastInput.Period.of(profile.balanceAsOf(), reader.observedDays(userId, basis));
        if (period.observedDays() < ForecastStageHandler.MIN_OBSERVED_DAYS) {
            throw new ApiException(ErrorCode.INSUFFICIENT_TRANSACTION_DATA);
        }
        return period;
    }

    /** 응답을 받은 뒤의 지금 상태 (D10). 프로필이 없으면 versions = null */
    record Current(ForecastView.DataVersions versions, java.time.LocalDate asOf, boolean pending,
                   AnalysisIntegrityReader.State integrity) {

        boolean matches(Prepared p) {
            return versions != null && versions.sameAs(p.versions()) && asOf.equals(p.period().asOfDate());
        }
    }

    private Current current(long userId) {
        long[] v = reader.versions(userId);
        ForecastInput.Profile profile = reader.profile(userId, false);
        boolean waiting = pending.exists(userId);
        AnalysisIntegrityReader.State state = integrity.state(userId);   // 같은 읽기 시점 (5-8 N3)
        return profile == null ? new Current(null, null, waiting, state)
                : new Current(new ForecastView.DataVersions(v[0], v[1], profile.version()), profile.balanceAsOf(), waiting,
                        state);
    }

    private static void checkResponse(ForecastResponse r, String requestId) {
        ForecastResponseChecks.check(r).ifPresent(v -> {
            if (v == ForecastResponseChecks.Violation.AMOUNT_OUT_OF_SAFE_RANGE) {
                log.warn("forecast analytics amount out of the safe integer range requestId={}", requestId);
                throw new ApiException(ErrorCode.AMOUNT_OUT_OF_RANGE);
            }
            log.error("forecast analytics response out of the stored contract violation={} requestId={}", v, requestId);
            throw new AnalyticsException.ContractViolation(HttpAnalyticsClient.FORECASTS, requestId, 200, v.name(), null);
        });
    }

    private ForecastView analyticsView(Prepared p, ForecastResponse r, AnalysisIntegrityReader.State state) {
        ForecastInput.Period period = p.period();
        List<ForecastView.FixedItem> schedule = r.fixedSchedule().stream()
                .map(i -> new ForecastView.FixedItem(i.name(), i.amount().longValueExact(), i.billingDay())).toList();
        return new ForecastView(ForecastSource.ANALYTICS, null, period.asOfDate(), period.targetMonth(),
                period.targetMonth(), null, period.asOfDate(), period.basisStart(), period.basisEnd(),
                ForecastConfig.BASIS_MONTHS, r.observedDays(), r.coverageRatio(),
                r.predictedMonthlyExpense().longValueExact(), r.longTermMonthlyExpense().longValueExact(), true,
                r.fixedMonthlyTotal().longValueExact(), schedule, r.variableDailyAverage(),
                ForecastView.DailyAverageScope.VARIABLE_ONLY, r.anomalyTotal().longValueExact(), r.lowConfidence(),
                false, p.versions(), p.versions(), true, true, true, false, integrity(state), state.forecastRefreshFailed(),
                r.analyticsVersion(), null,
                clock.instant());
    }

    // ================================================================== 폴백 (새 읽기 트랜잭션 하나)

    private record FallbackRead(boolean pending, ForecastInput.Period period, ForecastView.DataVersions current,
                                AnalysisIntegrityReader.State integrity,
                                SnapshotSelector.Chosen snapshot, ForecastFallbackReader.Totals totals) {
    }

    private ForecastOutcome fallback(long userId, ForecastView.FallbackReason reason) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);   // TIMESTAMPTZ 정밀도 (5-6 저장과 같음)
        FallbackRead f = readTx.execute(s -> {
            long[] v = reader.versions(userId);
            ForecastInput.Profile profile = requireProfile(userId);
            if (pending.exists(userId)) {
                return new FallbackRead(true, null, null, null, null, null);
            }
            ForecastInput.Period period = observedPeriod(userId, profile);
            ForecastView.DataVersions current = new ForecastView.DataVersions(v[0], v[1], profile.version());
            AnalysisIntegrityReader.State state = integrity.state(userId);   // 같은 읽기 시점 (5-8 N3)
            SnapshotSelector.Selection sel = SnapshotSelector.select(
                    fallbackReader.snapshots(userId, period.targetMonth()), period.targetMonth(), current, now);
            if (!sel.rejected().isEmpty()) {
                log.info("forecast fallback rejected snapshots={}", sel.rejected());
            }
            if (sel.chosen() != null) {
                return new FallbackRead(false, period, current, state, sel.chosen(), null);
            }
            return new FallbackRead(false, period, current, state, null,
                    fallbackReader.totals(userId, period.basisStart(), period.basisEnd()));
        });
        if (f.pending()) {
            log.info("forecast unavailable reason=ANALYSIS_PENDING in fallback");
            return new ForecastOutcome.Unavailable(ForecastOutcome.UnavailableReason.ANALYSIS_PENDING);
        }
        ForecastView view = f.snapshot() != null ? snapshotView(f, reason) : simpleAverageView(f, reason);
        log.info("forecast fallback source={} reason={}", view.source(), reason);
        return new ForecastOutcome.Available(view);
    }

    private ForecastView snapshotView(FallbackRead f, ForecastView.FallbackReason reason) {
        SnapshotSelector.Candidate s = f.snapshot().row();
        YearMonth resultMonth = YearMonth.from(s.targetMonth());
        boolean sameMonth = resultMonth.equals(f.period().targetMonth());
        ForecastInput.Period basis = ForecastInput.Period.of(s.asOfDate(), s.observedDays());
        return new ForecastView(ForecastSource.SNAPSHOT, reason, f.period().asOfDate(), f.period().targetMonth(),
                resultMonth, sameMonth ? null : resultMonth, s.asOfDate(), basis.basisStart(), basis.basisEnd(),
                s.basisMonths(), s.observedDays(), s.coverageRatio(), s.predictedMonthlyExpense(),
                s.longTermMonthlyExpense(), true, s.fixedMonthlyTotal(), f.snapshot().schedule(),
                s.variableDailyAverage(), ForecastView.DailyAverageScope.VARIABLE_ONLY, s.anomalyTotal(),
                s.lowConfidence(), true, s.versions(), f.current(), s.versions().sameAs(f.current()), sameMonth,
                s.asOfDate().equals(f.period().asOfDate()), false, integrity(f.integrity()), f.integrity().forecastRefreshFailed(),
                s.analyticsVersion(), s.generatedAt(),
                clock.instant());
    }

    private ForecastView simpleAverageView(FallbackRead f, ForecastView.FallbackReason reason) {
        ForecastInput.Period p = f.period();
        SimpleAverageForecast.Result r = SimpleAverageForecast.compute(f.totals().averaged(), f.totals().anomaly(),
                p.observedDays(), p.basisCalendarDays(), p.targetMonth());
        if (!r.withinSafeIntegerRange()) {
            log.warn("forecast simple average out of the safe integer range");
            throw new ApiException(ErrorCode.AMOUNT_OUT_OF_RANGE);
        }
        return new ForecastView(ForecastSource.SIMPLE_AVERAGE, reason, p.asOfDate(), p.targetMonth(), p.targetMonth(),
                null, p.asOfDate(), p.basisStart(), p.basisEnd(), ForecastConfig.BASIS_MONTHS, p.observedDays(),
                r.coverageRatio(), r.predictedMonthlyExpense().longValueExact(),
                r.longTermMonthlyExpense().longValueExact(), false, null, List.of(), r.dailyAverage(),
                ForecastView.DailyAverageScope.TOTAL_EXPENSE, r.anomalyTotal().longValueExact(), true, true,
                f.current(), f.current(), true, true, true, false, integrity(f.integrity()), f.integrity().forecastRefreshFailed(),
                null, null, clock.instant());
    }
}
