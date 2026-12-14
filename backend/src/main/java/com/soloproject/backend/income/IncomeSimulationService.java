package com.soloproject.backend.income;

import java.time.Clock;
import java.time.LocalDate;

import org.springframework.stereotype.Service;

import com.soloproject.backend.analysis.forecast.ForecastView;
import com.soloproject.backend.forecast.ForecastViewMapper;
import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.InputErrorMessages;
import com.soloproject.backend.income.dto.IncomeSimulationResponseView;
import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.runway.RunwayInputs;
import com.soloproject.backend.runway.RunwayProfile;
import com.soloproject.backend.runway.RunwayResponses;
import com.soloproject.backend.runway.RunwayService;
import com.soloproject.backend.runway.domain.IncomeSimulation;
import com.soloproject.backend.runway.domain.SimulationException;

/**
 * 소득 증가·유지·감소·중단 시뮬레이션 (API §5.4, SPEC §3.E, 2026-12-03 P6-7d 개선 WU-C). 계산은 {@link IncomeSimulation} 그대로다.
 * <ol>
 *   <li>{@link RunwayService#consistentForecast}: 활성 트랜잭션 없이 Provider 1회 + 짧은 읽기 트랜잭션의 프로필 사본 + 버전·기준일 정합성(409).</li>
 *   <li>목표 저축액을 정하고(생략 = 프로필 값, null = 0) 순수 계산기 실행. 범위 초과는 422, 그 밖 예외는 500.</li>
 * </ol>
 * {@code @Transactional} 없음. 저장·이벤트 없음. 잔액·기준일·급여 주기·지급일은 현재 프로필 그대로이고 소비 예측도 바꾸지 않는다.
 */
@Service
public class IncomeSimulationService {

    private final RunwayService runwayService;
    private final Clock clock;

    public IncomeSimulationService(RunwayService runwayService, Clock clock) {
        this.runwayService = runwayService;
        this.clock = clock;
    }

    public IncomeSimulationResponseView simulate(long userId, IncomeRequest request) {
        RunwayService.Consistent c = runwayService.consistentForecast(userId);
        ForecastView view = c.view();
        RunwayProfile profile = c.profile();
        if (profile.payCycle() == PayCycle.NONE && request.requestedMonthlyIncome() > 0) {
            // PX X11 U2: 지급 일정이 없는 프로필에서는 유형 전환 없이 0보다 큰 소득을 계산할 수 없다(유형 전환 필드는 X12)
            throw ApiException.invalid(FieldErrorDetail.of("payCycle",
                    "must be provided when current payCycle is NONE and requestedMonthlyIncome is greater than 0",
                    InputErrorKind.REQUIRED, InputErrorMessages.payScheduleRequired()));
        }
        IncomeSimulation.Result r;
        try {
            r = IncomeSimulation.calculate(new IncomeSimulation.Input(profile.currentBalance(), profile.balanceAsOf(),
                    RunwayInputs.pay(profile), request.requestedMonthlyIncome(), request.appliedTargetSavings(profile),
                    RunwayInputs.deduction(view), view.longTermMonthlyExpense()));
        } catch (SimulationException e) {
            if (e.reason() == SimulationException.Reason.AMOUNT_OUT_OF_RANGE) {
                throw new ApiException(ErrorCode.AMOUNT_OUT_OF_RANGE);
            }
            throw e;
        }
        LocalDate today = LocalDate.now(clock.withZone(TimeConfig.BUSINESS_ZONE));
        return new IncomeSimulationResponseView(r.currentMonthlyIncome(), r.requestedMonthlyIncome(),
                r.effectiveMonthlyIncome(), r.simulatedPayAmount(), r.changeType().name(), r.incomeChange(),
                r.currentNetCashflow(), r.newNetCashflow(), r.existingDeficit(), r.newMonthlyDeficit(), r.targetSavings(),
                r.savingsStatus().name(), r.savingsShortfall(), r.monthlySurplusAfterSavings(),
                new IncomeSimulationResponseView.RequiredExpenseReductionView(r.requiredReductionToBreakEven(),
                        r.requiredReductionToMeetSavings()),
                r.extraMonthlyBudget(), r.extraDailyBudget(), RunwayResponses.result(r.newRunway()),
                ForecastViewMapper.quality(view), ForecastViewMapper.staleBalance(profile.balanceAsOf(), today));
    }
}
