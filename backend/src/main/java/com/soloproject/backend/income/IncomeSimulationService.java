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
 * {@code @Transactional} 없음. 저장·이벤트 없음. 잔액·기준일은 현재 프로필 그대로이고 소비 예측도 바꾸지 않는다.
 * <p>PX X12 유형 전환(R24, V3~V5): 요청의 지급 유형·일정을 {@link com.soloproject.backend.runway.RunwayAssumptions#applyTo}로
 * 현재 프로필 사본에 병합한 대상 유형·일정으로 계산한다(사본만 만들고 프로필은 바꾸지 않는다).
 * <ul>
 *   <li>현재 NONE·IRREGULAR에서 소득 유형 없이 0보다 큰 월 소득 → 400 {@code field = payCycle} (V4)</li>
 *   <li>대상 NONE에서 0보다 큰 월 소득 → 400 {@code field = requestedMonthlyIncome} (V5)</li>
 *   <li>대상 IRREGULAR: 확정 소득 E = 0, 요청 월 소득 N은 {@code expectedMonthlyIncome} 참고값 (V1)</li>
 * </ul>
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
        long requested = request.requestedMonthlyIncome();
        boolean noSchedule = profile.payCycle() == PayCycle.NONE || profile.payCycle() == PayCycle.IRREGULAR;
        if (noSchedule && requested > 0 && request.schedule().payCycle() == null) {
            // PX X11 U2·X12 V4: 지급 일정이 없는 프로필에서는 소득 유형 없이 0보다 큰 소득을 계산할 수 없다
            throw ApiException.invalid(FieldErrorDetail.of("payCycle",
                    "must be provided when current payCycle is " + profile.payCycle().name()
                            + " and requestedMonthlyIncome is greater than 0",
                    InputErrorKind.REQUIRED, InputErrorMessages.payScheduleRequired()));
        }
        RunwayProfile target = request.schedule().applyTo(profile);   // 병합 오류는 400 (사본만, V3)
        if (target.payCycle() == PayCycle.NONE && requested > 0) {
            // X12 V5: 대상 NONE은 확정 월 소득·지급 금액이 0이다
            throw ApiException.invalid(FieldErrorDetail.of(IncomeRequest.INCOME, "must be 0 when payCycle is NONE",
                    InputErrorKind.UNSUPPORTED_VALUE, InputErrorMessages.mustBeZeroForCycle(
                            InputErrorMessages.label(IncomeRequest.INCOME), PayCycle.NONE.name())));
        }
        IncomeSimulation.Result r;
        try {
            r = IncomeSimulation.calculate(new IncomeSimulation.Input(profile.currentBalance(), profile.balanceAsOf(),
                    RunwayInputs.pay(profile), RunwayInputs.pay(target), requested, request.appliedTargetSavings(profile),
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
                ForecastViewMapper.quality(view), ForecastViewMapper.staleBalance(profile.balanceAsOf(), today),
                r.expectedMonthlyIncome());
    }
}
