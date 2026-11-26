"""월 지출 예측 (SPEC §3.B, §3.D 장기 방향, API.md §7.3).

- 기준 기간: as_of_date가 속한 달 이전에 마감된 최근 N개월. 대상 월: as_of_date가 속한 달.
- 관측 일수 30일 미만 → 422 INSUFFICIENT_TRANSACTION_DATA (Core가 먼저 막지만 Analytics도 거부).
- fixed_monthly_total = 기준 기간 FIXED 항목(정규화 description)별 가장 최근 금액의 합
- variable_daily_average = 기준 기간 VARIABLE 지출 합계 ÷ 관측 일수 (정확한 유리수)
- predicted = fixed + 일평균 × 대상 월 실제 일수 → 원 단위 올림
- long_term = fixed + 일평균 × 30.4375 → 원 단위 올림
- 제외: is_anomaly = true(anomaly_total로 따로 합산), UNCLASSIFIED.
  집계 제외 거래(is_excluded)는 Core가 보내지 않는다.
- low_confidence: 수집 비율(observed_days ÷ basis_calendar_days) < 90%
                  또는 UNCLASSIFIED 건수 ÷ 전체 건수 > 10%
                  (P4 결정 A1, 분모 0이면 이 조건은 해당 없음)
"""

from collections import defaultdict
from collections.abc import Sequence
from dataclasses import dataclass
from datetime import date
from fractions import Fraction
from typing import Literal

from app.domain.classification import most_common_day
from app.domain.dates import days_in_month
from app.money import AVERAGE_DAYS_PER_MONTH, ceil_won, to_decimal_string

MIN_OBSERVED_DAYS = 30
MIN_COVERAGE = Fraction(9, 10)
MAX_UNCLASSIFIED_SHARE = Fraction(1, 10)


class InsufficientDataError(ValueError):
    """관측 일수 부족. API 계층이 422 INSUFFICIENT_TRANSACTION_DATA로 바꾼다."""


@dataclass(frozen=True)
class BasisTransaction:
    transaction_id: int
    transacted_on: date
    normalized_description: str
    description: str
    amount_krw: int
    expense_type: Literal["FIXED", "VARIABLE", "UNCLASSIFIED"]
    billing_day: int | None
    is_anomaly: bool


@dataclass(frozen=True)
class FixedScheduleItem:
    name: str
    amount: int
    billing_day: int


@dataclass(frozen=True)
class Forecast:
    target_month: str
    predicted_monthly_expense: int
    long_term_monthly_expense: int
    fixed_monthly_total: int
    variable_daily_average: str
    fixed_schedule: list[FixedScheduleItem]
    anomaly_total: int
    observed_days: int
    coverage_ratio: str
    low_confidence: bool


def _fixed_schedule(
    transactions: Sequence[BasisTransaction],
) -> list[tuple[str, FixedScheduleItem]]:
    groups: dict[str, list[BasisTransaction]] = defaultdict(list)
    for tx in transactions:
        if tx.expense_type == "FIXED" and not tx.is_anomaly:
            groups[tx.normalized_description].append(tx)
    items: list[tuple[str, FixedScheduleItem]] = []
    for key, group in groups.items():
        # 가장 최근 거래: 거래일이 늦은 것, 같으면 transaction_id가 큰 것 (입력 순서와 무관)
        latest = max(group, key=lambda tx: (tx.transacted_on, tx.transaction_id))
        # 결제일: 저장된 분류 결과(최근 거래의 billing_day)를 우선한다. 없으면(예: 사용자 확정)
        # 기준 기간 발생일의 최빈값, 동률이면 가장 이른 날 (P4 결정 A4)
        billing_day = latest.billing_day or most_common_day(tx.transacted_on.day for tx in group)
        items.append((key, FixedScheduleItem(latest.description, latest.amount_krw, billing_day)))
    items.sort(key=lambda pair: (pair[1].billing_day, pair[0]))
    return items


def forecast(
    as_of_date: date,
    observed_days: int,
    basis_calendar_days: int,
    transactions: Sequence[BasisTransaction],
) -> Forecast:
    if observed_days < MIN_OBSERVED_DAYS:
        raise InsufficientDataError(f"observed_days {observed_days} < {MIN_OBSERVED_DAYS}")

    schedule = _fixed_schedule(transactions)
    fixed_total = sum(item.amount for _, item in schedule)
    variable_total = sum(
        tx.amount_krw for tx in transactions if tx.expense_type == "VARIABLE" and not tx.is_anomaly
    )
    anomaly_total = sum(tx.amount_krw for tx in transactions if tx.is_anomaly)

    daily_average = Fraction(variable_total, observed_days)
    target_days = days_in_month(as_of_date.year, as_of_date.month)
    predicted = ceil_won(fixed_total + daily_average * target_days)
    long_term = ceil_won(fixed_total + daily_average * AVERAGE_DAYS_PER_MONTH)

    coverage = Fraction(observed_days, basis_calendar_days)
    unclassified = sum(1 for tx in transactions if tx.expense_type == "UNCLASSIFIED")
    too_many_unclassified = bool(transactions) and (
        Fraction(unclassified, len(transactions)) > MAX_UNCLASSIFIED_SHARE
    )

    return Forecast(
        target_month=f"{as_of_date.year:04d}-{as_of_date.month:02d}",
        predicted_monthly_expense=predicted,
        long_term_monthly_expense=long_term,
        fixed_monthly_total=fixed_total,
        variable_daily_average=to_decimal_string(daily_average, 2),
        fixed_schedule=[item for _, item in schedule],
        anomaly_total=anomaly_total,
        observed_days=observed_days,
        coverage_ratio=to_decimal_string(coverage, 2),
        low_confidence=coverage < MIN_COVERAGE or too_many_unclassified,
    )
