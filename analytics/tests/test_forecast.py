"""단계 5 월 지출 예측 (SPEC §3.B, §3.D 장기 방향, API.md §7.3, AGENTS §9.1).

가짜 fixture만 쓴다.
"""

import itertools
import random
from datetime import date

import pytest
from fastapi.testclient import TestClient

from app.domain.forecast import BasisTransaction, InsufficientDataError, forecast
from app.main import app
from tests.conftest import AUTH_HEADERS

_ids = itertools.count(1)
AS_OF = date(2019, 10, 1)  # 기준 기간 2019-07-01 ~ 09-30 (92일), 대상 월 2019-10 (31일)


def tx(
    day: str,
    amount: int,
    expense_type: str = "VARIABLE",
    desc: str = "",
    billing_day: int | None = None,
    is_anomaly: bool = False,
    tx_id: int = 0,
) -> BasisTransaction:
    name = desc or f"shop {next(_ids)}"
    return BasisTransaction(
        transaction_id=tx_id or next(_ids),
        transacted_on=date.fromisoformat(day),
        normalized_description=name.lower(),
        description=name,
        amount_krw=amount,
        expense_type=expense_type,  # type: ignore[arg-type]
        billing_day=billing_day,
        is_anomaly=is_anomaly,
    )


def fixed(day: str, amount: int, desc: str, billing_day: int | None = None) -> BasisTransaction:
    return tx(day, amount, "FIXED", desc, billing_day if billing_day else int(day[-2:]))


def sample_month() -> list[BasisTransaction]:
    return [
        fixed("2019-07-01", 1_000_000, "Mortgage"),
        fixed("2019-08-01", 1_000_000, "Mortgage"),
        fixed("2019-09-01", 900_000, "Mortgage"),  # 금액이 바뀐 직후 → 최근 금액 사용
        fixed("2019-07-15", 50_000, "Phone"),
        fixed("2019-08-15", 50_000, "Phone"),
        fixed("2019-09-15", 50_000, "Phone"),
        tx("2019-07-10", 300_000),
        tx("2019-08-10", 320_000),
        tx("2019-09-10", 300_000),
        tx("2019-09-20", 500_000, is_anomaly=True),  # 평균에서 빼고 anomaly_total로
    ]


# ----- 계산식 -----


def test_hand_calculated_forecast() -> None:
    result = forecast(AS_OF, 92, 92, sample_month())

    assert result.fixed_monthly_total == 950_000
    assert result.variable_daily_average == "10000.00"  # 920,000 ÷ 92
    assert result.predicted_monthly_expense == 950_000 + 10_000 * 31
    assert result.long_term_monthly_expense == 950_000 + 304_375  # 10,000 × 30.4375
    assert result.anomaly_total == 500_000
    assert (result.target_month, result.observed_days) == ("2019-10", 92)
    assert (result.coverage_ratio, result.low_confidence) == ("1.00", False)
    assert [(i.name, i.amount, i.billing_day) for i in result.fixed_schedule] == [
        ("Mortgage", 900_000, 1),
        ("Phone", 50_000, 15),
    ]


def test_daily_average_divides_by_observed_days_not_calendar_days() -> None:
    result = forecast(AS_OF, 46, 92, [tx("2019-08-01", 460_000)])
    assert result.variable_daily_average == "10000.00"
    assert result.low_confidence is True  # 수집 비율 50%


def test_unclassified_is_excluded_from_both_totals() -> None:
    base = sample_month()
    with_unclassified = [*base, tx("2019-09-25", 777_777, "UNCLASSIFIED")]
    a, b = forecast(AS_OF, 92, 92, base), forecast(AS_OF, 92, 92, with_unclassified)
    assert (a.predicted_monthly_expense, a.fixed_monthly_total) == (
        b.predicted_monthly_expense,
        b.fixed_monthly_total,
    )


def test_anomalous_fixed_is_not_in_fixed_total() -> None:
    items = [
        fixed("2019-09-01", 900_000, "Mortgage"),
        tx("2019-09-05", 80_000, "FIXED", "Gym", 5, True),
    ]
    result = forecast(AS_OF, 92, 92, items)
    assert (result.fixed_monthly_total, result.anomaly_total) == (900_000, 80_000)


def test_no_transactions_gives_zero_forecast() -> None:
    result = forecast(AS_OF, 92, 92, [])
    assert (result.predicted_monthly_expense, result.long_term_monthly_expense) == (0, 0)
    assert (result.variable_daily_average, result.fixed_schedule, result.low_confidence) == (
        "0.00",
        [],
        False,
    )


# ----- 정밀도 (A2) -----


def test_exact_arithmetic_avoids_one_won_error_of_decimal_division() -> None:
    # 1,000,006 ÷ 62 × 31 = 500,003 (정확히 정수). Decimal 기본 정밀도(28자리)로 나누면
    # 500003.0000…01이 되어 올림 결과가 500,004가 된다. 정확한 유리수로 계산해야 한다.
    result = forecast(AS_OF, 62, 92, [tx("2019-08-01", 1_000_006)])
    assert result.predicted_monthly_expense == 500_003


def test_display_rounding_is_not_reused_for_prediction() -> None:
    # 1,000,004 ÷ 62 = 16129.096… → 출력 "16129.10". 출력값 × 31 = 500,003.1 → 500,004 (틀림).
    result = forecast(AS_OF, 62, 92, [tx("2019-08-01", 1_000_004)])
    assert result.variable_daily_average == "16129.10"
    assert result.predicted_monthly_expense == 500_002


def test_prediction_rounds_up_any_remaining_fraction() -> None:
    result = forecast(AS_OF, 92, 92, [tx("2019-08-01", 1)])  # 1/92 × 31 = 0.34
    assert (result.predicted_monthly_expense, result.long_term_monthly_expense) == (1, 1)


def test_daily_average_display_is_half_up() -> None:
    # 1,001 ÷ 40 = 25.025 → "25.03"
    assert (
        forecast(date(2019, 10, 1), 40, 92, [tx("2019-08-01", 1001)]).variable_daily_average
        == "25.03"
    )


# ----- 대상 월 일수와 장기 방향 -----


@pytest.mark.parametrize(
    ("as_of", "days"),
    [
        (date(2019, 2, 1), 28),
        (date(2020, 2, 1), 29),
        (date(2019, 4, 1), 30),
        (date(2019, 3, 1), 31),
    ],
)
def test_prediction_uses_actual_days_of_target_month(as_of: date, days: int) -> None:
    result = forecast(as_of, 92, 92, [tx("2019-08-01", 920_000)])
    assert result.predicted_monthly_expense == 10_000 * days


def test_long_term_expense_is_same_for_28_and_31_day_months() -> None:
    items = sample_month()
    feb, mar = forecast(date(2019, 2, 1), 92, 92, items), forecast(date(2019, 3, 1), 92, 92, items)
    assert feb.long_term_monthly_expense == mar.long_term_monthly_expense
    assert feb.predicted_monthly_expense != mar.predicted_monthly_expense


# ----- 관측 일수·수집 비율 -----


def test_observed_days_below_30_is_insufficient() -> None:
    with pytest.raises(InsufficientDataError, match="observed_days 29 < 30"):
        forecast(AS_OF, 29, 92, sample_month())
    assert forecast(AS_OF, 30, 92, sample_month()).observed_days == 30


@pytest.mark.parametrize(
    ("observed", "calendar", "ratio", "low"),
    [
        (81, 90, "0.90", False),  # 정확히 90% (1~3월 90일)
        (80, 90, "0.89", True),
        (83, 92, "0.90", False),  # 90.2%
        (82, 92, "0.89", True),  # 89.1%
        (89, 89, "1.00", False),  # 2~4월 89일 기간을 빠짐없이 수집
    ],
)
def test_coverage_ratio_threshold(observed: int, calendar: int, ratio: str, low: bool) -> None:
    result = forecast(AS_OF, observed, calendar, [tx("2019-08-01", 1000)])
    assert (result.coverage_ratio, result.low_confidence) == (ratio, low)


def test_coverage_display_rounds_but_judgement_uses_exact_ratio() -> None:
    # 179/200 = 0.895 → 출력 "0.90"이지만 90% 미만이라 low_confidence
    result = forecast(AS_OF, 179, 200, [tx("2019-08-01", 1000)])
    assert (result.coverage_ratio, result.low_confidence) == ("0.90", True)


# ----- UNCLASSIFIED 비율 (A1: 건수 기준, 분모 = 요청의 기준 기간 거래 전체) -----


def _with_unclassified(
    unclassified: int, others: int, anomalies: int = 0
) -> list[BasisTransaction]:
    items = [tx("2019-08-01", 1000, "UNCLASSIFIED") for _ in range(unclassified)]
    items += [tx("2019-08-02", 1000) for _ in range(others)]
    items += [tx("2019-08-03", 1000, is_anomaly=True) for _ in range(anomalies)]
    return items


@pytest.mark.parametrize(
    ("unclassified", "others", "anomalies", "low"),
    [
        (1, 9, 0, False),  # 정확히 10% → 넘지 않음
        (2, 18, 0, False),
        (2, 17, 0, True),  # 10.5%
        (1, 8, 0, True),  # 11.1%
        (1, 8, 1, False),  # 이상 거래도 분모에 들어간다 → 10%
        (0, 0, 0, False),  # 분모 0 → 이 조건은 해당 없음
    ],
)
def test_unclassified_share_threshold(
    unclassified: int, others: int, anomalies: int, low: bool
) -> None:
    result = forecast(AS_OF, 92, 92, _with_unclassified(unclassified, others, anomalies))
    assert result.low_confidence is low


def test_unclassified_and_coverage_rules_are_independent() -> None:
    assert forecast(AS_OF, 92, 92, _with_unclassified(1, 1)).low_confidence is True  # 비율만 위반
    assert forecast(AS_OF, 60, 92, _with_unclassified(0, 5)).low_confidence is True  # 수집률만 위반


# ----- fixed_schedule (A4) -----


def test_fixed_item_uses_latest_amount_and_description() -> None:
    items = [
        fixed("2019-07-03", 13_000, "Netflix"),
        tx("2019-09-03", 15_000, "FIXED", "NETFLIX", 3),
        tx("2019-08-03", 14_000, "FIXED", "netflix", 3),
    ]
    result = forecast(AS_OF, 92, 92, items)
    assert [(i.name, i.amount) for i in result.fixed_schedule] == [("NETFLIX", 15_000)]


def test_same_day_fixed_tie_breaks_by_transaction_id() -> None:
    items = [
        tx("2019-09-03", 15_000, "FIXED", "Gym", 3, tx_id=900_002),
        tx("2019-09-03", 16_000, "FIXED", "Gym", 3, tx_id=900_001),
    ]
    assert forecast(AS_OF, 92, 92, items).fixed_schedule[0].amount == 15_000
    assert forecast(AS_OF, 92, 92, items[::-1]).fixed_schedule[0].amount == 15_000


def test_stored_billing_day_of_latest_transaction_is_kept() -> None:
    items = [
        tx("2019-08-02", 1000, "FIXED", "Insure", 5),
        tx("2019-09-03", 1000, "FIXED", "Insure", 5),
    ]
    assert forecast(AS_OF, 92, 92, items).fixed_schedule[0].billing_day == 5


def test_missing_billing_day_falls_back_to_most_common_then_earliest_day() -> None:
    # 사용자가 FIXED로 확정한 거래는 billing_day가 없을 수 있다.
    items = [
        tx("2019-07-20", 1000, "FIXED", "Club", None),
        tx("2019-08-05", 1000, "FIXED", "Club", None),
        tx("2019-09-20", 1000, "FIXED", "Club", None),
    ]
    assert forecast(AS_OF, 92, 92, items).fixed_schedule[0].billing_day == 20
    tie = [
        tx("2019-08-20", 1000, "FIXED", "Pass", None),
        tx("2019-09-05", 1000, "FIXED", "Pass", None),
    ]
    assert forecast(AS_OF, 92, 92, tie).fixed_schedule[0].billing_day == 5


def test_result_does_not_depend_on_input_order() -> None:
    items = sample_month() + [tx(f"2019-08-{d:02d}", 1000 * d) for d in range(1, 29)]
    expected = forecast(AS_OF, 92, 92, items)
    rng = random.Random(3)
    for _ in range(20):
        shuffled = items[:]
        rng.shuffle(shuffled)
        assert forecast(AS_OF, 92, 92, shuffled) == expected


# ----- HTTP -----


def test_endpoint_returns_full_hand_calculated_response() -> None:
    transactions = [
        {
            "transaction_id": i + 1,
            "transacted_on": str(t.transacted_on),
            "normalized_description": t.normalized_description,
            "description": t.description,
            "amount_krw": t.amount_krw,
            "expense_type": t.expense_type,
            "billing_day": t.billing_day,
            "is_anomaly": t.is_anomaly,
        }
        for i, t in enumerate(sample_month())
    ]
    body = {
        "request_id": "req-forecast",
        "as_of_date": "2019-10-01",
        "ledger_version": 5,
        "analysis_version": 2,
        "profile_version": 1,
        "basis_start": "2019-07-01",
        "basis_end": "2019-09-30",
        "observed_days": 92,
        "basis_calendar_days": 92,
        "transactions": transactions,
    }
    response = TestClient(app).post("/internal/v1/forecasts", json=body, headers=AUTH_HEADERS)

    assert response.status_code == 200
    assert response.json() == {
        "analytics_version": "rules-v4.1",
        "ledger_version": 5,
        "analysis_version": 2,
        "profile_version": 1,
        "as_of_date": "2019-10-01",
        "target_month": "2019-10",
        "predicted_monthly_expense": 1_260_000,
        "long_term_monthly_expense": 1_254_375,
        "fixed_monthly_total": 950_000,
        "variable_daily_average": "10000.00",
        "fixed_schedule": [
            {"name": "Mortgage", "amount": 900_000, "billing_day": 1},
            {"name": "Phone", "amount": 50_000, "billing_day": 15},
        ],
        "anomaly_total": 500_000,
        "observed_days": 92,
        "coverage_ratio": "1.00",
        "low_confidence": False,
    }
