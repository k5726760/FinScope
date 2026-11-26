"""`POST /internal/v1/classifications` 계약 (API.md §7.2)."""

from typing import Literal, Self

from pydantic import model_validator

from app.schemas.common import (
    AmountKrw,
    AnalysisRequest,
    BillingDay,
    Bool,
    ContractModel,
    IsoDate,
    NonEmptyStr,
    NonNegativeInt,
    TransactionId,
    ensure_unique_ids,
)


class ClassificationTargetIn(ContractModel):
    transaction_id: TransactionId
    version: NonNegativeInt
    transacted_on: IsoDate
    normalized_description: NonEmptyStr
    category: NonEmptyStr
    amount_krw: AmountKrw
    is_user_overridden: Bool


class ClassificationHistoryIn(ContractModel):
    transaction_id: TransactionId
    transacted_on: IsoDate
    normalized_description: NonEmptyStr
    category: NonEmptyStr
    amount_krw: AmountKrw


class ClassificationRequest(AnalysisRequest):
    targets: list[ClassificationTargetIn]
    history: list[ClassificationHistoryIn]

    @model_validator(mode="after")
    def _check_ids(self) -> Self:
        ensure_unique_ids((t.transaction_id for t in self.targets), "targets")
        ensure_unique_ids((h.transaction_id for h in self.history), "history")
        # 같은 거래가 targets와 history에 함께 오면 내용이 같아야 한다 (P4 입력 검증).
        targets = {t.transaction_id: t for t in self.targets}
        for past in self.history:
            target = targets.get(past.transaction_id)
            if target is not None and (
                target.transacted_on,
                target.normalized_description,
                target.category,
                target.amount_krw,
            ) != (past.transacted_on, past.normalized_description, past.category, past.amount_krw):
                raise ValueError(
                    f"transaction_id {past.transaction_id} differs between targets and history"
                )
        return self


class ClassificationResultOut(ContractModel):
    transaction_id: TransactionId
    version: NonNegativeInt
    expense_type: Literal["FIXED", "VARIABLE"]
    classification_reason: Literal["CATEGORY_RULE", "RECURRING_PATTERN", "DEFAULT"]
    billing_day: BillingDay | None


class ClassificationResponse(ContractModel):
    analytics_version: NonEmptyStr
    ledger_version: NonNegativeInt
    results: list[ClassificationResultOut]
