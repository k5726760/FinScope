package com.soloproject.backend.forecast;

import java.time.Clock;
import java.time.LocalDate;

import org.springframework.stereotype.Service;

import com.soloproject.backend.analysis.forecast.ForecastProvider;
import com.soloproject.backend.analysis.forecast.ForecastView;
import com.soloproject.backend.forecast.dto.ForecastResponseView;
import com.soloproject.backend.global.config.TimeConfig;

/**
 * 예측 조회 (API §5.1, P6-2). 분석을 다시 구현하지 않고 {@link ForecastProvider}를 <b>한 번만</b> 부른다(상위 재시도 없음, SPEC §1.4).
 * <p>{@code @Transactional}을 두지 않는다: Provider는 활성 DB 트랜잭션 안에서 부르면 거부하며, 자기 읽기 트랜잭션·HTTP·버전 재확인을
 * 스스로 나눈다. 결과는 Provider의 마지막 정합성 확인 시점(T1) 기준이고 응답 시점까지의 최신성은 보장하지 않는다. 조회는 쓰기를 하지 않는다.
 */
@Service
public class ForecastQueryService {

    private final ForecastProvider provider;
    private final Clock clock;

    public ForecastQueryService(ForecastProvider provider, Clock clock) {
        this.provider = provider;
        this.clock = clock;
    }

    public ForecastResponseView get(long userId) {
        ForecastView view = ForecastViewMapper.requireAvailable(provider.forecast(userId));
        return ForecastViewMapper.response(view, LocalDate.now(clock.withZone(TimeConfig.BUSINESS_ZONE)));
    }
}
