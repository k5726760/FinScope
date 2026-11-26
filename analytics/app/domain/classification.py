"""고정비/변동비 분류 (SPEC §3.A).

판정 우선순위:
  1. 사용자 확정값(`is_user_overridden`) → 결과에 넣지 않는다 (덮어쓰지 않음, API.md §7.2).
  2. 카테고리 규칙 → FIXED (CATEGORY_RULE)
  3. 반복 결제 감지 → FIXED (RECURRING_PATTERN)
  4. 그 외 → VARIABLE (DEFAULT)

분류는 거래일 기준이고 `as_of_date`와 무관하다 (SPEC §3.0).
"""

from collections import Counter
from collections.abc import Iterable, Sequence
from dataclasses import dataclass
from datetime import date
from fractions import Fraction
from typing import Literal

from app.domain.dates import shift_month

FIXED_CATEGORIES = frozenset(
    {"Mortgage & Rent", "Utilities", "Mobile Phone", "Internet", "Auto Insurance", "Television"}
)
RECURRING_EXCLUDED_CATEGORIES = frozenset(
    {
        "Restaurants",
        "Groceries",
        "Gas & Fuel",
        "Shopping",
        "Fast Food",
        "Coffee Shops",
        "Alcohol & Bars",
        "Food & Dining",
        "Entertainment",
        "Home Improvement",
        "Electronics & Software",
    }
)
ResultType = Literal["FIXED", "VARIABLE"]
Reason = Literal["CATEGORY_RULE", "RECURRING_PATTERN", "DEFAULT"]

RECURRING_MONTHS = 3
AMOUNT_TOLERANCE = Fraction(5, 100)  # 중앙값의 ±5%
MAX_DAY_SPREAD = 3  # 결제일(일자) 최댓값 − 최솟값


@dataclass(frozen=True)
class Expense:
    transaction_id: int
    transacted_on: date
    normalized_description: str
    category: str
    amount_krw: int


@dataclass(frozen=True)
class ClassificationTarget:
    expense: Expense
    version: int
    is_user_overridden: bool


@dataclass(frozen=True)
class Classification:
    transaction_id: int
    version: int
    expense_type: ResultType
    classification_reason: Reason
    billing_day: int | None


def most_common_day(days: Iterable[int]) -> int:
    """가장 많이 나온 일자, 동률이면 가장 이른 일자 (SPEC §3.A, 보수적 선택)."""
    counts = Counter(days)
    if not counts:
        raise ValueError("no days")
    top = max(counts.values())
    return min(day for day, count in counts.items() if count == top)


def _window_months(day: date) -> list[tuple[int, int]]:
    """거래가 속한 달과 그 직전 2개월 (오래된 달부터)."""
    return [shift_month(day.year, day.month, -k) for k in range(RECURRING_MONTHS - 1, -1, -1)]


def _same_item_in_window(target: Expense, pool: Sequence[Expense]) -> list[Expense]:
    months = set(_window_months(target.transacted_on))
    return [
        e
        for e in pool
        if e.normalized_description == target.normalized_description
        and (e.transacted_on.year, e.transacted_on.month) in months
    ]


def _recurring_occurrences(target: Expense, pool: Sequence[Expense]) -> list[Expense] | None:
    """반복 결제 조건을 모두 만족하면 3건을, 아니면 None을 준다."""
    same_item = _same_item_in_window(target, pool)
    occurrences: list[Expense] = []
    for year, month in _window_months(target.transacted_on):
        in_month = [
            e for e in same_item if (e.transacted_on.year, e.transacted_on.month) == (year, month)
        ]
        if len(in_month) != 1:  # 3개월 모두에 각 1회씩
            return None
        occurrences.append(in_month[0])
    # 3건 모두 반복 판정 허용 카테고리여야 한다. 카테고리끼리 같을 필요는 없다
    # (2026-11-26 사용자 확정, P4 결정 ④). 카테고리 규칙·사용자 확정에는 적용하지 않는다.
    if any(e.category in RECURRING_EXCLUDED_CATEGORIES for e in occurrences):
        return None
    amounts = sorted(e.amount_krw for e in occurrences)
    median = amounts[1]
    if any(abs(Fraction(a - median)) > AMOUNT_TOLERANCE * median for a in amounts):
        return None
    days = [e.transacted_on.day for e in occurrences]
    if max(days) - min(days) > MAX_DAY_SPREAD:
        return None
    return occurrences


def classify(
    targets: Sequence[ClassificationTarget], history: Sequence[Expense]
) -> list[Classification]:
    """대상 거래를 분류한다. 대상끼리도 서로의 반복 판정 이력이 된다(한 번에 올린 CSV 등).

    결과는 transaction_id 오름차순이라 입력 순서와 무관하게 같다.
    """
    pool_by_id = {e.transaction_id: e for e in history}
    pool_by_id.update({t.expense.transaction_id: t.expense for t in targets})
    pool = sorted(pool_by_id.values(), key=lambda e: e.transaction_id)

    results: list[Classification] = []
    for target in sorted(targets, key=lambda t: t.expense.transaction_id):
        if target.is_user_overridden:
            continue
        expense = target.expense
        if expense.category in FIXED_CATEGORIES:
            days = [e.transacted_on.day for e in _same_item_in_window(expense, pool)]
            results.append(
                Classification(
                    expense.transaction_id,
                    target.version,
                    "FIXED",
                    "CATEGORY_RULE",
                    most_common_day(days),
                )
            )
            continue
        occurrences = _recurring_occurrences(expense, pool)
        if occurrences is not None:
            results.append(
                Classification(
                    expense.transaction_id,
                    target.version,
                    "FIXED",
                    "RECURRING_PATTERN",
                    most_common_day(e.transacted_on.day for e in occurrences),
                )
            )
            continue
        results.append(
            Classification(expense.transaction_id, target.version, "VARIABLE", "DEFAULT", None)
        )
    return results
