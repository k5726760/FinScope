"""D1 회귀 평가 도구 테스트 (DATASET §5, 2026-12-08 재구현).

직접 만든 인공 거래만 쓴다. 실제 Kaggle 파일·DB·서버·네트워크를 쓰지 않는다.
기대값은 평가 도구·분석 함수를 부르지 않고 주석의 산술로 따로 구했다(환율 1 USD = 1,345 KRW).
"""

import hashlib
import json
from datetime import UTC, date, datetime
from fractions import Fraction
from pathlib import Path

import pytest

from app.domain.anomaly import AnomalyJudgement
from training import eval_baseline as ev
from training.eval_baseline import EvalError

HEADER = "Date,Description,Amount,Transaction Type,Category,Account Name"
FIXED_TIME = datetime(2026, 12, 8, 0, 0, tzinfo=UTC)
OTHER_TIME = datetime(2026, 12, 9, 12, 30, tzinfo=UTC)


def csv_bytes(lines: list[str]) -> bytes:
    return ("\n".join([HEADER, *lines]) + "\n").encode("utf-8")


# 기본 인공 데이터: 수집 기간 2020-01-01 ~ 2020-04-30, 평가 월 2020-04 (기준 기간 2020-01~03, 91일)
BASIC = [
    "01/01/2020,Fake Landlord,1000.00,debit,Mortgage & Rent,Fake Checking",
    "01/10/2020,Fake Grocer,10.00,debit,Groceries,Fake Card",
    "02/01/2020,Fake Landlord,1000.00,debit,Mortgage & Rent,Fake Checking",
    "02/10/2020,Fake Grocer,20.00,debit,Groceries,Fake Card",
    "03/01/2020,Fake Landlord,1100.00,debit,Mortgage & Rent,Fake Checking",
    "03/10/2020,Fake Grocer,30.00,debit,Groceries,Fake Card",
    "03/15/2020,Fake Card Payoff,500.00,debit,Credit Card Payment,Fake Checking",
    "03/31/2020,Fake Grocer,5.00,debit,Groceries,Fake Card",  # 기준 기간 마지막 날
    "04/01/2020,Fake Landlord,1200.00,debit,Mortgage & Rent,Fake Checking",  # 대상 월 첫날
    "04/10/2020,Fake Grocer,40.00,debit,Groceries,Fake Card",
    "04/15/2020,Fake Card Payoff,500.00,credit,Credit Card Payment,Fake Card",
    "04/30/2020,Fake Grocer,1.00,debit,Groceries,Fake Card",  # 대상 월 마지막 날
    "04/30/2020,Fake Payroll,2000.00,credit,Paycheck,Fake Checking",
]
# 손 계산 (기준 기간 2020-01-01~03-31 = 31 + 29 + 31 = 91일, 관측 91일)
#   고정비: Mortgage & Rent는 카테고리 규칙 FIXED, 기준 기간 가장 최근 03-01 $1,100 → 1,479,500원
#   변동비: $10 + $20 + $30 + $5 = $65 → 87,425원, 일평균 87,425 / 91 = 960.714… → "960.71"
#   예측: 1,479,500 + 87,425 × 30 / 91 = 1,479,500 + 28,821.43 → 올림 1,508,322
#   장기: 1,479,500 + 87,425 × 30.4375 / 91 = 1,479,500 + 29,241.74 → 올림 1,508,742
#   실제(04월): $1,200 + $40 + $1 = 1,614,000 + 53,800 + 1,345 = 1,669,145 (카드대금·급여 제외)
#   오차: 1,508,322 − 1,669,145 = −160,823
BASIC_PREDICTED = 1_508_322
BASIC_LONG_TERM = 1_508_742
BASIC_ACTUAL = 1_669_145


def evaluate_basic(lines: list[str]) -> dict[str, object]:
    return ev.evaluate(csv_bytes(lines), "fake.csv", "2020-04", "2020-04", date(2020, 4, 1))


def only_month(result: dict[str, object]) -> dict[str, object]:
    monthly = result["monthly"]
    assert isinstance(monthly, list) and len(monthly) == 1
    entry = monthly[0]
    assert isinstance(entry, dict)
    return entry


# ================================================================== 입력 및 전처리


def test_valid_input_is_converted_with_fixed_rate_and_card_payment_excluded() -> None:
    rows, summary = ev.load_rows(
        csv_bytes(
            [
                "01/01/2020,Fake A,10.10,debit,Groceries,Fake Card",  # 13,584.5 → 13,585
                "01/02/2020,Fake B,1.75,debit,Groceries,Fake Card",  # 2,353.75 → 2,354
                "01/03/2020,Fake Pay,500.00,debit,Credit Card Payment,Fake Checking",
                "01/03/2020,Fake Pay,500.00,credit,Credit Card Payment,Fake Card",
                "01/04/2020,Fake Payroll,2000,credit,Paycheck,Fake Checking",
            ]
        )
    )
    assert [r.amount_krw for r in rows] == [13_585, 2_354, 672_500, 672_500, 2_690_000]
    assert [r.is_excluded for r in rows] == [False, False, True, True, False]
    assert summary["card_payment_excluded_rows"] == 2
    assert summary["expense_rows_after_card_payment_exclusion"] == 2
    assert summary["income_rows_after_card_payment_exclusion"] == 1
    assert summary["category_count"] == 3


@pytest.mark.parametrize(
    ("line", "reason"),
    [
        ("02/30/2020,Fake,5.00,debit,Groceries,Fake Card", "INVALID_DATE"),
        ("01/05/2020,Fake,-5.00,debit,Groceries,Fake Card", "INVALID_AMOUNT"),
        ("01/05/2020,Fake,5.001,debit,Groceries,Fake Card", "INVALID_AMOUNT"),
        ("01/05/2020,Fake,5.00,refund,Groceries,Fake Card", "UNKNOWN_TRANSACTION_TYPE"),
        ("01/05/2020,,5.00,debit,Groceries,Fake Card", "MISSING_FIELD"),
    ],
)
def test_failed_rows_stop_evaluation_without_row_content(line: str, reason: str) -> None:
    with pytest.raises(EvalError) as error:
        ev.load_rows(csv_bytes(["01/01/2020,Fake Ok,1.00,debit,Groceries,Fake Card", line]))
    assert reason in str(error.value)
    assert "행 [3]" in str(error.value)
    assert "Fake" not in str(error.value)


def test_unknown_category_is_not_guessed() -> None:
    with pytest.raises(EvalError, match="표준 카테고리"):
        ev.load_rows(csv_bytes(["01/01/2020,Fake Pet Shop,9.00,debit,Pets,Fake Card"]))


def test_wrong_header_and_empty_input_are_rejected() -> None:
    with pytest.raises(EvalError, match="입력 형식"):
        ev.load_rows(b"Date,Amount\n01/01/2020,1.00\n")
    with pytest.raises(EvalError, match="유효한 거래"):
        ev.load_rows(csv_bytes([]))


def test_input_file_is_not_modified(tmp_path: Path) -> None:
    source = write_input(tmp_path, BASIC)
    before = hashlib.sha256(source.read_bytes()).hexdigest()
    ev.run(source, tmp_path / "out" / "r.json", FIXED_TIME, "2020-04", "2020-04", date(2020, 4, 1))
    assert hashlib.sha256(source.read_bytes()).hexdigest() == before


# ================================================================== 평가 기간


def test_default_range_is_18_months_in_order_across_year_boundary() -> None:
    months = ev.month_range(ev.DEFAULT_START_MONTH, ev.DEFAULT_END_MONTH)
    assert len(months) == 18
    assert months[0] == (2018, 4) and months[-1] == (2019, 9)
    assert months[8:10] == [(2018, 12), (2019, 1)]
    assert months == sorted(months)


@pytest.mark.parametrize(
    ("start", "end"),
    [("2018-13", "2019-01"), ("18-04", "2019-01"), ("2019-02", "2019-01"), ("2018/04", "2019-01")],
)
def test_invalid_month_ranges_are_rejected(start: str, end: str) -> None:
    with pytest.raises(EvalError):
        ev.month_range(start, end)


def test_forecast_inputs_use_only_rows_before_as_of_date() -> None:
    rows, _ = ev.load_rows(csv_bytes(BASIC))
    inputs = ev.build_forecast_inputs(rows, date(2020, 4, 1), ev.collection_period(rows))

    assert inputs.latest_input_date == date(2020, 3, 31)  # 기준 기간 마지막 날은 포함
    assert inputs.basis_start == date(2020, 1, 1) and inputs.basis_end == date(2020, 3, 31)
    assert inputs.observed_days == inputs.basis_calendar_days == 91
    assert all(t.transacted_on < date(2020, 4, 1) for t in inputs.transactions)
    # 카드대금(03-15)은 빠지고, 기준 기간 지출 7건(임대 3 + 식료품 4)만 들어간다
    assert len(inputs.transactions) == 7


def test_as_of_date_must_be_first_day_of_month() -> None:
    rows, _ = ev.load_rows(csv_bytes(BASIC))
    with pytest.raises(EvalError, match="1일"):
        ev.build_forecast_inputs(rows, date(2020, 4, 2), ev.collection_period(rows))


def test_month_boundaries_and_hand_computed_forecast() -> None:
    entry = only_month(evaluate_basic(BASIC))

    assert entry["status"] == "OK"
    assert entry["predicted_monthly_expense"] == BASIC_PREDICTED  # 04-01 임대료 $1,200은 입력 아님
    assert entry["long_term_monthly_expense"] == BASIC_LONG_TERM
    assert entry["fixed_monthly_total"] == 1_479_500
    assert entry["fixed_schedule"] == [{"amount": 1_479_500, "billing_day": 1}]
    assert entry["variable_daily_average"] == "960.71"
    assert entry["coverage_ratio"] == "1.00" and entry["low_confidence"] is False
    assert entry["actual_monthly_expense"] == BASIC_ACTUAL  # 04-01·04-30 포함
    assert entry["actual_transaction_count"] == 3
    assert entry["error"] == BASIC_PREDICTED - BASIC_ACTUAL == -160_823
    # |오차| / 실제 × 100 = 160,823 / 16,691.45 = 9.635111… → "9.6351"
    assert entry["abs_percentage_error"] == "9.6351"
    assert Fraction(160_823 * 100, BASIC_ACTUAL) == Fraction(16_082_300, 1_669_145)


def test_future_rows_do_not_change_past_inputs_or_results() -> None:
    base = evaluate_basic(BASIC)
    future = [
        "05/01/2020,Fake Landlord,9999.00,debit,Mortgage & Rent,Fake Checking",
        "05/02/2020,Fake Grocer,5000.00,debit,Groceries,Fake Card",
        "06/30/2020,Fake Grocer,1.00,debit,Groceries,Fake Card",
    ]
    changed = evaluate_basic(BASIC + future)

    assert changed["collection_period"] == ["2020-01-01", "2020-06-30"]
    assert only_month(changed) == only_month(base)
    assert changed["demo_forecast"] == base["demo_forecast"]


def test_target_month_rows_affect_only_the_actual_value() -> None:
    base = only_month(evaluate_basic(BASIC))
    extra = only_month(
        evaluate_basic(BASIC + ["04/20/2020,Fake Grocer,100.00,debit,Groceries,Fake Card"])
    )

    for key in (
        "predicted_monthly_expense",
        "long_term_monthly_expense",
        "fixed_monthly_total",
        "variable_daily_average",
        "observed_days",
        "basis_transaction_count",
    ):
        assert extra[key] == base[key]
    assert extra["actual_monthly_expense"] == BASIC_ACTUAL + 134_500


def test_insufficient_observed_days_are_recorded_not_forecast() -> None:
    lines = [
        "03/15/2020,Fake Grocer,10.00,debit,Groceries,Fake Card",  # 수집 시작 → 기준 기간 17일
        "04/01/2020,Fake Landlord,1200.00,debit,Mortgage & Rent,Fake Checking",
        "04/30/2020,Fake Payroll,2000.00,credit,Paycheck,Fake Checking",
    ]
    result = evaluate_basic(lines)
    entry = only_month(result)

    assert entry["status"] == "INSUFFICIENT_TRANSACTION_DATA"
    assert entry["observed_days"] == 17
    assert "predicted_monthly_expense" not in entry
    metrics = result["forecast_metrics"]
    assert isinstance(metrics, dict)
    assert metrics["months_evaluated"] == 0
    assert metrics["months_insufficient_data"] == ["2020-04"]
    assert metrics["mape_percent"] is None


def test_evaluation_month_outside_collection_period_is_rejected() -> None:
    with pytest.raises(EvalError, match="수집 기간"):
        ev.evaluate(csv_bytes(BASIC), "fake.csv", "2020-04", "2020-05", date(2020, 4, 1))


# ================================================================== 평가 계산


def metric_entry(month: str, actual: int, error: int) -> dict[str, object]:
    return {"target_month": month, "status": "OK", "actual_monthly_expense": actual, "error": error}


def test_metrics_match_hand_computation_and_skip_zero_actual_for_mape() -> None:
    metrics = ev.compute_forecast_metrics(
        [
            metric_entry("2020-01", 100, 10),  # 10%
            metric_entry("2020-02", 200, -30),  # 15%
            metric_entry("2020-03", 0, 5),  # MAPE 제외, MAE·RMSE 포함
            {"target_month": "2020-04", "status": "INSUFFICIENT_TRANSACTION_DATA"},
        ]
    )
    assert metrics["mape_percent"] == "12.5000"  # (10 + 15) / 2
    assert metrics["mape_percent_1dp"] == "12.5"
    assert metrics["mape_percent_fraction"] == "25/2"  # 정확한 유리수 (10 + 15) / 2
    assert metrics["max_abs_error_percent"] == "15.0000"
    assert metrics["max_abs_error_percent_1dp"] == "15.0"
    assert metrics["max_abs_error_month"] == "2020-02"
    assert metrics["max_abs_error_sign"] == "UNDER"
    assert metrics["mae"] == "15.00"  # (10 + 30 + 5) / 3
    assert metrics["rmse"] == "18.48"  # √((100 + 900 + 25) / 3) = √341.67 = 18.484…
    assert metrics["months_evaluated"] == 3
    assert metrics["months_zero_actual_excluded_from_mape"] == ["2020-03"]
    assert metrics["months_insufficient_data"] == ["2020-04"]


def test_metric_ties_pick_the_earliest_month() -> None:
    metrics = ev.compute_forecast_metrics(
        [metric_entry("2020-02", 100, 20), metric_entry("2020-01", 100, -20)]
    )
    assert metrics["max_abs_error_month"] == "2020-01"
    assert metrics["max_abs_error_sign"] == "UNDER"


def test_monthly_values_and_overall_metric_are_consistent() -> None:
    result = evaluate_basic(BASIC)
    metrics = result["forecast_metrics"]
    assert isinstance(metrics, dict)
    assert metrics["mape_percent"] == only_month(result)["abs_percentage_error"] == "9.6351"
    # 160,823 × 100 ÷ 1,669,145 = 9.63511… → 1자리 9.6
    assert Fraction(str(metrics["mape_percent_fraction"])) == Fraction(160_823 * 100, BASIC_ACTUAL)
    assert metrics["mape_percent_1dp"] == "9.6"
    assert metrics["mae"] == "160823.00"


ANOMALY_LINES = (
    # Shopping $10~$19 10건(01-01~01-10) 뒤 01-20 $100: 표본 10건, z ≈ 28 ≥ 2.5 → 이상
    [f"01/{d:02d}/2020,Fake Store,{9 + d}.00,debit,Shopping,Fake Card" for d in range(1, 11)]
    + ["01/20/2020,Fake Store,100.00,debit,Shopping,Fake Card"]
    # Coffee Shops $3 10건 뒤 같은 금액: 표본 10건, 표준편차 0 → ZERO_VARIANCE(판정 수에는 포함)
    + [f"02/{d:02d}/2020,Fake Cafe,3.00,debit,Coffee Shops,Fake Card" for d in range(1, 12)]
    # 기록 사례 날짜·금액의 인공 거래: Home Improvement $50~$59 10건 뒤 2018-05-11 $8,000
    + [
        f"01/{d + 1:02d}/2018,Fake Hardware,{49 + d}.00,debit,Home Improvement,Fake Card"
        for d in range(1, 11)
    ]
    + ["05/11/2018,Fake Builder,8000.00,debit,Home Improvement,Fake Card"]
    # 반복 결제: Music 3개월 각 1회·±5%·결제일 차 1일 → 03-05가 RECURRING_PATTERN
    + [
        "01/05/2020,Fake Stream,10.00,debit,Music,Fake Card",
        "02/06/2020,Fake Stream,10.00,debit,Music,Fake Card",
        "03/05/2020,Fake Stream,10.20,debit,Music,Fake Card",
    ]
    # 반복 제외 카테고리(Restaurants)는 같은 조건이어도 FIXED가 아니다
    + [
        "01/07/2020,Fake Diner,20.00,debit,Restaurants,Fake Card",
        "02/07/2020,Fake Diner,20.00,debit,Restaurants,Fake Card",
        "03/07/2020,Fake Diner,20.00,debit,Restaurants,Fake Card",
    ]
)


def test_anomaly_and_recurring_summary_by_hand() -> None:
    rows, _ = ev.load_rows(csv_bytes(ANOMALY_LINES))
    summary = ev.anomaly_summary(rows)

    assert summary["anomaly_judged"] == 3  # Shopping 1 + Coffee 1(분산 0) + Home Improvement 1
    assert summary["anomaly_count"] == 2
    assert summary["anomaly_zero_variance"] == 1
    assert summary["anomaly_ratio_percent"] == "66.6667"
    assert summary["anomaly_ratio_percent_1dp"] == "66.7"  # 2 ÷ 3 × 100 = 66.66…
    assert summary["anomaly_by_category"] == {"Home Improvement": 1, "Shopping": 1}
    assert summary["recurring_pattern_transactions"] == 1
    assert summary["recurring_pattern_by_category"] == {"Music": 1}
    assert summary["recurring_false_positives"] == 0
    assert summary["construction_cases"] == [
        {
            "transacted_on": "2018-05-11",
            "original_amount_usd": "8000.00",
            "found": True,
            "detected": True,
        },
        {
            "transacted_on": "2019-06-20",
            "original_amount_usd": "9200.00",
            "found": False,
            "detected": False,
        },
    ]


def test_evaluation_is_deterministic() -> None:
    first = ev.canonical_json(evaluate_basic(BASIC + ANOMALY_LINES[:11]))
    second = ev.canonical_json(evaluate_basic(BASIC + ANOMALY_LINES[:11]))
    assert first == second


# ================================================================== 기록값 비교


def months_metrics(*pairs: tuple[int, int]) -> dict[str, object]:
    """(실제값, 오차) 쌍으로 실제 지표 함수(`compute_forecast_metrics`)를 거친 지표를 만든다."""
    entries = [
        metric_entry(f"2020-{i + 1:02d}", actual, error) for i, (actual, error) in enumerate(pairs)
    ]
    return ev.compute_forecast_metrics(entries)


def fake_result(fp: int, detected: int, metrics: dict[str, object]) -> dict[str, object]:
    """기록값 비교용 결과. 예측 지표는 `months_metrics`(실제 지표 함수)의 출력을 그대로 쓴다."""
    cases = [{"detected": i < detected} for i in range(2)]
    return {
        "input_summary": {
            "expense_rows_after_card_payment_exclusion": 617,
            "income_rows_after_card_payment_exclusion": 46,
        },
        # 17 / 326 × 100 = 5.21472… → 4자리 "5.2147", 1자리 "5.2"
        "anomaly": {
            "anomaly_judged": 326,
            "anomaly_count": 17,
            "anomaly_ratio_percent": "5.2147",
            "anomaly_ratio_percent_1dp": "5.2",
            "construction_cases": cases,
            "recurring_false_positives": fp,
        },
        "forecast_metrics": metrics,
        "demo_forecast": {},
    }


def statuses(items: list[dict[str, object]]) -> dict[object, object]:
    return {i["metric"]: i["status"] for i in items}


def compared(items: list[dict[str, object]], metric: str) -> dict[str, object]:
    return next(i for i in items if i["metric"] == metric)


def test_pass_criteria_follow_recorded_contract() -> None:
    # 1,000,000원 중 96,400원 = 9.64% → 1자리 9.6 ≤ 9.6
    good = statuses(
        ev.compare_with_recorded(
            fake_result(0, 2, months_metrics((1_000_000, 96_400))), comparable=True
        )
    )
    assert good["construction_cases_detected"] == "PASS"
    assert good["recurring_false_positives"] == "PASS"
    assert good["forecast_mape_percent"] == "PASS"
    assert good["anomaly_count"] == "REPORT_ONLY"  # "17건 수준": 허용 오차 미정의

    # 1,000,000원 중 96,500원 = 정확히 9.65% → 1자리 HALF_UP 9.7 > 9.6
    bad = statuses(
        ev.compare_with_recorded(
            fake_result(1, 1, months_metrics((1_000_000, 96_500))), comparable=True
        )
    )
    assert bad["construction_cases_detected"] == "FAIL"
    assert bad["recurring_false_positives"] == "FAIL"
    assert bad["forecast_mape_percent"] == "FAIL"

    # 예측한 달이 없으면 MAPE가 없다(None) → 기존 계약대로 FAIL
    assert (
        statuses(ev.compare_with_recorded(fake_result(0, 2, months_metrics()), True))[
            "forecast_mape_percent"
        ]
        == "FAIL"
    )


# 승인 기준(2026-12-08 사용자 결정): 반올림 전 MAPE를 소수 1자리 HALF_UP으로
# **한 번만** 반올림한 값 ≤ 9.6.
# 4자리 표시값("9.6500")을 다시 반올림하면 9.64995 같은 값이 9.7로 잘못 FAIL된다(이중 반올림).
# 기대값은 손 계산: 절대 백분율 오차 = |오차| × 100 ÷ 실제값.
@pytest.mark.parametrize(
    ("error", "exact", "four_dp", "one_dp", "strict", "approved"),
    [
        # 192,999 × 100 ÷ 2,000,000 = 9.64995 → 4자리 9.6500(표시), 직접 1자리 9.6
        (192_999, Fraction(964_995, 100_000), "9.6500", "9.6", "FAIL", "PASS"),
        # 193,000 × 100 ÷ 2,000,000 = 9.65 → 1자리 HALF_UP 9.7
        (193_000, Fraction(965, 100), "9.6500", "9.7", "FAIL", "FAIL"),
        # 192,000 × 100 ÷ 2,000,000 = 9.6 → 엄격·승인 기준 모두 충족
        (192_000, Fraction(96, 10), "9.6000", "9.6", "PASS", "PASS"),
        # 191,000 × 100 ÷ 2,000,000 = 9.55 → 1자리 HALF_UP 9.6
        (191_000, Fraction(955, 100), "9.5500", "9.6", "PASS", "PASS"),
        # 192,001 × 100 ÷ 2,000,000 = 9.60005 → 9.6 초과(엄격 FAIL)지만 1자리 9.6(승인 PASS)
        (192_001, Fraction(960_005, 100_000), "9.6001", "9.6", "FAIL", "PASS"),
    ],
)
def test_mape_boundary_uses_a_single_half_up_rounding_of_the_exact_value(
    error: int, exact: Fraction, four_dp: str, one_dp: str, strict: str, approved: str
) -> None:
    metrics = months_metrics((2_000_000, error))
    assert metrics["mape_percent"] == four_dp  # 4자리 표시값은 그대로
    assert metrics["mape_percent_1dp"] == one_dp
    assert Fraction(str(metrics["mape_percent_fraction"])) == exact

    result = fake_result(0, 2, metrics)
    items = ev.compare_with_recorded(result, comparable=True)
    mape_item = compared(items, "forecast_mape_percent")
    assert mape_item["status"] == approved
    assert mape_item["current"] == one_dp
    assert mape_item["equal_to_recorded"] is (one_dp == "9.6")  # 과거 기록 9.6 재현 여부

    judgement = ev.judge_mape(metrics, comparable=True)
    assert judgement["approved_single_rounding"] == approved
    assert judgement["strict_unrounded_report_only"] == strict
    assert judgement["recorded_reproduced_1dp"] is (one_dp == "9.6")
    assert judgement["mape_percent_4dp"] == four_dp
    assert judgement["mape_percent_1dp"] == one_dp


def test_two_month_mape_rounds_the_exact_mean_once() -> None:
    # 9.6%(2,000,000 중 192,000)와 9.69999%(10,000,000 중 969,999)의 평균 = 9.649995%
    # 4자리 표시 9.6500(다시 반올림하면 9.7), 직접 1자리 9.6 → 승인 PASS, 엄격 FAIL
    metrics = months_metrics((2_000_000, 192_000), (10_000_000, -969_999))
    assert Fraction(str(metrics["mape_percent_fraction"])) == Fraction(9_649_995, 1_000_000)
    assert metrics["mape_percent"] == "9.6500"
    assert metrics["mape_percent_1dp"] == "9.6"
    assert (
        statuses(ev.compare_with_recorded(fake_result(0, 2, metrics), True))[
            "forecast_mape_percent"
        ]
        == "PASS"
    )
    judgement = ev.judge_mape(metrics, comparable=True)
    assert judgement["approved_single_rounding"] == "PASS"
    assert judgement["strict_unrounded_report_only"] == "FAIL"


def test_mape_judgement_without_mape_and_outside_default_range() -> None:
    empty = months_metrics()
    assert empty["mape_percent"] is None
    assert empty["mape_percent_1dp"] is None
    assert empty["mape_percent_fraction"] is None
    none_judgement = ev.judge_mape(empty, comparable=True)
    assert none_judgement["approved_single_rounding"] == "FAIL"  # 기존 계약: MAPE 없음 = FAIL
    assert none_judgement["strict_unrounded_report_only"] == "FAIL"
    assert none_judgement["recorded_reproduced_1dp"] is None

    other = ev.judge_mape(months_metrics((2_000_000, 192_000)), comparable=False)
    assert other["approved_single_rounding"] == "NOT_COMPARABLE"
    assert other["strict_unrounded_report_only"] == "NOT_COMPARABLE"
    assert other["recorded_reproduced_1dp"] is None


@pytest.mark.parametrize(
    ("error", "four_dp", "one_dp"),
    [
        (192_999, "9.6500", "9.6"),  # 9.64995 → 직접 1자리 9.6 (4자리를 다시 반올림하면 9.7)
        (193_000, "9.6500", "9.7"),  # 9.65 → 9.7
    ],
)
def test_max_abs_error_one_decimal_is_rounded_once_from_the_exact_value(
    error: int, four_dp: str, one_dp: str
) -> None:
    metrics = months_metrics((2_000_000, error), (1_000_000, 10_000))  # 두 번째 달 1%
    assert metrics["max_abs_error_percent"] == four_dp
    assert metrics["max_abs_error_percent_1dp"] == one_dp
    item = compared(
        ev.compare_with_recorded(fake_result(0, 2, metrics), True),
        "forecast_max_abs_error_percent_1dp",
    )
    assert item["current"] == one_dp
    assert item["status"] == "REPORT_ONLY"  # 기존 역할 유지


def test_anomaly_ratio_one_decimal_is_rounded_once_from_the_exact_value(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    # 판정 대상 1,001건 중 이상 501건: 501 × 100 ÷ 1,001 = 50.0499500…%
    # → 4자리 50.0500(다시 반올림하면 50.1), 직접 1자리 50.0
    rows, _ = ev.load_rows(csv_bytes(ANOMALY_LINES))
    target = next(r for r in rows if r.is_eligible_expense).row_id

    def fake_judgements(*_args: object, **_kwargs: object) -> dict[int, object]:
        return {
            i: AnomalyJudgement(
                transaction_id=target,
                version=1,
                is_anomaly=i <= 501,
                anomaly_reason=None,
                anomaly_score=None,
                sample_size=10,
                sample_mean=None,
                sample_std=None,
            )
            for i in range(1, 1002)
        }

    monkeypatch.setattr(ev, "judge_variables", fake_judgements)
    summary = ev.anomaly_summary(rows)
    assert summary["anomaly_judged"] == 1001
    assert summary["anomaly_count"] == 501
    assert summary["anomaly_ratio_percent"] == "50.0500"
    assert summary["anomaly_ratio_percent_1dp"] == "50.0"

    result = fake_result(0, 2, months_metrics((2_000_000, 192_000)))
    result["anomaly"] = summary
    item = compared(ev.compare_with_recorded(result, True), "anomaly_ratio_percent_1dp")
    assert item["current"] == "50.0"
    assert item["status"] == "REPORT_ONLY"  # 기존 역할 유지


def test_non_default_range_is_not_comparable_with_recorded_values() -> None:
    result = evaluate_basic(BASIC)
    comparison = result["comparison_to_recorded"]
    assert isinstance(comparison, dict)
    assert {i["status"] for i in comparison["items"]} == {"NOT_COMPARABLE"}
    evaluation = result["evaluation"]
    assert isinstance(evaluation, dict) and evaluation["is_default_range"] is False


# ================================================================== 출력 및 보호


def write_input(tmp_path: Path, lines: list[str]) -> Path:
    raw = tmp_path / "raw"
    raw.mkdir(exist_ok=True)
    path = raw / "fake_d1.csv"
    path.write_bytes(csv_bytes(lines))
    return path


def run_basic(tmp_path: Path, name: str, when: datetime = FIXED_TIME) -> dict[str, object]:
    return ev.run(
        write_input(tmp_path, BASIC),
        tmp_path / "out" / name,
        when,
        "2020-04",
        "2020-04",
        date(2020, 4, 1),
    )


def test_result_json_structure_and_recorded_metadata(tmp_path: Path) -> None:
    run_basic(tmp_path, "result.json")
    document = json.loads((tmp_path / "out" / "result.json").read_text(encoding="utf-8"))

    assert set(document) == {"result_kind", "reproducible", "reproducible_sha256", "run_metadata"}
    assert document["result_kind"] == "EVALUATION_RESULT_NOT_BASELINE"
    body = document["reproducible"]
    assert body["result_kind"] == "EVALUATION_RESULT_NOT_BASELINE"
    assert body["input"] == {
        "file_name": "fake_d1.csv",
        "sha256": hashlib.sha256(csv_bytes(BASIC)).hexdigest(),
        "source_currency": "USD",
        "currency_status": "ASSUMED_USD_UNVERIFIED",
        "exchange_rate_usd_krw": "1345",
        "conversion_rounding": "HALF_UP",
    }
    assert body["rules"]["analytics_version"] == "rules-v4.1"
    assert body["rules"]["forecast"]["basis_months"] == 3
    assert body["evaluation"]["month_count"] == 1
    assert body["comparison_to_recorded"]["recorded_reference"]["forecast_mape_percent"] == "9.6"
    assert body["tool_version"] == "eval-baseline-reimpl-2"
    assert body["result_kind"] == "EVALUATION_RESULT_NOT_BASELINE"
    # 기본 범위가 아니므로 MAPE 판정 블록은 비교 불가로만 남는다(값은 그대로 보인다)
    assert body["comparison_to_recorded"]["mape_judgement"] == {
        "approved_criterion": "MAPE_1DP_HALF_UP_LE_LIMIT",
        "limit_percent": "9.6",
        "recorded_value_percent": "9.6",
        "mape_percent_4dp": "9.6351",
        "mape_percent_1dp": "9.6",
        "mape_percent_fraction": str(Fraction(160_823 * 100, BASIC_ACTUAL)),
        "approved_single_rounding": "NOT_COMPARABLE",
        "strict_unrounded_report_only": "NOT_COMPARABLE",
        "recorded_reproduced_1dp": None,
    }
    assert (
        document["reproducible_sha256"]
        == hashlib.sha256(ev.canonical_json(body).encode("utf-8")).hexdigest()
    )
    assert document["run_metadata"] == {
        "generated_at": "2026-12-08T00:00:00+00:00",
        "output_file": "result.json",
    }


def test_reproducible_block_ignores_run_time_and_output_name(tmp_path: Path) -> None:
    first = run_basic(tmp_path, "a.json")
    second = run_basic(tmp_path, "b.json", OTHER_TIME)
    assert first["reproducible"] == second["reproducible"]
    assert first["reproducible_sha256"] == second["reproducible_sha256"]
    assert first["run_metadata"] != second["run_metadata"]


def test_output_contains_no_descriptions_or_account_names(tmp_path: Path) -> None:
    run_basic(tmp_path, "result.json")
    text = (tmp_path / "out" / "result.json").read_text(encoding="utf-8").lower()
    for secret in ("fake landlord", "fake grocer", "fake checking", "fake card", "fake payroll"):
        assert secret not in text
    assert str(tmp_path).lower() not in text  # 절대 경로 없음


def test_existing_output_is_never_overwritten(tmp_path: Path) -> None:
    run_basic(tmp_path, "result.json")
    target = tmp_path / "out" / "result.json"
    before = target.read_bytes()
    with pytest.raises(EvalError, match="덮어쓰지"):
        run_basic(tmp_path, "result.json")
    assert target.read_bytes() == before


@pytest.mark.parametrize("name", ["baseline_v4.json", "Baseline-new.json", "result.csv"])
def test_baseline_names_and_non_json_outputs_are_refused(tmp_path: Path, name: str) -> None:
    with pytest.raises(EvalError):
        run_basic(tmp_path, name)
    assert not (tmp_path / "out" / name).exists()


def test_output_next_to_input_is_refused(tmp_path: Path) -> None:
    source = write_input(tmp_path, BASIC)
    with pytest.raises(EvalError, match="입력 파일이 있는 폴더"):
        ev.run(source, source.parent / "r.json", FIXED_TIME, "2020-04", "2020-04", date(2020, 4, 1))
    with pytest.raises(EvalError, match="입력 파일이 있는 폴더"):
        ev.run(
            source,
            source.parent / "sub" / "r.json",
            FIXED_TIME,
            "2020-04",
            "2020-04",
            date(2020, 4, 1),
        )


def test_missing_input_and_cli_errors_exit_without_writing(tmp_path: Path) -> None:
    with pytest.raises(EvalError, match="입력 파일이 없습니다"):
        ev.run(tmp_path / "none.csv", tmp_path / "out" / "r.json", FIXED_TIME)
    source = write_input(tmp_path, BASIC)
    with pytest.raises(SystemExit) as exit_info:
        ev.main(["--input", str(source), "--output", str(tmp_path / "out" / "baseline_v4.json")])
    assert exit_info.value.code == 2
    assert not (tmp_path / "out").exists()


def test_cli_writes_a_new_result(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    source = write_input(tmp_path, BASIC)
    code = ev.main(
        [
            "--input",
            str(source),
            "--output",
            str(tmp_path / "out" / "r.json"),
            "--start-month",
            "2020-04",
            "--end-month",
            "2020-04",
            "--demo-as-of",
            "2020-04-01",
        ]
    )
    assert code == 0
    printed = json.loads(capsys.readouterr().out)
    saved = json.loads((tmp_path / "out" / "r.json").read_text(encoding="utf-8"))
    assert printed == {"reproducible_sha256": saved["reproducible_sha256"]}
