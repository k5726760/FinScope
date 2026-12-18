package com.soloproject.backend.budget;

import java.math.BigInteger;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.soloproject.backend.analysis.forecast.DailyBudget;
import com.soloproject.backend.analysis.forecast.ForecastView;
import com.soloproject.backend.analysis.forecast.ForecastWriter;
import com.soloproject.backend.budget.dto.DailyBudgetView;
import com.soloproject.backend.forecast.ForecastViewMapper;
import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.profile.domain.BudgetIncome;
import com.soloproject.backend.runway.RunwayProfile;
import com.soloproject.backend.runway.RunwayService;
import com.soloproject.backend.runway.domain.SafeAmount;

/**
 * 일일 예산 조회 (API §5.8, SPEC §3.F·§3.G, P7-B). 새 공식을 만들지 않고 예산 초과 알림과 같은 계약을 그대로 보여 준다.
 * <ol>
 *   <li>활성 DB 트랜잭션 없이 예측 1회와 프로필 정합성 확인({@link RunwayService#consistentForecast}, 런웨이와 같은 공개 오류:
 *       422 PROFILE_REQUIRED·INSUFFICIENT_TRANSACTION_DATA, 503 ANALYSIS_IN_PROGRESS, 409 DATA_CHANGED).</li>
 *   <li>예산 = {@link DailyBudget#daily}(예산 기준 소득 {@link BudgetIncome}, 예측 고정비 합, 프로필 목표 저축액, 대상 월). 알림과 같은 입력이다.
 *       고정비 내역이 없는 단순 평균 폴백이거나 요청 월이 아닌 직전 월 스냅샷이면 알림 계산과 같은 값을 보장할 수 없어 {@code null}.</li>
 *   <li>짧은 읽기 트랜잭션({@link DailyBudgetReader})에서 7일 변동비 합계를 읽는다. 예측 반환(T1) 뒤의 원장·분석 변경은 런웨이와 같이
 *       오류로 처리하지 않는다(SPEC §3.0 "공개 조회 정합성": 이후 상태는 더 새로운 데이터). 따라서 날짜별 지출은 T1 이후 시점의 원장이다.</li>
 * </ol>
 * 이 클래스에는 {@code @Transactional}을 두지 않는다. 조회는 DB·버전·이벤트를 바꾸지 않는다(스냅샷 저장·알림 생성 없음).
 */
@Service
public class DailyBudgetService {

    private final RunwayService runway;
    private final DailyBudgetReader reader;
    private final Clock clock;

    public DailyBudgetService(RunwayService runway, DailyBudgetReader reader, Clock clock) {
        this.runway = runway;
        this.reader = reader;
        this.clock = clock;
    }

    public DailyBudgetView daily(long userId) {
        RunwayService.Consistent c = runway.consistentForecast(userId);
        ForecastView view = c.view();
        RunwayProfile p = c.profile();
        LocalDate asOf = p.balanceAsOf();
        LocalDate from = asOf.minusDays(ForecastWriter.ALERT_DAYS_BEFORE);

        BudgetIncome income = BudgetIncome.of(p.payCycle(), p.payAmount(), p.workDays(), p.expectedMonthlyIncome());
        Long budget = view.fixedBreakdownAvailable() && view.targetMonthMatches() && view.fixedMonthlyTotal() != null
                ? DailyBudget.daily(income, BigInteger.valueOf(view.fixedMonthlyTotal()), p.targetSavings(),
                view.requestedTargetMonth())
                : null;

        Map<LocalDate, BigInteger> variableSpent = reader.variableSpent(userId, from, asOf);
        List<DailyBudgetView.Day> days = new ArrayList<>();
        for (LocalDate d = from; !d.isAfter(asOf); d = d.plusDays(1)) {
            BigInteger spent = variableSpent.getOrDefault(d, BigInteger.ZERO);
            if (spent.compareTo(BigInteger.valueOf(SafeAmount.MAX_SAFE_INTEGER)) > 0) {
                throw new ApiException(ErrorCode.AMOUNT_OUT_OF_RANGE);
            }
            long v = spent.longValueExact();
            days.add(budget == null ? new DailyBudgetView.Day(d, v, null, null)
                    : new DailyBudgetView.Day(d, v, budget - v, budget > 0 && v > budget));
        }
        LocalDate today = LocalDate.now(clock.withZone(TimeConfig.BUSINESS_ZONE));
        return new DailyBudgetView(asOf, today, view.requestedTargetMonth().toString(), budget, income.basis().name(),
                days, ForecastViewMapper.staleBalance(asOf, today), ForecastViewMapper.quality(view));
    }
}
