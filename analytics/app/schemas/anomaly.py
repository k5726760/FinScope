"""`POST /internal/v1/anomaly-detections` 계약 (API.md §7.4).

요청당 `targets` 200건, `baseline` 5,000건 이하. 넘으면 400 INVALID_REQUEST로 거부하고
받은 데이터를 자르거나 표본을 뽑지 않는다. `BASELINE_TOO_LARGE`는 Core가 정하는 상태라서
Analytics 응답에는 나오지 않는다 (P5, API.md §7.4).
"""

from typing import Literal, Self

from pydantic import Field, model_validator

from app.schemas.common import (
    AmountKrw,
    AnalysisRequest,
    Bool,
    ContractModel,
    DecimalString,
    IsoDate,
    NonEmptyStr,
    NonNegativeInt,
    TransactionId,
    ensure_unique_ids,
)

MAX_TARGETS = 200
MAX_BASELINE = 5000


class AnomalyTargetIn(ContractModel):
    transaction_id: TransactionId
    version: NonNegativeInt
    transacted_on: IsoDate
    category: NonEmptyStr
    amount_krw: AmountKrw


class AnomalyBaselineIn(ContractModel):
    transaction_id: TransactionId
    transacted_on: IsoDate
    category: NonEmptyStr
    amount_krw: AmountKrw


class AnomalyDetectionRequest(AnalysisRequest):
    targets: list[AnomalyTargetIn] = Field(max_length=MAX_TARGETS)
    baseline: list[AnomalyBaselineIn] = Field(max_length=MAX_BASELINE)

    @model_validator(mode="after")
    def _check_ids(self) -> Self:
        ensure_unique_ids((t.transaction_id for t in self.targets), "targets")
        ensure_unique_ids((b.transaction_id for b in self.baseline), "baseline")
        targets = {t.transaction_id: t for t in self.targets}
        for item in self.baseline:
            target = targets.get(item.transaction_id)
            if target is not None and (
                target.transacted_on,
                target.category,
                target.amount_krw,
            ) != (
                item.transacted_on,
                item.category,
                item.amount_krw,
            ):
                raise ValueError(
                    f"transaction_id {item.transaction_id} differs between targets and baseline"
                )
        return self


class AnomalyResultOut(ContractModel):
    transaction_id: TransactionId
    version: NonNegativeInt
    is_anomaly: Bool
    anomaly_reason: Literal["Z_SCORE", "INSUFFICIENT_SAMPLES", "ZERO_VARIANCE"] | None
    anomaly_score: DecimalString | None
    sample_size: NonNegativeInt
    sample_mean: DecimalString | None
    sample_std: DecimalString | None


class AnomalyDetectionResponse(ContractModel):
    analytics_version: NonEmptyStr
    ledger_version: NonNegativeInt
    results: list[AnomalyResultOut]
