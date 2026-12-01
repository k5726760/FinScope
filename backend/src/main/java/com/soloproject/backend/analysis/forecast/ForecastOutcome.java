package com.soloproject.backend.analysis.forecast;

import java.util.Objects;

import com.soloproject.backend.global.error.ErrorCode;

/**
 * {@link ForecastProvider#forecast}의 결과 (P5 5-7). 업무 오류(프로필 없음·관측 부족·금액 범위 초과)는 {@code ApiException},
 * 내부 오류는 예외 그대로이고, 여기에는 결과 또는 <b>일시적 제공 불가</b>만 담는다.
 */
public sealed interface ForecastOutcome {

    record Available(ForecastView view) implements ForecastOutcome {
        public Available {
            Objects.requireNonNull(view, "view");
        }
    }

    /**
     * 지금은 예측을 줄 수 없다(일시적). 사유를 보존해 P6이 사용자 안내를 고를 수 있게 한다.
     * 공개 오류 코드는 아직 정하지 않았다: {@link #defaultErrorCode()}는 SPEC §6의 기존 코드 중 가장 가까운
     * {@code 503 ANALYTICS_UNAVAILABLE}이지만, 그 기본 문구("분석 서버를 사용할 수 없습니다")는 분석 대기·데이터 변경과 뜻이 맞지 않는다
     * (P6에서 문구·코드 결정).
     */
    record Unavailable(UnavailableReason reason) implements ForecastOutcome {
        public Unavailable {
            Objects.requireNonNull(reason, "reason");
        }

        public ErrorCode defaultErrorCode() {
            return ErrorCode.ANALYTICS_UNAVAILABLE;
        }
    }

    enum UnavailableReason {
        /** 같은 사용자의 CLASSIFY·ANOMALY가 끝나지 않음 (D9). Python 장애가 아니라서 폴백하지 않는다 */
        ANALYSIS_PENDING,
        /** 응답을 받는 동안 데이터가 바뀌었고, 허용된 1회 재계산 뒤에도 또 바뀜 (D10) */
        DATA_CHANGED
    }
}
