package com.soloproject.backend.runway;

import java.time.Clock;
import java.time.LocalDate;

import org.springframework.stereotype.Service;

import com.soloproject.backend.analysis.forecast.ForecastProvider;
import com.soloproject.backend.analysis.forecast.ForecastView;
import com.soloproject.backend.forecast.ForecastViewMapper;
import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.runway.domain.RunwayCalculator;
import com.soloproject.backend.runway.domain.RunwayResult;
import com.soloproject.backend.runway.domain.SimulationException;
import com.soloproject.backend.runway.dto.RunwayResponseView;

/**
 * 런웨이 조회·가정값 시뮬레이션 (API §5.2·§5.3, SPEC §1.4 "공개 조회 정합성", P6-3).
 * <ol>
 *   <li>활성 DB 트랜잭션 없이 {@link ForecastProvider#forecast} <b>1회</b> (상위 재호출 없음). 분석 대기·데이터 변경은 P6-2와 같은 공개 오류.</li>
 *   <li>짧은 읽기 전용 트랜잭션에서 프로필 사본 읽기({@link RunwayProfileReader}).</li>
 *   <li>프로필 {@code version} = 결과의 현재 버전({@code currentVersions.profile}, 스냅샷의 {@code dataVersions}가 아님)이고
 *       {@code balance_as_of} = 결과의 요청 기준일이어야 한다. 다르면 {@code 409 DATA_CHANGED}. 원장·분석만 바뀐 것은 오류가 아니다(T1 기준).</li>
 *   <li>가정값을 사본에 덮어쓰고(저장 없음) 트랜잭션 밖에서 순수 계산기 실행.</li>
 * </ol>
 * 이 클래스에는 {@code @Transactional}을 두지 않는다. 조회·시뮬레이션은 DB를 바꾸지 않는다.
 */
@Service
public class RunwayService {

    private final ForecastProvider provider;
    private final RunwayProfileReader profiles;
    private final Clock clock;

    public RunwayService(ForecastProvider provider, RunwayProfileReader profiles, Clock clock) {
        this.provider = provider;
        this.profiles = profiles;
        this.clock = clock;
    }

    /** 결과 사본: 예측 결과와 그것과 일치함을 확인한 프로필 사본 (P6-4 급여 시뮬레이션도 이 경로를 재사용한다) */
    public record Consistent(ForecastView view, RunwayProfile profile) {
    }

    /** ①~③: 예측 1회 + 프로필 정합성 확인 */
    public Consistent consistentForecast(long userId) {
        ForecastView view = ForecastViewMapper.requireAvailable(provider.forecast(userId));
        RunwayProfile profile = profiles.read(userId)
                // Provider는 프로필이 있을 때만 결과를 준다. 그 뒤 프로필이 없어지는 공개 경로는 없으며(삭제 API 없음),
                // 생긴다면 기존 "프로필 없음" 계약(422)을 따른다.
                .orElseThrow(() -> new ApiException(ErrorCode.PROFILE_REQUIRED));
        if (profile.version() != view.currentVersions().profile()
                || !profile.balanceAsOf().equals(view.requestedAsOfDate())) {
            throw new ApiException(ErrorCode.DATA_CHANGED);
        }
        return new Consistent(view, profile);
    }

    public RunwayResponseView runway(long userId) {
        return simulate(userId, RunwayAssumptions.NONE);
    }

    /** 가정값은 형식 검증을 마친 값({@link RunwayAssumptions#parse})이어야 한다 */
    public RunwayResponseView simulate(long userId, RunwayAssumptions assumptions) {
        Consistent c = consistentForecast(userId);
        RunwayProfile assumed = assumptions.applyTo(c.profile());   // 원본 사본은 그대로
        RunwayResult result = calculate(c.view(), assumed);
        LocalDate today = LocalDate.now(clock.withZone(TimeConfig.BUSINESS_ZONE));
        return RunwayResponses.of(result, ForecastViewMapper.quality(c.view()),
                ForecastViewMapper.staleBalance(c.profile().balanceAsOf(), today), assumed.expectedMonthlyIncome());
    }

    /** 순수 계산. 안전 정수 범위 초과만 공개 422로 바꾸고, 그 밖의 예외(내부 불변 조건)는 500으로 둔다 */
    static RunwayResult calculate(ForecastView view, RunwayProfile profile) {
        try {
            return RunwayCalculator.calculate(RunwayInputs.input(view, profile));
        } catch (SimulationException e) {
            if (e.reason() == SimulationException.Reason.AMOUNT_OUT_OF_RANGE) {
                throw new ApiException(ErrorCode.AMOUNT_OUT_OF_RANGE);
            }
            throw e;
        }
    }
}
