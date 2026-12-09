package com.soloproject.backend.runway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.soloproject.backend.analysis.forecast.ForecastOutcome;
import com.soloproject.backend.analysis.forecast.ForecastProvider;
import com.soloproject.backend.analysis.forecast.ForecastView;
import com.soloproject.backend.analysis.forecast.ForecastView.DataVersions;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.runway.dto.RunwayResponseView;

/**
 * P6-3 {@link RunwayService} 정합성·호출 경계 (단위, Mockito. DB·HTTP 없음). 실제 HTTP·DB 경로는 {@code RunwayApiIntegrationTest}.
 */
class RunwayServiceTest {

    private static final long USER = 7;
    private static final DataVersions CURRENT = new DataVersions(5, 4, 3);

    private ForecastProvider provider;
    private RunwayProfileReader reader;
    private RunwayService service;
    private final List<Boolean> txActiveAtProvider = new ArrayList<>();

    @BeforeEach
    void setUp() {
        provider = mock(ForecastProvider.class);
        reader = mock(RunwayProfileReader.class);
        service = new RunwayService(provider, reader, Clock.fixed(Instant.parse("2026-12-01T03:00:00Z"), ZoneOffset.UTC));
    }

    private void forecastReturns(ForecastOutcome outcome) {
        when(provider.forecast(anyLong())).thenAnswer(i -> {
            txActiveAtProvider.add(TransactionSynchronizationManager.isActualTransactionActive());
            return outcome;
        });
    }

    private ErrorCode error(Runnable r) {
        try {
            r.run();
        } catch (ApiException e) {
            return e.errorCode();
        }
        throw new AssertionError("expected ApiException");
    }

    @Test
    void matchingProfileIsCalculatedWithOneProviderCallOutsideAnyTransaction() {
        forecastReturns(new ForecastOutcome.Available(RunwayTestViews.analytics(CURRENT)));
        when(reader.read(USER)).thenReturn(Optional.of(RunwayTestViews.monthly(3, 1_000_000)));
        RunwayResponseView r = service.runway(USER);
        assertThat(r.monthlyBalances()).hasSize(60);
        assertThat(r.forecast().source()).isEqualTo("ANALYTICS");
        assertThat(r.staleBalance()).isTrue();
        verify(provider, times(1)).forecast(USER);
        verify(reader, times(1)).read(USER);
        assertThat(txActiveAtProvider).containsExactly(false);
    }

    @Test
    void profileVersionMismatchIsDataChangedWithoutCallingTheProviderAgain() {
        forecastReturns(new ForecastOutcome.Available(RunwayTestViews.analytics(CURRENT)));
        when(reader.read(USER)).thenReturn(Optional.of(RunwayTestViews.monthly(4, 1_000_000)));   // 3 ≠ 4
        assertThat(error(() -> service.runway(USER))).isEqualTo(ErrorCode.DATA_CHANGED);
        verify(provider, times(1)).forecast(USER);
    }

    @Test
    void balanceAsOfMismatchIsDataChanged() {
        forecastReturns(new ForecastOutcome.Available(RunwayTestViews.analytics(CURRENT)));
        RunwayProfile moved = new RunwayProfile(3, 1_000, RunwayTestViews.AS_OF.plusDays(1),
                com.soloproject.backend.profile.domain.PayCycle.MONTHLY, 1, 25, null, 0);
        when(reader.read(USER)).thenReturn(Optional.of(moved));
        assertThat(error(() -> service.runway(USER))).isEqualTo(ErrorCode.DATA_CHANGED);
        verify(provider, times(1)).forecast(USER);
    }

    @Test
    void olderSnapshotDataVersionsAreAllowedWhileTheCurrentProfileVersionMatches() {
        // 스냅샷은 원장·분석·프로필이 모두 오래된 버전(0,0,1)으로 만들어졌지만 현재 프로필 버전 3과 비교한다 → 허용(degraded)
        forecastReturns(new ForecastOutcome.Available(
                RunwayTestViews.snapshot(new DataVersions(0, 0, 1), CURRENT, false, "10000.00")));
        when(reader.read(USER)).thenReturn(Optional.of(RunwayTestViews.monthly(3, 1_000_000)));
        RunwayResponseView r = service.runway(USER);
        assertThat(r.forecast().source()).isEqualTo("SNAPSHOT");
        assertThat(r.forecast().degraded()).isTrue();
    }

    @Test
    void comparesWithTheCurrentVersionsNotTheSnapshotDataVersions() {
        // 스냅샷의 결과 버전 프로필 = 3이어도 현재 버전 프로필이 4면 프로필 3은 불일치
        forecastReturns(new ForecastOutcome.Available(
                RunwayTestViews.snapshot(new DataVersions(5, 4, 3), new DataVersions(5, 4, 4), false, "10000.00")));
        when(reader.read(USER)).thenReturn(Optional.of(RunwayTestViews.monthly(3, 1_000_000)));
        assertThat(error(() -> service.runway(USER))).isEqualTo(ErrorCode.DATA_CHANGED);
    }

    @Test
    void unavailableOutcomesUseThePublicCodesAndSkipTheProfileRead() {
        forecastReturns(new ForecastOutcome.Unavailable(ForecastOutcome.UnavailableReason.ANALYSIS_PENDING));
        assertThat(error(() -> service.runway(USER))).isEqualTo(ErrorCode.ANALYSIS_IN_PROGRESS);
        forecastReturns(new ForecastOutcome.Unavailable(ForecastOutcome.UnavailableReason.DATA_CHANGED));
        assertThat(error(() -> service.runway(USER))).isEqualTo(ErrorCode.DATA_CHANGED);
        verify(reader, never()).read(anyLong());
        verify(provider, times(2)).forecast(USER);   // 요청마다 1회
    }

    @Test
    void missingProfileAfterAForecastFollowsTheProfileRequiredContract() {
        forecastReturns(new ForecastOutcome.Available(RunwayTestViews.analytics(CURRENT)));
        when(reader.read(USER)).thenReturn(Optional.empty());
        assertThat(error(() -> service.runway(USER))).isEqualTo(ErrorCode.PROFILE_REQUIRED);
    }

    @Test
    void combinationErrorsAreInvalidRequestAfterTheConsistencyCheck() {
        forecastReturns(new ForecastOutcome.Available(RunwayTestViews.analytics(CURRENT)));
        when(reader.read(USER)).thenReturn(Optional.of(RunwayTestViews.monthly(3, 1_000_000)));
        RunwayAssumptions toBiweeklyWithoutAnchor = new RunwayAssumptions(null,
                com.soloproject.backend.profile.domain.PayCycle.BIWEEKLY, null, false, null, false, null);
        assertThat(error(() -> service.simulate(USER, toBiweeklyWithoutAnchor))).isEqualTo(ErrorCode.INVALID_REQUEST);
    }

    @Test
    void calculatorRangeOverflowBecomesAmountOutOfRange() {
        // 일평균 290조(예측 단계 금액은 범위 안: 31일 × 290조 = 8,990조 < 2^53 − 1)이면 32일째 잔액이 −(2^53 − 1)보다 작다
        ForecastView v = RunwayTestViews.simpleAverage(CURRENT, "290000000000000.00", 8_826_875_000_000_000L);
        forecastReturns(new ForecastOutcome.Available(v));
        when(reader.read(USER)).thenReturn(Optional.of(RunwayTestViews.monthly(3, 0)));
        assertThat(error(() -> service.runway(USER))).isEqualTo(ErrorCode.AMOUNT_OUT_OF_RANGE);
    }

    @Test
    void stateSpecificNullsAndStringsInTheResponse() {
        // 급여 0, 10,000/일, 1,000,000원 → 100일째(2020-01-09) 소진, "3.2"개월
        forecastReturns(new ForecastOutcome.Available(RunwayTestViews.analytics(CURRENT)));
        when(reader.read(USER)).thenReturn(Optional.of(new RunwayProfile(3, 1_000_000, RunwayTestViews.AS_OF,
                com.soloproject.backend.profile.domain.PayCycle.MONTHLY, 0, 25, null, 0)));
        RunwayResponseView r = service.simulate(USER, new RunwayAssumptions(null, null, null, false, null, false, null));
        assertThat(r.status()).isEqualTo("DEPLETING");
        assertThat(r.depletionDate()).isNotNull();
        assertThat(r.depletionMonth()).matches("\\d{4}-\\d{2}");
        assertThat(r.runwayMonths()).matches("\\d+\\.\\d");
        assertThat(r.shortageDate()).isNull();
        assertThat(r.recoveryDate()).isNull();
        assertThat(r.monthlyBalances().get(0).month()).isEqualTo("2019-10");
    }
}
