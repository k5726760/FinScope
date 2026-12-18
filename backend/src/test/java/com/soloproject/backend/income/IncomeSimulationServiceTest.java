package com.soloproject.backend.income;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.soloproject.backend.analysis.forecast.ForecastOutcome;
import com.soloproject.backend.analysis.forecast.ForecastProvider;
import com.soloproject.backend.analysis.forecast.ForecastSource;
import com.soloproject.backend.analysis.forecast.ForecastView;
import com.soloproject.backend.analysis.forecast.ForecastView.AnalysisIntegrity;
import com.soloproject.backend.analysis.forecast.ForecastView.DailyAverageScope;
import com.soloproject.backend.analysis.forecast.ForecastView.DataVersions;
import com.soloproject.backend.analysis.forecast.ForecastView.FallbackReason;
import com.soloproject.backend.analysis.forecast.ForecastView.FixedItem;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.income.dto.IncomeSimulationResponseView;
import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.runway.RunwayProfile;
import com.soloproject.backend.runway.RunwayProfileReader;
import com.soloproject.backend.runway.RunwayService;

import tools.jackson.databind.json.JsonMapper;

/**
 * {@link IncomeSimulationService} (단위, Mockito: Provider·프로필 읽기만 가짜, 실제 {@link RunwayService} 정합성 경로와 계산기).
 * 2026-12-03 P6-7d 개선 WU-C에서 이전 급여 시뮬레이션 서비스 테스트를 옮겼다. 실제 HTTP·DB는 {@code IncomeSimulationApiIntegrationTest}.
 */
class IncomeSimulationServiceTest {

    private static final long USER = 9;
    private static final LocalDate AS_OF = LocalDate.of(2019, 10, 1);
    private static final DataVersions CURRENT = new DataVersions(5, 4, 3);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ForecastProvider provider;
    private RunwayProfileReader reader;
    private IncomeSimulationService service;
    private final List<Boolean> txAtProvider = new ArrayList<>();

    @BeforeEach
    void setUp() {
        provider = mock(ForecastProvider.class);
        reader = mock(RunwayProfileReader.class);
        Clock clock = Clock.fixed(Instant.parse("2026-12-01T03:00:00Z"), ZoneOffset.UTC);
        service = new IncomeSimulationService(new RunwayService(provider, reader, clock), clock);
    }

    private static ForecastView view(ForecastSource source, String average, long longTerm, AnalysisIntegrity integrity) {
        boolean snapshot = source == ForecastSource.SNAPSHOT;   // 스냅샷은 폴백 사유·생성 시각이 있어야 한다 (RunwayTestViews.snapshot과 같음)
        return new ForecastView(source, snapshot ? FallbackReason.ANALYTICS_OUTAGE : null, AS_OF, YearMonth.from(AS_OF),
                YearMonth.from(AS_OF), null, AS_OF, LocalDate.of(2019, 7, 1), LocalDate.of(2019, 9, 30), 3, 92,
                new BigDecimal("1.00"), 1, longTerm, true, 0L, List.<FixedItem>of(), new BigDecimal(average),
                DailyAverageScope.VARIABLE_ONLY, 0, false, snapshot, CURRENT, CURRENT, true, true, true, false, integrity, false,
                "rules-v4.1", snapshot ? Instant.parse("2026-11-20T00:00:00Z") : null, Instant.parse("2026-12-01T01:00:00Z"));
    }

    private static ForecastView view(String average, long longTerm) {
        return view(ForecastSource.ANALYTICS, average, longTerm, AnalysisIntegrity.OK);
    }

    private void given(ForecastView v, RunwayProfile p) {
        when(provider.forecast(anyLong())).thenAnswer(i -> {
            txAtProvider.add(TransactionSynchronizationManager.isActualTransactionActive());
            return new ForecastOutcome.Available(v);
        });
        when(reader.read(USER)).thenReturn(Optional.of(p));
    }

    private static RunwayProfile biweekly(long version, long pay, long savings) {
        return new RunwayProfile(version, 5_000_000, AS_OF, PayCycle.BIWEEKLY, pay, null, LocalDate.of(2019, 9, 27),
                savings);
    }

    private static RunwayProfile monthly(long version, long pay, long savings) {
        return new RunwayProfile(version, 5_000_000, AS_OF, PayCycle.MONTHLY, pay, 25, null, savings);
    }

    private static IncomeRequest request(long income, String savingsJson) {
        String body = "{\"requestedMonthlyIncome\":" + income
                + (savingsJson == null ? "" : ",\"targetSavings\":" + savingsJson) + "}";
        return IncomeRequest.parse(JSON.readTree(body));
    }

    private ErrorCode error(Runnable r) {
        try {
            r.run();
        } catch (ApiException e) {
            return e.errorCode();
        }
        throw new AssertionError("expected ApiException");
    }

    /** 이전 급여 인상 회귀: DATASET §7 산술 (BIWEEKLY 2,690,000 → 환산 5,828,333, 장기 2,823,473, 요청 6,500,000·저축 300,000) */
    @Test
    void datasetRaiseThroughTheServiceWithOneProviderCallOutsideTransactions() {
        given(view("28044.30", 2_823_473), biweekly(3, 2_690_000, 0));
        IncomeSimulationResponseView r = service.simulate(USER, request(6_500_000, "300000"));
        assertThat(r.currentMonthlyIncome()).isEqualTo(5_828_333);
        assertThat(r.requestedMonthlyIncome()).isEqualTo(6_500_000);
        assertThat(r.simulatedPayAmount()).isEqualTo(3_000_000);
        assertThat(r.effectiveMonthlyIncome()).isEqualTo(6_500_000);
        assertThat(r.changeType()).isEqualTo("INCREASE");
        assertThat(r.incomeChange()).isEqualTo(671_667);
        assertThat(r.extraMonthlyBudget()).isEqualTo(371_667);
        assertThat(r.extraDailyBudget()).isEqualTo(11_989);
        assertThat(r.targetSavings()).isEqualTo(300_000);
        assertThat(r.newRunway().monthlyBalances()).hasSize(60);
        assertThat(r.forecast().source()).isEqualTo("ANALYTICS");
        assertThat(r.staleBalance()).isTrue();   // 기준일 2019-10-01, 오늘 2026-12-01 → 35일 초과
        verify(provider, times(1)).forecast(USER);
        verify(reader, times(1)).read(USER);
        assertThat(txAtProvider).containsExactly(false);
    }

    @Test
    void omittedTargetSavingsUsesTheProfileValue() {
        given(view("0.00", 0), biweekly(3, 2_690_000, 70_000));
        assertThat(service.simulate(USER, request(6_500_000, null)).targetSavings()).isEqualTo(70_000);
        assertThat(service.simulate(USER, request(6_500_000, "null")).targetSavings()).isZero();
        assertThat(service.simulate(USER, request(6_500_000, "0")).targetSavings()).isZero();
    }

    /** 이전 INVALID_INCOME_INCREASE 대상(현재 이하·0원)은 이제 정상 계산이다 */
    @Test
    void unchangedDecreasedAndStoppedAreSimulated() {
        given(view("0.00", 1_000_000), monthly(3, 3_000_000, 0));
        assertThat(service.simulate(USER, request(3_000_000, null)).changeType()).isEqualTo("UNCHANGED");
        IncomeSimulationResponseView down = service.simulate(USER, request(2_000_000, null));
        assertThat(down.changeType()).isEqualTo("DECREASE");
        assertThat(down.incomeChange()).isEqualTo(-1_000_000);
        assertThat(down.extraMonthlyBudget()).isZero();
        IncomeSimulationResponseView stop = service.simulate(USER, request(0, null));
        assertThat(stop.changeType()).isEqualTo("STOPPED");
        assertThat(stop.newNetCashflow()).isEqualTo(-1_000_000);
        assertThat(stop.savingsStatus()).isEqualTo("NO_TARGET");
        assertThat(stop.newMonthlyDeficit()).isEqualTo(1_000_000);
    }

    @Test
    void profileVersionMismatchIsDataChangedWithOneProviderCall() {
        given(view("0.00", 0), biweekly(4, 2_690_000, 0));   // 현재 버전 3 ≠ 4
        assertThat(error(() -> service.simulate(USER, request(6_500_000, null)))).isEqualTo(ErrorCode.DATA_CHANGED);
        verify(provider, times(1)).forecast(USER);
    }

    @Test
    void analysisPendingIsAnalysisInProgress() {
        when(provider.forecast(anyLong())).thenReturn(
                new ForecastOutcome.Unavailable(ForecastOutcome.UnavailableReason.ANALYSIS_PENDING));
        assertThat(error(() -> service.simulate(USER, request(1, null)))).isEqualTo(ErrorCode.ANALYSIS_IN_PROGRESS);
        assertThat(ErrorCode.ANALYSIS_IN_PROGRESS.defaultMessage())
                .isEqualTo("거래 내역을 분석하고 있습니다.");   // WU-B 문구 유지(2026-12-18 P7-B 문구 확정으로 변경)
    }

    @Test
    void reSimulationOverflowIsAmountOutOfRange() {
        // 일평균 290조(예측 단계 값은 범위 안) → 재시뮬레이션 32일째 범위 초과
        given(view("290000000000000.00", 8_826_875_000_000_000L), biweekly(3, 2_690_000, 0));
        assertThat(error(() -> service.simulate(USER, request(6_500_000, null)))).isEqualTo(ErrorCode.AMOUNT_OUT_OF_RANGE);
    }

    @Test
    void snapshotAndUnresolvedQualityArePassedThroughOnceAtTheTopLevel() {
        given(view(ForecastSource.SNAPSHOT, "0.00", 0, AnalysisIntegrity.UNRESOLVED), biweekly(3, 2_690_000, 0));
        IncomeSimulationResponseView r = service.simulate(USER, request(6_500_000, null));
        assertThat(r.forecast().source()).isEqualTo("SNAPSHOT");
        assertThat(r.forecast().degraded()).isTrue();
        assertThat(r.forecast().analysisIntegrity()).isEqualTo("UNRESOLVED");
    }
}
