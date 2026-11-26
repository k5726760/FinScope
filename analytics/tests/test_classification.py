"""단계 3 고정비/변동비 분류 (SPEC §3.A, AGENTS §9.1 분류). 가짜 fixture만 쓴다."""

import itertools
import random
from datetime import date

import pytest

from app.domain.classification import (
    Classification,
    ClassificationTarget,
    Expense,
    classify,
    most_common_day,
)

_ids = itertools.count(1)


def exp(
    day: str, amount: int, desc: str = "streaming plus", category: str = "Music", tx_id: int = 0
) -> Expense:
    return Expense(tx_id or next(_ids), date.fromisoformat(day), desc, category, amount)


def target(expense: Expense, overridden: bool = False, version: int = 0) -> ClassificationTarget:
    return ClassificationTarget(expense, version, overridden)


def only(results: list[Classification]) -> Classification:
    assert len(results) == 1
    return results[0]


# ----- 카테고리 규칙 -----


@pytest.mark.parametrize(
    "category",
    ["Mortgage & Rent", "Utilities", "Mobile Phone", "Internet", "Auto Insurance", "Television"],
)
def test_category_rule_is_fixed_without_history(category: str) -> None:
    result = only(classify([target(exp("2019-09-05", 1000, "city water", category))], []))

    assert (result.expense_type, result.classification_reason) == ("FIXED", "CATEGORY_RULE")
    assert result.billing_day == 5


def test_category_rule_billing_day_uses_most_common_day_in_three_months() -> None:
    history = [
        exp("2019-07-03", 1000, "power co", "Utilities"),
        exp("2019-08-01", 1000, "power co", "Utilities"),
        exp("2019-06-01", 1000, "power co", "Utilities"),  # 3개월 창 밖이라 무시
    ]
    result = only(classify([target(exp("2019-09-03", 1000, "power co", "Utilities"))], history))
    assert result.billing_day == 3  # 3일 2회, 1일 1회


def test_category_rule_takes_priority_over_recurring() -> None:
    history = [
        exp("2019-07-10", 50000, "phone co", "Mobile Phone"),
        exp("2019-08-10", 50000, "phone co", "Mobile Phone"),
    ]
    result = only(classify([target(exp("2019-09-10", 50000, "phone co", "Mobile Phone"))], history))
    assert result.classification_reason == "CATEGORY_RULE"


# ----- 반복 결제 감지 -----


def three_months(
    amounts: tuple[int, int, int] = (14378, 14378, 14378),
    days: tuple[int, int, int] = (9, 9, 9),
    category: str = "Music",
    target_month: str = "2019-09",
) -> tuple[list[Expense], ClassificationTarget]:
    year, month = map(int, target_month.split("-"))
    months = [
        ((year * 12 + month - 1 - k) // 12, (year * 12 + month - 1 - k) % 12 + 1) for k in (2, 1, 0)
    ]
    expenses = [
        exp(f"{y:04d}-{m:02d}-{d:02d}", a, category=category)
        for (y, m), a, d in zip(months, amounts, days, strict=True)
    ]
    return expenses[:2], target(expenses[2])


def test_recurring_three_consecutive_months_is_fixed() -> None:
    history, tgt = three_months()
    result = only(classify([tgt], history))

    assert (result.expense_type, result.classification_reason, result.billing_day) == (
        "FIXED",
        "RECURRING_PATTERN",
        9,
    )


def test_only_two_months_is_not_recurring() -> None:
    history, tgt = three_months()
    result = only(classify([tgt], history[1:]))
    assert (result.expense_type, result.classification_reason) == ("VARIABLE", "DEFAULT")
    assert result.billing_day is None


def test_gap_month_is_not_recurring() -> None:
    history = [exp("2019-06-09", 14378), exp("2019-08-09", 14378)]
    assert only(classify([target(exp("2019-09-09", 14378))], history)).expense_type == "VARIABLE"


def test_two_payments_in_one_month_is_not_recurring() -> None:
    history, tgt = three_months()
    history.append(exp("2019-08-20", 14378))
    assert only(classify([tgt], history)).expense_type == "VARIABLE"


@pytest.mark.parametrize(
    ("amounts", "expected"),
    [
        ((9500, 10000, 10500), "FIXED"),  # 중앙값 10000의 정확히 ±5%
        ((9499, 10000, 10500), "VARIABLE"),
        ((9500, 10000, 10501), "VARIABLE"),
        ((10000, 10000, 10000), "FIXED"),
    ],
)
def test_amount_tolerance_is_five_percent_of_median_inclusive(
    amounts: tuple[int, int, int], expected: str
) -> None:
    history, tgt = three_months(amounts=amounts)
    assert only(classify([tgt], history)).expense_type == expected


@pytest.mark.parametrize(
    ("days", "expected"),
    [
        ((9, 12, 10), "FIXED"),
        ((9, 13, 10), "VARIABLE"),
        ((28, 30, 31), "FIXED"),
        ((27, 30, 31), "VARIABLE"),
    ],
)
def test_billing_day_spread_at_most_three_days(days: tuple[int, int, int], expected: str) -> None:
    history, tgt = three_months(days=days, target_month="2019-10")  # 8·9·10월 (31·30·31일)
    assert only(classify([tgt], history)).expense_type == expected


def test_recurring_billing_day_tie_picks_earliest_day() -> None:
    history, tgt = three_months(days=(11, 9, 10))
    assert only(classify([tgt], history)).billing_day == 9


@pytest.mark.parametrize(
    "category",
    [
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
    ],
)
def test_excluded_categories_stay_variable_even_when_pattern_matches(category: str) -> None:
    # 식당에서 매달 같은 날 같은 금액을 3개월 써도 FIXED가 아니다 (SPEC §7 분류 오탐)
    history, tgt = three_months(category=category)
    result = only(classify([tgt], history))
    assert (result.expense_type, result.classification_reason) == ("VARIABLE", "DEFAULT")


def test_recurring_matches_by_description_even_if_category_changed() -> None:
    # D1의 Netflix처럼 같은 가맹점이 달마다 다른 카테고리로 기록된 경우 (SPEC §3.A:
    # "Netflix(카테고리가 Movies & DVDs로 기록된 기간 포함)"를 잡는다, DATASET §2.1)
    history = [
        exp("2019-07-05", 13900, "netflix", "Television"),
        exp("2019-08-05", 13900, "netflix", "Movies & DVDs"),
    ]
    result = only(classify([target(exp("2019-09-05", 13900, "netflix", "Movies & DVDs"))], history))
    assert result.classification_reason == "RECURRING_PATTERN"


def test_different_description_does_not_count() -> None:
    history, tgt = three_months()
    history[0] = exp("2019-07-09", 14378, "other service")
    assert only(classify([tgt], history)).expense_type == "VARIABLE"


def test_recurring_across_year_boundary() -> None:
    history, tgt = three_months(target_month="2019-01")  # 2018-11, 2018-12, 2019-01
    assert only(classify([tgt], history)).expense_type == "FIXED"


def test_targets_are_history_for_each_other() -> None:
    # 3개월치 CSV를 한 번에 올리면 모두 targets로 온다.
    history, tgt = three_months()
    results = classify([target(history[0]), target(history[1]), tgt], [])
    assert [r.expense_type for r in results] == ["VARIABLE", "VARIABLE", "FIXED"]


# ----- 사용자 확정값 -----


def test_user_overridden_target_is_not_returned() -> None:
    history, tgt = three_months()
    overridden = target(tgt.expense, overridden=True)
    assert classify([overridden], history) == []


def test_user_overridden_transaction_still_counts_as_history() -> None:
    history, tgt = three_months()
    july = target(history[0], overridden=True)
    results = classify([july, target(history[1]), tgt], [])
    assert [r.transaction_id for r in results] == [
        history[1].transaction_id,
        tgt.expense.transaction_id,
    ]
    assert results[-1].classification_reason == "RECURRING_PATTERN"


def test_version_is_echoed() -> None:
    result = only(classify([target(exp("2019-09-09", 1000, "x", "Utilities"), version=7)], []))
    assert result.version == 7


# ----- 재현성 -----


def test_result_does_not_depend_on_input_order() -> None:
    history, tgt = three_months()
    others = [
        exp(f"2019-0{m}-{d:02d}", 1000 + d, f"shop {d}", "Shopping")
        for m in (7, 8, 9)
        for d in (1, 15)
    ]
    targets = [tgt, *(target(o) for o in others if o.transacted_on.month == 9)]
    pool = history + [o for o in others if o.transacted_on.month != 9]
    expected = classify(targets, pool)

    rng = random.Random(0)
    for _ in range(20):
        shuffled_targets, shuffled_pool = targets[:], pool[:]
        rng.shuffle(shuffled_targets)
        rng.shuffle(shuffled_pool)
        assert classify(shuffled_targets, shuffled_pool) == expected
    assert [r.transaction_id for r in expected] == sorted(r.transaction_id for r in expected)


def test_most_common_day_tie_breaks_to_earliest() -> None:
    assert most_common_day([15, 3, 15, 3, 20]) == 3
    assert most_common_day([31]) == 31


def test_single_and_batch_requests_agree_given_same_history() -> None:
    # 결정 ③: 대상끼리 이력이 되는 일괄 요청과, 같은 거래를 history로 보낸 단건 요청의 결과가 같다.
    history, tgt = three_months()
    batch = {
        r.transaction_id: r for r in classify([target(history[0]), target(history[1]), tgt], [])
    }
    for item in (target(history[0]), target(history[1]), tgt):
        rest = [
            e for e in [*history, tgt.expense] if e.transaction_id != item.expense.transaction_id
        ]
        assert only(classify([item], rest)) == batch[item.expense.transaction_id]


@pytest.mark.parametrize(
    ("categories", "expected"),
    [
        (("Music", "Music", "Music"), ("FIXED", "RECURRING_PATTERN")),
        (("Music", "Movies & DVDs", "Health & Fitness"), ("FIXED", "RECURRING_PATTERN")),
        (("Music", "Restaurants", "Music"), ("VARIABLE", "DEFAULT")),  # 직전 달만 제외 카테고리
        (("Restaurants", "Music", "Music"), ("VARIABLE", "DEFAULT")),  # 두 달 전만 제외 카테고리
        (("Restaurants", "Shopping", "Music"), ("VARIABLE", "DEFAULT")),  # 과거 두 건 모두 제외
        (("Music", "Music", "Restaurants"), ("VARIABLE", "DEFAULT")),  # 대상만 제외
    ],
)
def test_recurring_requires_all_three_in_allowed_categories(
    categories: tuple[str, str, str], expected: tuple[str, str]
) -> None:
    # 결정 ④ (나): 반복 결제에 쓰인 3건 모두 제외 목록에 없어야 한다 (2026-11-26 확정).
    two_ago, prev, current = (
        exp(f"2019-0{m}-09", 14378, "same shop", c)
        for m, c in zip((7, 8, 9), categories, strict=True)
    )
    for history in ([two_ago, prev], [prev, two_ago]):  # 입력 순서와 무관
        result = only(classify([target(current)], history))
        assert (result.expense_type, result.classification_reason) == expected
        assert result.billing_day == (9 if expected[0] == "FIXED" else None)


def test_excluded_history_does_not_limit_category_rule_or_user_override() -> None:
    # 결정 ④는 반복 결제 규칙에만 적용한다.
    history = [
        exp("2019-07-05", 1000, "city water", "Restaurants"),
        exp("2019-08-05", 1000, "city water", "Restaurants"),
    ]
    by_category = only(
        classify([target(exp("2019-09-05", 1000, "city water", "Utilities"))], history)
    )
    assert (by_category.expense_type, by_category.classification_reason) == (
        "FIXED",
        "CATEGORY_RULE",
    )

    overridden = target(exp("2019-09-05", 1000, "city water", "Music"), overridden=True)
    assert classify([overridden], history) == []
