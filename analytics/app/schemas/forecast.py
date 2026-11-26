"""`POST /internal/v1/forecasts` 계약 (API.md §7.3).

관측 일수(`observed_days`)와 수집 기간 합집합은 Core가 계산해 보낸다 (SPEC §3.B, P4 결정 C3).
Analytics는 수집 기간 목록을 받지 않고, 관측 일수를 거래일 수나 달력 일수로 바꿔 세지 않는다.
`source`·`basis_months`는 Core가 응답·스냅샷에 붙이는 값이라 이 계약에 없다 (P4 결정 C2).
"""

from datetime import timedelta
from typing import Literal, Self

from pydantic import Field, model_validator

from app.domain.dates import month_start
from app.schemas.common import (
    AmountKrw,
    AnalysisRequest,
    BillingDay,
    Bool,
    ContractModel,
    DecimalString,
    IsoDate,
    NonEmptyStr,
    NonNegativeInt,
    TransactionId,
    ensure_unique_ids,
)


class ForecastTransactionIn(ContractModel):
    transaction_id: TransactionId
    transacted_on: IsoDate
    normalized_description: NonEmptyStr
    description: NonEmptyStr
    amount_krw: AmountKrw
    expense_type: Literal["FIXED", "VARIABLE", "UNCLASSIFIED"]
    billing_day: BillingDay | None
    is_anomaly: Bool


class ForecastRequest(AnalysisRequest):
    analysis_version: NonNegativeInt
    profile_version: NonNegativeInt
    basis_start: IsoDate
    basis_end: IsoDate
    observed_days: NonNegativeInt
    basis_calendar_days: NonNegativeInt = Field(ge=1)
    transactions: list[ForecastTransactionIn]

    @model_validator(mode="after")
    def _check_basis(self) -> Self:
        # 기준 기간 = as_of_date가 속한 달 이전에 마감된 최근 N개월 (SPEC §3.B)
        if self.basis_start.day != 1 or self.basis_start > self.basis_end:
            raise ValueError("basis_start must be the first day of a month on or before basis_end")
        if self.basis_end != month_start(self.as_of_date) - timedelta(days=1):
            raise ValueError("basis_end must be the last day before the month of as_of_date")
        if self.basis_calendar_days != (self.basis_end - self.basis_start).days + 1:
            raise ValueError("basis_calendar_days must equal the basis period length")
        if self.observed_days > self.basis_calendar_days:
            raise ValueError("observed_days must not exceed basis_calendar_days")
        ensure_unique_ids((t.transaction_id for t in self.transactions), "transactions")
        for tx in self.transactions:
            if not self.basis_start <= tx.transacted_on <= self.basis_end:
                raise ValueError(f"transaction_id {tx.transaction_id} is outside the basis period")
        return self


class FixedScheduleItemOut(ContractModel):
    name: NonEmptyStr
    amount: AmountKrw
    billing_day: BillingDay


class ForecastResponse(ContractModel):
    analytics_version: NonEmptyStr
    ledger_version: NonNegativeInt
    analysis_version: NonNegativeInt
    profile_version: NonNegativeInt
    as_of_date: IsoDate
    target_month: str = Field(pattern=r"^\d{4}-\d{2}$")
    predicted_monthly_expense: NonNegativeInt
    long_term_monthly_expense: NonNegativeInt
    fixed_monthly_total: NonNegativeInt
    variable_daily_average: DecimalString
    fixed_schedule: list[FixedScheduleItemOut]
    anomaly_total: NonNegativeInt
    observed_days: NonNegativeInt
    coverage_ratio: DecimalString
    low_confidence: Bool
