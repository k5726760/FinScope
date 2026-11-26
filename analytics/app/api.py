"""내부 Analytics API 라우터 (API.md §7.2~7.4).

요청 모델 → 순수 도메인 함수 → 응답 모델로 옮기기만 한다. 받은 버전 값은 그대로 돌려준다.
인증은 `app.security` 미들웨어가 먼저 검사한다.
"""

from fastapi import APIRouter, Security

from app.domain import anomaly, classification, forecast
from app.errors import InsufficientTransactionDataError
from app.openapi_docs import ERROR_RESPONSES, FORECAST_ERROR_RESPONSES
from app.schemas.anomaly import AnomalyDetectionRequest, AnomalyDetectionResponse, AnomalyResultOut
from app.schemas.classification import (
    ClassificationRequest,
    ClassificationResponse,
    ClassificationResultOut,
)
from app.schemas.forecast import FixedScheduleItemOut, ForecastRequest, ForecastResponse
from app.security import internal_token_scheme
from app.version import ANALYTICS_VERSION

router = APIRouter(prefix="/internal/v1", dependencies=[Security(internal_token_scheme)])


@router.post("/classifications", response_model=ClassificationResponse, responses=ERROR_RESPONSES)
def classify(request: ClassificationRequest) -> ClassificationResponse:
    targets = [
        classification.ClassificationTarget(
            expense=classification.Expense(
                t.transaction_id,
                t.transacted_on,
                t.normalized_description,
                t.category,
                t.amount_krw,
            ),
            version=t.version,
            is_user_overridden=t.is_user_overridden,
        )
        for t in request.targets
    ]
    history = [
        classification.Expense(
            h.transaction_id, h.transacted_on, h.normalized_description, h.category, h.amount_krw
        )
        for h in request.history
    ]
    results = classification.classify(targets, history)
    return ClassificationResponse(
        analytics_version=ANALYTICS_VERSION,
        ledger_version=request.ledger_version,
        results=[
            ClassificationResultOut(
                transaction_id=r.transaction_id,
                version=r.version,
                expense_type=r.expense_type,
                classification_reason=r.classification_reason,
                billing_day=r.billing_day,
            )
            for r in results
        ],
    )


@router.post("/forecasts", response_model=ForecastResponse, responses=FORECAST_ERROR_RESPONSES)
def predict(request: ForecastRequest) -> ForecastResponse:
    transactions = [
        forecast.BasisTransaction(
            transaction_id=t.transaction_id,
            transacted_on=t.transacted_on,
            normalized_description=t.normalized_description,
            description=t.description,
            amount_krw=t.amount_krw,
            expense_type=t.expense_type,
            billing_day=t.billing_day,
            is_anomaly=t.is_anomaly,
        )
        for t in request.transactions
    ]
    try:
        result = forecast.forecast(
            request.as_of_date, request.observed_days, request.basis_calendar_days, transactions
        )
    except forecast.InsufficientDataError as exc:
        raise InsufficientTransactionDataError(str(exc)) from exc
    return ForecastResponse(
        analytics_version=ANALYTICS_VERSION,
        ledger_version=request.ledger_version,
        analysis_version=request.analysis_version,
        profile_version=request.profile_version,
        as_of_date=request.as_of_date,
        target_month=result.target_month,
        predicted_monthly_expense=result.predicted_monthly_expense,
        long_term_monthly_expense=result.long_term_monthly_expense,
        fixed_monthly_total=result.fixed_monthly_total,
        variable_daily_average=result.variable_daily_average,
        fixed_schedule=[
            FixedScheduleItemOut(name=i.name, amount=i.amount, billing_day=i.billing_day)
            for i in result.fixed_schedule
        ],
        anomaly_total=result.anomaly_total,
        observed_days=result.observed_days,
        coverage_ratio=result.coverage_ratio,
        low_confidence=result.low_confidence,
    )


@router.post(
    "/anomaly-detections", response_model=AnomalyDetectionResponse, responses=ERROR_RESPONSES
)
def detect_anomalies(request: AnomalyDetectionRequest) -> AnomalyDetectionResponse:
    targets = [
        anomaly.AnomalyTarget(
            expense=anomaly.VariableExpense(
                t.transaction_id, t.transacted_on, t.category, t.amount_krw
            ),
            version=t.version,
        )
        for t in request.targets
    ]
    baseline = [
        anomaly.VariableExpense(b.transaction_id, b.transacted_on, b.category, b.amount_krw)
        for b in request.baseline
    ]
    results = anomaly.detect(targets, baseline)
    return AnomalyDetectionResponse(
        analytics_version=ANALYTICS_VERSION,
        ledger_version=request.ledger_version,
        results=[
            AnomalyResultOut(
                transaction_id=r.transaction_id,
                version=r.version,
                is_anomaly=r.is_anomaly,
                anomaly_reason=r.anomaly_reason,
                anomaly_score=r.anomaly_score,
                sample_size=r.sample_size,
                sample_mean=r.sample_mean,
                sample_std=r.sample_std,
            )
            for r in results
        ],
    )
