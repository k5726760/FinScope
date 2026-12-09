"""D1 기준선 회귀 평가 도구 (DATASET §2.5·§5·§6·§7, SPEC §3.0·§3.A~C·§7, AGENTS §8).

2026-12-08 재구현. 과거(2026-11-24) `eval_baseline.py`·`baseline_v4.json`은 확보되지 않았으므로
이 도구가 과거 도구와 같다고 주장하지 않는다. 결과는 **평가 결과**이며 기준선이 아니다
(기준선 확정은 별도 사용자 승인).

무엇을 재사용하고 무엇을 여기서 하는가
- 입력 검증·환산: `training.preprocess_d1.parse_d1`(D1 헤더·날짜·금액·유형 검증, 1 USD = 1,345 KRW
  HALF_UP, `Credit Card Payment` 집계 제외, 설명 정규화)을 그대로 쓴다.
- 분석 규칙: `app.domain.classification.classify`, `app.domain.anomaly.detect`,
  `app.domain.forecast.forecast`를 그대로 호출한다. 판정·계산식을 이 파일에 다시 쓰지 않는다.
- 이 파일이 하는 일은 서비스에서 **Core(Java)가 맡는 입력 준비**의 오프라인 대응뿐이다:
  분류·판정 대상 고르기(SPEC §3.A·§3.C 적격), 기준 기간 3개월 선택과 관측 일수(§3.B),
  실제값 집계, 평가 지표, 기록값 비교.

Rolling-origin (DATASET §5)
- 평가 월 m마다 `as_of_date = m의 1일`. 기준 기간 = m 직전에 마감된 3개월, 대상 월 = m.
- **예측 입력은 `거래일 < as_of_date`인 행만으로 새로 만든다.** 분류·이상 판정도 이 잘린 데이터로
  다시 계산한다. 대상 월의 거래는 실제값(정답)에만 쓰고, 실제값 계산은 `거래일 ≤ 대상 월 말일`인
  행만 쓴다. 전체 데이터로 한 번 분류·판정해 모든 시점에 재사용하는 단순 집계와 달리, 어떤 미래
  거래도 과거 시점의 입력·결과에 닿지 못한다(테스트가 미래 행을 바꿔 확인한다).
- 관측 일수 = |기준 기간 ∩ 수집 기간|. 수집 기간은 파일의 유효 행 최소~최대 거래일이다
  (서비스 import의 `period_start`·`period_end`와 같은 정의, SPEC §2.5). 대상 월 전체가 수집 기간
  안에 있어야 실제값이 완전하므로, 아니면 평가 범위 오류로 멈춘다.
- 관측 일수 30일 미만이면 예측하지 않고 그 달을 `INSUFFICIENT_TRANSACTION_DATA`로 기록한다
  (Analytics 422 계약과 같다). 지표에서 빠진다.

지표 (DATASET §2.5·§5)
- 예측: MAPE(실제값은 대상 월 집계 포함 지출 − 그 달 이상 지출), 최대 절대 백분율 오차(부호·월),
  보조로 MAE·RMSE. 실제값 0인 달은 MAPE에서 빼고 따로 적는다.
- 이상 판정: 전체 기간 변동비를 각 거래 이전 12개월 기준으로 판정. 판정 비율 = 이상 ÷ 표본 충분
  (표본 10건 이상). 공사비 기록 사례 2건($8,000 2018-05-11, $9,200 2019-06-20) 탐지 여부.
- 반복 결제 오탐: `RECURRING_PATTERN`으로 `FIXED`가 된 거래 중 반복 판정 제외 카테고리 건수.
- 데모: `as_of_date = 2019-10-01` 예측 입력(§7, Java `RunwayCalculator` 대조용).

보호
- 입력은 읽기 전용, 처리 전후 SHA-256 비교. 결과 JSON에 원본 행·설명·계좌명을 넣지 않는다.
- 출력은 새 파일만(`x` 모드), 입력 폴더 안 금지, 이름이 `baseline`으로 시작하면 거부.
  실제 D1 결과는 Git 제외 경로(예: `data/processed/eval/`)에 둔다.
- 재현성: `reproducible` 블록은 입력·규칙이 같으면 바이트까지 같다. 실행 시각 등은 `run_metadata`.

실행 예 (analytics 폴더, 실제 D1 평가는 별도 승인 후):
    .venv\\Scripts\\python.exe -m training.eval_baseline `
        --input <D1 경로> --output data\\processed\\eval\\d1_eval_<날짜>.json
"""

import argparse
import hashlib
import json
from collections import Counter
from collections.abc import Iterable, Sequence
from dataclasses import dataclass
from datetime import UTC, date, datetime, timedelta
from decimal import Decimal, localcontext
from fractions import Fraction
from pathlib import Path

from app.domain import anomaly, classification
from app.domain import forecast as forecast_rules
from app.domain.anomaly import AnomalyJudgement, AnomalyTarget, VariableExpense
from app.domain.classification import Classification, ClassificationTarget, Expense
from app.domain.dates import days_in_month, shift_month
from app.domain.forecast import BasisTransaction, InsufficientDataError
from app.money import TRAINING_USD_KRW_RATE, to_decimal_string
from app.version import ANALYTICS_VERSION
from training.preprocess_d1 import (
    CARD_PAYMENT_CATEGORY,
    CURRENCY_STATUS,
    PREPROCESS_VERSION,
    SOURCE_CURRENCY,
    ProcessedRow,
    parse_d1,
)

# reimpl-2 (2026-12-08 사용자 승인): 소수 1자리 값을 4자리 표시값에서 다시 반올림하지 않고
# 정확한 값에서 한 번만 HALF_UP으로 만든다(MAPE 판정·최대 오차·이상 비율).
# MAPE 판정 블록(엄격 기준 보고용 포함) 추가. 분석 규칙(rules-v4.1)·전처리·지표 정의는 그대로다.
TOOL_VERSION = "eval-baseline-reimpl-2"
RESULT_SCHEMA = "eval-baseline-result-v1"
RESULT_KIND = "EVALUATION_RESULT_NOT_BASELINE"

DEFAULT_START_MONTH = "2018-04"
DEFAULT_END_MONTH = "2019-09"
DEFAULT_DEMO_AS_OF = date(2019, 10, 1)
BASIS_MONTHS = 3  # SPEC §3.B 기준 기간 N (Core가 정하는 값)

# 서비스 표준 카테고리 22개 (Java `StandardCategories.CODES`, API §4.5). KaggleSampleCsvAdapter처럼
# 정확히 같을 때만 받는다. 모르는 값은 추정 배정하지 않는다 (DATASET §2.6·§4.3).
STANDARD_CATEGORIES = frozenset(
    {
        "Alcohol & Bars",
        "Auto Insurance",
        "Coffee Shops",
        CARD_PAYMENT_CATEGORY,
        "Electronics & Software",
        "Entertainment",
        "Fast Food",
        "Food & Dining",
        "Gas & Fuel",
        "Groceries",
        "Haircut",
        "Home Improvement",
        "Internet",
        "Mobile Phone",
        "Mortgage & Rent",
        "Movies & DVDs",
        "Music",
        "Paycheck",
        "Restaurants",
        "Shopping",
        "Television",
        "Utilities",
    }
)

# 과거 기록값 (2026-11-24, DATASET §2.5·§7, SPEC §7, AGENTS §8). 재현하지 못한 기록이다.
RECORDED_REFERENCE: dict[str, object] = {
    "source": "DATASET §2.5·§7 과거 기록(2026-11-24 eval_baseline.py, 원본 도구·결과 파일 미확보)",
    "expense_rows_after_card_payment_exclusion": 617,
    "income_rows_after_card_payment_exclusion": 46,
    "anomaly_judged": 326,
    "anomaly_count": 17,
    "anomaly_ratio_percent": "5.2",
    "construction_cases_detected": 2,
    "recurring_false_positives": 0,
    "forecast_mape_percent": "9.6",
    "forecast_max_abs_error_percent": "29.8",
    "forecast_max_abs_error_month": "2019-01",
    "demo_observed_days": 92,
    "demo_fixed_monthly_total": 1_969_874,
    "demo_fixed_item_count": 9,
    "demo_basis_anomaly_count": 3,
    "demo_basis_anomaly_total": 431_154,
    "demo_variable_daily_average": "28044.30",
    "demo_predicted_monthly_expense": 2_839_248,
    "demo_long_term_monthly_expense": 2_823_473,
}
# 기록된 공사비 사례 (DATASET §2.5, AGENTS §8): (거래일, 원본 USD 금액)
CONSTRUCTION_CASES = ((date(2018, 5, 11), "8000.00"), (date(2019, 6, 20), "9200.00"))
# MAPE 통과 기준 (AGENTS §8, DATASET §2.10, 2026-12-08 사용자 승인 사후 조건 변경):
# 반올림 전 MAPE를 소수 1자리 HALF_UP으로 한 번만 반올림한 값 ≤ 9.6.
# 반올림 전 값 ≤ 9.6(변경 전 엄격 기준)은 보고용으로만 함께 적는다.
# D1 기존 기록 재현 목적에만 쓰며 일반 예측 성능 기준이 아니다.
MAPE_LIMIT_PERCENT = Decimal("9.6")
MAPE_APPROVED_CRITERION = "MAPE_1DP_HALF_UP_LE_LIMIT"


class EvalError(ValueError):
    """평가를 진행할 수 없는 입력·범위·출력 오류. 원본 행 내용은 메시지에 넣지 않는다."""


@dataclass(frozen=True)
class EvalRow:
    row_id: int  # 파일 행 번호 = 서비스 적재 순서의 거래 id 대용 (같은 날 동률 규칙에 쓰인다)
    transacted_on: date
    normalized_description: str
    category: str
    original_amount: str
    amount_krw: int
    tx_type: str
    is_excluded: bool

    @property
    def is_eligible_expense(self) -> bool:
        """분류·판정·예측 적격 지출 (SPEC §3.A: 지출·일반 거래·카드대금 아님)."""
        return self.tx_type == "EXPENSE" and not self.is_excluded


# ------------------------------------------------------------------ 입력


def _to_eval_row(row: ProcessedRow) -> EvalRow:
    return EvalRow(
        row_id=row.row_number,
        transacted_on=date.fromisoformat(row.transacted_on),
        normalized_description=row.normalized_description,
        category=row.category,
        original_amount=row.original_amount,
        amount_krw=row.amount_krw,
        tx_type=row.tx_type,
        is_excluded=row.is_excluded,
    )


def load_rows(content: bytes) -> tuple[list[EvalRow], dict[str, object]]:
    """D1 형식을 검증·환산한다. 실패 행·모르는 카테고리가 하나라도 있으면 평가하지 않는다.

    과거 기준값은 806행 전체가 유효한 D1로 계산됐으므로, 일부 행을 버리고 평가하면 비교할 수 없다.
    """
    try:
        processed, failed, duplicates = parse_d1(content)
    except ValueError as exc:  # PreprocessError: 헤더·인코딩
        raise EvalError(f"입력 형식 오류: {exc}") from exc
    if failed:
        reasons = Counter(f.reason for f in failed)
        first = sorted(f.row_number for f in failed)[:5]
        counts = dict(sorted(reasons.items()))
        raise EvalError(f"실패 행이 있어 평가하지 않습니다: {counts}, 행 {first}")
    unknown = sorted(r.row_number for r in processed if r.category not in STANDARD_CATEGORIES)
    if unknown:
        raise EvalError(f"표준 카테고리가 아닌 행이 있어 평가하지 않습니다: 행 {unknown[:5]}")
    if not processed:
        raise EvalError("유효한 거래가 없습니다.")
    rows = [_to_eval_row(r) for r in processed]
    summary: dict[str, object] = {
        "valid_rows": len(rows),
        "failed_rows": 0,
        "exact_duplicate_rows": duplicates,
        "card_payment_excluded_rows": sum(1 for r in rows if r.is_excluded),
        "expense_rows_after_card_payment_exclusion": sum(
            1 for r in rows if r.tx_type == "EXPENSE" and not r.is_excluded
        ),
        "income_rows_after_card_payment_exclusion": sum(
            1 for r in rows if r.tx_type == "INCOME" and not r.is_excluded
        ),
        "category_count": len({r.category for r in rows}),
    }
    return rows, summary


def parse_month(text: str) -> tuple[int, int]:
    parts = text.split("-")
    if len(parts) != 2 or not all(p.isdigit() for p in parts) or len(parts[0]) != 4:
        raise EvalError(f"월 형식은 YYYY-MM이어야 합니다: {text!r}")
    year, month = int(parts[0]), int(parts[1])
    if not 1 <= month <= 12:
        raise EvalError(f"월 형식은 YYYY-MM이어야 합니다: {text!r}")
    return year, month


def month_range(start: str, end: str) -> list[tuple[int, int]]:
    """start~end (양 끝 포함) 월 목록, 오래된 달부터."""
    first, last = parse_month(start), parse_month(end)
    if first > last:
        raise EvalError("평가 시작 월이 종료 월보다 늦습니다.")
    months = [first]
    while months[-1] != last:
        months.append(shift_month(*months[-1], 1))
    return months


def _month_text(year: int, month: int) -> str:
    return f"{year:04d}-{month:02d}"


def _month_end(year: int, month: int) -> date:
    return date(year, month, days_in_month(year, month))


# ------------------------------------------------------------------ 분석 함수 호출 (app.domain)


def classify_all(expenses: Sequence[EvalRow]) -> dict[int, Classification]:
    """적격 지출 전체를 실제 분류 규칙으로 분류한다(사용자 확정 없음: 오프라인 데이터)."""
    targets = [
        ClassificationTarget(
            Expense(e.row_id, e.transacted_on, e.normalized_description, e.category, e.amount_krw),
            version=1,
            is_user_overridden=False,
        )
        for e in expenses
    ]
    return {c.transaction_id: c for c in classification.classify(targets, history=[])}


def judge_variables(
    expenses: Sequence[EvalRow],
    classes: dict[int, Classification],
    target_ids: Iterable[int] | None = None,
) -> dict[int, AnomalyJudgement]:
    """변동비를 실제 이상 판정 규칙으로 판정한다. 기준 분포 후보 = 주어진 변동비 전체
    (판정 함수가 [거래일 − 12개월, 거래일 − 1일]·같은 카테고리로 거른다)."""
    variables = {
        e.row_id: VariableExpense(e.row_id, e.transacted_on, e.category, e.amount_krw)
        for e in expenses
        if classes[e.row_id].expense_type == "VARIABLE"
    }
    wanted = set(variables) if target_ids is None else set(target_ids) & set(variables)
    targets = [AnomalyTarget(variables[i], version=1) for i in sorted(wanted)]
    baseline = [v for i, v in variables.items() if i not in wanted]
    return {j.transaction_id: j for j in anomaly.detect(targets, baseline)}


# ------------------------------------------------------------------ rolling-origin


def collection_period(rows: Sequence[EvalRow]) -> tuple[date, date]:
    dates = [r.transacted_on for r in rows]
    return min(dates), max(dates)


def _overlap_days(start: date, end: date, period: tuple[date, date]) -> int:
    lo, hi = max(start, period[0]), min(end, period[1])
    return (hi - lo).days + 1 if lo <= hi else 0


@dataclass(frozen=True)
class ForecastInputs:
    as_of_date: date
    basis_start: date
    basis_end: date
    observed_days: int
    basis_calendar_days: int
    transactions: list[BasisTransaction]
    input_rows: int
    latest_input_date: date | None


def build_forecast_inputs(
    rows: Sequence[EvalRow], as_of_date: date, period: tuple[date, date]
) -> ForecastInputs:
    """`as_of_date` 이전 거래만으로 예측 입력을 만든다 (Core의 입력 준비, SPEC §3.B)."""
    if as_of_date.day != 1:
        raise EvalError("as_of_date는 월의 1일이어야 합니다.")
    visible = [r for r in rows if r.transacted_on < as_of_date]  # 미래·대상 월 거래 차단
    by, bm = shift_month(as_of_date.year, as_of_date.month, -BASIS_MONTHS)
    basis_start = date(by, bm, 1)
    basis_end = as_of_date - timedelta(days=1)
    expenses = [r for r in visible if r.is_eligible_expense]
    classes = classify_all(expenses)
    basis = [e for e in expenses if basis_start <= e.transacted_on <= basis_end]
    judgements = judge_variables(expenses, classes, target_ids=[e.row_id for e in basis])
    transactions = [
        BasisTransaction(
            transaction_id=e.row_id,
            transacted_on=e.transacted_on,
            normalized_description=e.normalized_description,
            description=e.normalized_description,  # 원문 대신 정규화 값 (결과에 이름을 남기지 않음)
            amount_krw=e.amount_krw,
            expense_type=classes[e.row_id].expense_type,
            billing_day=classes[e.row_id].billing_day,
            is_anomaly=judgements[e.row_id].is_anomaly if e.row_id in judgements else False,
        )
        for e in basis
    ]
    return ForecastInputs(
        as_of_date=as_of_date,
        basis_start=basis_start,
        basis_end=basis_end,
        observed_days=_overlap_days(basis_start, basis_end, period),
        basis_calendar_days=(basis_end - basis_start).days + 1,
        transactions=transactions,
        input_rows=len(visible),
        latest_input_date=max((r.transacted_on for r in visible), default=None),
    )


@dataclass(frozen=True)
class MonthActual:
    total: int  # 집계 포함 지출 합계
    anomaly_total: int
    anomaly_count: int
    transaction_count: int

    @property
    def value(self) -> int:
        return self.total - self.anomaly_total


def actual_for_month(rows: Sequence[EvalRow], year: int, month: int) -> MonthActual:
    """대상 월 실제값 = 집계 포함 지출 − 그 달 이상 지출. 대상 월 말일까지의 데이터만 쓴다."""
    first, last = date(year, month, 1), _month_end(year, month)
    expenses = [r for r in rows if r.is_eligible_expense and r.transacted_on <= last]
    in_month = [e for e in expenses if first <= e.transacted_on <= last]
    classes = classify_all(expenses)
    judgements = judge_variables(expenses, classes, target_ids=[e.row_id for e in in_month])
    flagged = [e for e in in_month if e.row_id in judgements and judgements[e.row_id].is_anomaly]
    return MonthActual(
        total=sum(e.amount_krw for e in in_month),
        anomaly_total=sum(e.amount_krw for e in flagged),
        anomaly_count=len(flagged),
        transaction_count=len(in_month),
    )


def _forecast_section(inputs: ForecastInputs) -> dict[str, object]:
    section: dict[str, object] = {
        "as_of_date": inputs.as_of_date.isoformat(),
        "basis_period": [inputs.basis_start.isoformat(), inputs.basis_end.isoformat()],
        "observed_days": inputs.observed_days,
        "basis_calendar_days": inputs.basis_calendar_days,
        "basis_transaction_count": len(inputs.transactions),
        "basis_anomaly_count": sum(1 for t in inputs.transactions if t.is_anomaly),
        "input_rows_before_as_of": inputs.input_rows,
        "latest_input_date": (
            inputs.latest_input_date.isoformat() if inputs.latest_input_date else None
        ),
    }
    try:
        result = forecast_rules.forecast(
            inputs.as_of_date,
            inputs.observed_days,
            inputs.basis_calendar_days,
            inputs.transactions,
        )
    except InsufficientDataError:
        section["status"] = "INSUFFICIENT_TRANSACTION_DATA"
        return section
    section.update(
        {
            "status": "OK",
            "target_month": result.target_month,
            "predicted_monthly_expense": result.predicted_monthly_expense,
            "long_term_monthly_expense": result.long_term_monthly_expense,
            "fixed_monthly_total": result.fixed_monthly_total,
            "fixed_item_count": len(result.fixed_schedule),
            # 이름 없이 금액·결제일만 (Java RunwayCalculator 입력 대조용)
            "fixed_schedule": [
                {"amount": item.amount, "billing_day": item.billing_day}
                for item in result.fixed_schedule
            ],
            "variable_daily_average": result.variable_daily_average,
            "basis_anomaly_total": result.anomaly_total,
            "coverage_ratio": result.coverage_ratio,
            "low_confidence": result.low_confidence,
        }
    )
    return section


def evaluate_month(
    rows: Sequence[EvalRow], year: int, month: int, period: tuple[date, date]
) -> dict[str, object]:
    first, last = date(year, month, 1), _month_end(year, month)
    if first < period[0] or last > period[1]:
        raise EvalError(
            f"평가 월 {_month_text(year, month)} 전체가 수집 기간 "
            f"{period[0].isoformat()}~{period[1].isoformat()} 안에 있어야 합니다."
        )
    inputs = build_forecast_inputs(rows, first, period)
    entry = _forecast_section(inputs)
    entry["target_month"] = _month_text(year, month)
    if entry["status"] != "OK":
        return entry
    actual = actual_for_month(rows, year, month)
    predicted = entry["predicted_monthly_expense"]
    assert isinstance(predicted, int)
    error = predicted - actual.value
    entry.update(
        {
            "actual_monthly_expense": actual.value,
            "actual_total_before_anomaly_exclusion": actual.total,
            "actual_anomaly_total": actual.anomaly_total,
            "actual_anomaly_count": actual.anomaly_count,
            "actual_transaction_count": actual.transaction_count,
            "error": error,
            "abs_percentage_error": (
                to_decimal_string(Fraction(abs(error) * 100, actual.value), 4)
                if actual.value > 0
                else None
            ),
        }
    )
    return entry


# ------------------------------------------------------------------ 지표


def _sqrt_text(value: Fraction, places: int) -> str:
    with localcontext() as ctx:
        ctx.prec = 50
        root = (Decimal(value.numerator) / Decimal(value.denominator)).sqrt()
    return to_decimal_string(root, places)


def compute_forecast_metrics(entries: Sequence[dict[str, object]]) -> dict[str, object]:
    """MAPE(실제값 > 0인 달), 최대 절대 백분율 오차, MAE·RMSE(예측한 모든 달)."""
    done = [e for e in entries if e["status"] == "OK"]
    insufficient = [str(e["target_month"]) for e in entries if e["status"] != "OK"]
    zero = [str(e["target_month"]) for e in done if e["actual_monthly_expense"] == 0]
    with_actual: list[tuple[str, int, int]] = []
    for e in done:
        actual, error = e["actual_monthly_expense"], e["error"]
        assert isinstance(actual, int) and isinstance(error, int)
        with_actual.append((str(e["target_month"]), actual, error))
    ape = [(m, Fraction(abs(err) * 100, a), err) for m, a, err in with_actual if a > 0]
    metrics: dict[str, object] = {
        "months_evaluated": len(done),
        "months_insufficient_data": insufficient,
        "months_zero_actual_excluded_from_mape": zero,
        "mape_percent": None,
        "mape_percent_1dp": None,
        "mape_percent_fraction": None,
        "max_abs_error_percent": None,
        "max_abs_error_percent_1dp": None,
        "max_abs_error_month": None,
        "max_abs_error_sign": None,
        "mae": None,
        "rmse": None,
    }
    if ape:
        mape = sum((p for _, p, _ in ape), Fraction(0)) / len(ape)
        # 최대 오차: 가장 큰 값, 같으면 이른 달 (결정적)
        worst = min(ape, key=lambda item: (-item[1], item[0]))
        # 4자리는 표시용, 1자리는 정확한 값(Fraction)에서 직접 한 번만 HALF_UP
        # (4자리 값을 다시 반올림하지 않는다). mape_percent_fraction은 반올림 전 정확한 유리수
        # ("분자/분모")로, 엄격 기준 비교와 검산에 쓴다.
        metrics.update(
            {
                "mape_percent": to_decimal_string(mape, 4),
                "mape_percent_1dp": to_decimal_string(mape, 1),
                "mape_percent_fraction": str(mape),
                "max_abs_error_percent": to_decimal_string(worst[1], 4),
                "max_abs_error_percent_1dp": to_decimal_string(worst[1], 1),
                "max_abs_error_month": worst[0],
                "max_abs_error_sign": "OVER" if worst[2] > 0 else "UNDER",
            }
        )
    if with_actual:
        n = len(with_actual)
        metrics["mae"] = to_decimal_string(Fraction(sum(abs(e) for _, _, e in with_actual), n), 2)
        metrics["rmse"] = _sqrt_text(Fraction(sum(e * e for _, _, e in with_actual), n), 2)
    return metrics


def anomaly_summary(rows: Sequence[EvalRow]) -> dict[str, object]:
    """전체 기간 변동비를 각 거래 이전 12개월 기준으로 판정한 결과 (DATASET §2.5)."""
    expenses = [r for r in rows if r.is_eligible_expense]
    classes = classify_all(expenses)
    judgements = judge_variables(expenses, classes)
    judged = [j for j in judgements.values() if j.sample_size >= anomaly.MIN_SAMPLES]
    flagged = [j for j in judged if j.is_anomaly]
    by_id = {e.row_id: e for e in expenses}
    cases = []
    for day, amount in CONSTRUCTION_CASES:
        matches = [e for e in expenses if e.transacted_on == day and e.original_amount == amount]
        detected = any(e.row_id in judgements and judgements[e.row_id].is_anomaly for e in matches)
        cases.append(
            {
                "transacted_on": day.isoformat(),
                "original_amount_usd": amount,
                "found": bool(matches),
                "detected": detected,
            }
        )
    recurring = [c for c in classes.values() if c.classification_reason == "RECURRING_PATTERN"]
    false_positive = [
        c
        for c in recurring
        if by_id[c.transaction_id].category in classification.RECURRING_EXCLUDED_CATEGORIES
    ]
    return {
        "eligible_expenses": len(expenses),
        "classification_reason_counts": dict(
            sorted(Counter(c.classification_reason for c in classes.values()).items())
        ),
        "recurring_pattern_transactions": len(recurring),
        "recurring_pattern_items": len(
            {by_id[c.transaction_id].normalized_description for c in recurring}
        ),
        "recurring_pattern_by_category": dict(
            sorted(Counter(by_id[c.transaction_id].category for c in recurring).items())
        ),
        "recurring_false_positives": len(false_positive),
        "variable_expenses": len(judgements),
        "anomaly_judged": len(judged),
        "anomaly_insufficient_samples": sum(
            1 for j in judgements.values() if j.anomaly_reason == "INSUFFICIENT_SAMPLES"
        ),
        "anomaly_zero_variance": sum(
            1 for j in judgements.values() if j.anomaly_reason == "ZERO_VARIANCE"
        ),
        "anomaly_count": len(flagged),
        "anomaly_ratio_percent": (
            to_decimal_string(Fraction(len(flagged) * 100, len(judged)), 4) if judged else None
        ),
        # 보고용 1자리: 정확한 비율에서 직접 한 번만 HALF_UP (4자리 값을 다시 반올림하지 않는다)
        "anomaly_ratio_percent_1dp": (
            to_decimal_string(Fraction(len(flagged) * 100, len(judged)), 1) if judged else None
        ),
        "anomaly_by_category": dict(
            sorted(Counter(by_id[j.transaction_id].category for j in flagged).items())
        ),
        "construction_cases": cases,
    }


# ------------------------------------------------------------------ 기록값 비교


def _approved_mape_status(metrics: dict[str, object]) -> str:
    """승인 기준: 정확한 값에서 한 번만 반올림한 1자리 값 ≤ 9.6. MAPE가 없으면 FAIL(기존 계약)."""
    one_dp = metrics.get("mape_percent_1dp")
    if one_dp is None:
        return "FAIL"
    return "PASS" if Decimal(str(one_dp)) <= MAPE_LIMIT_PERCENT else "FAIL"


def judge_mape(metrics: dict[str, object], comparable: bool) -> dict[str, object]:
    """MAPE 판정을 세 가지로 나눠 적는다 (DATASET §2.10, 2026-12-08 사용자 결정).

    - approved_single_rounding: 현재 통과 기준(1자리 HALF_UP 한 번 ≤ 9.6). 비교 항목 status와 같다.
    - strict_unrounded_report_only: 변경 전 엄격 기준(반올림 전 정확한 값 ≤ 9.6).
      **보고용**이며 통과 조건이 아니다.
    - recorded_reproduced_1dp: 1자리 값이 과거 기록 9.6과 같은지(기록 재현 여부).
    기본 평가 범위가 아니면 판정하지 않는다(NOT_COMPARABLE).
    """
    exact_text = metrics.get("mape_percent_fraction")
    one_dp = metrics.get("mape_percent_1dp")
    recorded = RECORDED_REFERENCE["forecast_mape_percent"]
    if not comparable:
        approved = strict = "NOT_COMPARABLE"
        reproduced: bool | None = None
    else:
        approved = _approved_mape_status(metrics)
        strict = (
            "FAIL"
            if exact_text is None
            else ("PASS" if Fraction(str(exact_text)) <= Fraction(MAPE_LIMIT_PERCENT) else "FAIL")
        )
        reproduced = None if one_dp is None else one_dp == recorded
    return {
        "approved_criterion": MAPE_APPROVED_CRITERION,
        "limit_percent": str(MAPE_LIMIT_PERCENT),
        "recorded_value_percent": recorded,
        "mape_percent_4dp": metrics.get("mape_percent"),
        "mape_percent_1dp": one_dp,
        "mape_percent_fraction": exact_text,
        "approved_single_rounding": approved,
        "strict_unrounded_report_only": strict,
        "recorded_reproduced_1dp": reproduced,
    }


def compare_with_recorded(result: dict[str, object], comparable: bool) -> list[dict[str, object]]:
    """과거 기록값과 비교. 통과 기준이 정해진 항목만 PASS/FAIL, 나머지는 REPORT_ONLY."""
    ref = RECORDED_REFERENCE
    summary = result["input_summary"]
    anomalies = result["anomaly"]
    metrics = result["forecast_metrics"]
    demo = result["demo_forecast"]
    assert isinstance(summary, dict) and isinstance(anomalies, dict)
    assert isinstance(metrics, dict) and isinstance(demo, dict)
    cases = anomalies["construction_cases"]
    assert isinstance(cases, list)
    detected = sum(1 for c in cases if c["detected"])
    # 비교 값은 정확한 MAPE에서 한 번만 반올림한 1자리(기록값과 같은 정밀도).
    # 4자리 표시값은 판정에 쓰지 않는다
    mape = metrics["mape_percent_1dp"]

    def item(
        name: str, current: object, recorded: object, criterion: str | None
    ) -> dict[str, object]:
        status = "REPORT_ONLY"
        if not comparable:
            status = "NOT_COMPARABLE"
        elif criterion == "BOTH_DETECTED":
            status = "PASS" if current == 2 else "FAIL"
        elif criterion == "ZERO":
            status = "PASS" if current == 0 else "FAIL"
        elif criterion == "MAPE_NOT_WORSE":
            status = _approved_mape_status(metrics)
        return {
            "metric": name,
            "recorded": recorded,
            "current": current,
            "equal_to_recorded": current == recorded,
            "criterion": criterion,
            "status": status,
        }

    def demo_value(key: str) -> object:
        return demo.get(key)

    return [
        item(
            "expense_rows_after_card_payment_exclusion",
            summary["expense_rows_after_card_payment_exclusion"],
            ref["expense_rows_after_card_payment_exclusion"],
            None,
        ),
        item(
            "income_rows_after_card_payment_exclusion",
            summary["income_rows_after_card_payment_exclusion"],
            ref["income_rows_after_card_payment_exclusion"],
            None,
        ),
        item("anomaly_judged", anomalies["anomaly_judged"], ref["anomaly_judged"], None),
        # AGENTS §8 "17건 수준": 허용 오차가 정의되지 않아 판정하지 않는다
        item("anomaly_count", anomalies["anomaly_count"], ref["anomaly_count"], None),
        item(
            "anomaly_ratio_percent_1dp",
            anomalies["anomaly_ratio_percent_1dp"],
            ref["anomaly_ratio_percent"],
            None,
        ),
        item(
            "construction_cases_detected",
            detected,
            ref["construction_cases_detected"],
            "BOTH_DETECTED",
        ),
        item(
            "recurring_false_positives",
            anomalies["recurring_false_positives"],
            ref["recurring_false_positives"],
            "ZERO",
        ),
        item("forecast_mape_percent", mape, ref["forecast_mape_percent"], "MAPE_NOT_WORSE"),
        item(
            "forecast_max_abs_error_percent_1dp",
            metrics["max_abs_error_percent_1dp"],
            ref["forecast_max_abs_error_percent"],
            None,
        ),
        item(
            "forecast_max_abs_error_month",
            metrics["max_abs_error_month"],
            ref["forecast_max_abs_error_month"],
            None,
        ),
        item("demo_observed_days", demo_value("observed_days"), ref["demo_observed_days"], None),
        item(
            "demo_fixed_monthly_total",
            demo_value("fixed_monthly_total"),
            ref["demo_fixed_monthly_total"],
            None,
        ),
        item(
            "demo_fixed_item_count",
            demo_value("fixed_item_count"),
            ref["demo_fixed_item_count"],
            None,
        ),
        item(
            "demo_basis_anomaly_count",
            demo_value("basis_anomaly_count"),
            ref["demo_basis_anomaly_count"],
            None,
        ),
        item(
            "demo_basis_anomaly_total",
            demo_value("basis_anomaly_total"),
            ref["demo_basis_anomaly_total"],
            None,
        ),
        item(
            "demo_variable_daily_average",
            demo_value("variable_daily_average"),
            ref["demo_variable_daily_average"],
            None,
        ),
        item(
            "demo_predicted_monthly_expense",
            demo_value("predicted_monthly_expense"),
            ref["demo_predicted_monthly_expense"],
            None,
        ),
        item(
            "demo_long_term_monthly_expense",
            demo_value("long_term_monthly_expense"),
            ref["demo_long_term_monthly_expense"],
            None,
        ),
    ]


# ------------------------------------------------------------------ 전체 평가


def evaluate(
    content: bytes,
    source_name: str,
    start_month: str = DEFAULT_START_MONTH,
    end_month: str = DEFAULT_END_MONTH,
    demo_as_of: date = DEFAULT_DEMO_AS_OF,
) -> dict[str, object]:
    """재현 가능한 결과 블록(실행 시각·경로 없음)을 만든다."""
    rows, summary = load_rows(content)
    period = collection_period(rows)
    months = month_range(start_month, end_month)
    monthly = [evaluate_month(rows, y, m, period) for y, m in months]
    demo = _forecast_section(build_forecast_inputs(rows, demo_as_of, period))
    comparable = (start_month, end_month, demo_as_of) == (
        DEFAULT_START_MONTH,
        DEFAULT_END_MONTH,
        DEFAULT_DEMO_AS_OF,
    )
    result: dict[str, object] = {
        "tool_version": TOOL_VERSION,
        "result_schema": RESULT_SCHEMA,
        "result_kind": RESULT_KIND,
        "rules": {
            "analytics_version": ANALYTICS_VERSION,
            "preprocess_version": PREPROCESS_VERSION,
            "classification": {
                "fixed_categories": sorted(classification.FIXED_CATEGORIES),
                "recurring_excluded_categories": sorted(
                    classification.RECURRING_EXCLUDED_CATEGORIES
                ),
                "recurring_months": classification.RECURRING_MONTHS,
                "amount_tolerance": str(classification.AMOUNT_TOLERANCE),
                "max_day_spread": classification.MAX_DAY_SPREAD,
            },
            "anomaly": {
                "baseline_months": anomaly.BASELINE_MONTHS,
                "min_samples": anomaly.MIN_SAMPLES,
                "z_threshold": str(anomaly.Z_THRESHOLD),
            },
            "forecast": {
                "basis_months": BASIS_MONTHS,
                "min_observed_days": forecast_rules.MIN_OBSERVED_DAYS,
                "min_coverage": str(forecast_rules.MIN_COVERAGE),
            },
        },
        "input": {
            "file_name": source_name,
            "sha256": hashlib.sha256(content).hexdigest(),
            "source_currency": SOURCE_CURRENCY,
            "currency_status": CURRENCY_STATUS,
            "exchange_rate_usd_krw": str(TRAINING_USD_KRW_RATE),
            "conversion_rounding": "HALF_UP",
        },
        "input_summary": summary,
        "collection_period": [period[0].isoformat(), period[1].isoformat()],
        "evaluation": {
            "start_month": start_month,
            "end_month": end_month,
            "month_count": len(months),
            "as_of_rule": "평가 월의 1일, 예측 입력은 거래일 < as_of_date",
            "is_default_range": comparable,
        },
        "monthly": monthly,
        "forecast_metrics": compute_forecast_metrics(monthly),
        "anomaly": anomaly_summary(rows),
        "demo_forecast": demo,
        "limitations": [
            "재구현 도구이며 과거 eval_baseline.py와 같다고 검증되지 않았다"
            "(원본 도구·결과 미확보).",
            "D1 통화 USD는 프로젝트 가정이고 데이터 완전성은 보장되지 않는다(DATASET §2.8).",
            "이상 지출 정답이 없으므로 판정 비율·사례 탐지만 보고한다(정밀도·재현율 아님).",
            "결과는 평가 결과이며 기준선이 아니다. 기준선 확정은 별도 승인 사항이다.",
        ],
    }
    metrics = result["forecast_metrics"]
    assert isinstance(metrics, dict)
    result["comparison_to_recorded"] = {
        "recorded_reference": RECORDED_REFERENCE,
        "items": compare_with_recorded(result, comparable),
        "mape_judgement": judge_mape(metrics, comparable),
    }
    return result


def canonical_json(value: object) -> str:
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def _check_output_path(input_path: Path, output_path: Path) -> Path:
    source, target = input_path.resolve(), output_path.resolve()
    if target.suffix.lower() != ".json":
        raise EvalError("출력 파일은 .json이어야 합니다.")
    if target.name.lower().startswith("baseline"):
        raise EvalError(
            "평가 결과를 기준선 파일 이름으로 저장하지 않습니다(기준선 확정은 별도 승인)."
        )
    if target == source or source.parent == target.parent or source.parent in target.parents:
        raise EvalError("출력 파일은 입력 파일이 있는 폴더(또는 그 하위)에 둘 수 없습니다.")
    if target.exists():
        raise EvalError("출력 파일이 이미 있습니다. 덮어쓰지 않습니다.")
    return target


def run(
    input_path: Path,
    output_path: Path,
    generated_at: datetime,
    start_month: str = DEFAULT_START_MONTH,
    end_month: str = DEFAULT_END_MONTH,
    demo_as_of: date = DEFAULT_DEMO_AS_OF,
) -> dict[str, object]:
    source = input_path.resolve()
    if not source.is_file():
        raise EvalError("입력 파일이 없습니다.")
    target = _check_output_path(source, output_path)
    with source.open("rb") as handle:  # 읽기 전용
        content = handle.read()
    before = hashlib.sha256(content).hexdigest()
    reproducible = evaluate(content, source.name, start_month, end_month, demo_as_of)
    document: dict[str, object] = {
        "result_kind": RESULT_KIND,
        "reproducible": reproducible,
        "reproducible_sha256": hashlib.sha256(
            canonical_json(reproducible).encode("utf-8")
        ).hexdigest(),
        # 재현성 판정에서 제외하는 실행 정보 (절대 경로는 남기지 않는다)
        "run_metadata": {
            "generated_at": generated_at.isoformat(timespec="seconds"),
            "output_file": target.name,
        },
    }
    if hashlib.sha256(source.read_bytes()).hexdigest() != before:
        raise EvalError("처리 중 입력 파일이 바뀌었습니다.")
    target.parent.mkdir(parents=True, exist_ok=True)
    with target.open("x", encoding="utf-8") as out:  # x: 이미 있으면 실패
        json.dump(document, out, ensure_ascii=False, indent=2, sort_keys=True)
        out.write("\n")
    return document


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="D1 기준선 회귀 평가 (DATASET §5, 결과는 기준선 아님)"
    )
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--start-month", default=DEFAULT_START_MONTH)
    parser.add_argument("--end-month", default=DEFAULT_END_MONTH)
    parser.add_argument("--demo-as-of", type=date.fromisoformat, default=DEFAULT_DEMO_AS_OF)
    args = parser.parse_args(argv)
    try:
        document = run(
            args.input,
            args.output,
            datetime.now(UTC),
            args.start_month,
            args.end_month,
            args.demo_as_of,
        )
    except EvalError as exc:
        parser.exit(2, f"eval_baseline: {exc}\n")
    print(json.dumps({"reproducible_sha256": document["reproducible_sha256"]}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
