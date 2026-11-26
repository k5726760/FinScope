"""단계 4 이상 지출 판정 (SPEC §3.C, AGENTS §9.1 이상치). 가짜 fixture만 쓴다."""

import itertools
import random
import statistics
from datetime import date, timedelta
from decimal import Decimal

import pytest
from fastapi.testclient import TestClient

from app.domain.anomaly import (
    AnomalyJudgement,
    AnomalyTarget,
    VariableExpense,
    baseline_window,
    detect,
)
from app.main import app
from tests.conftest import AUTH_HEADERS

_ids = itertools.count(1)
TARGET_DAY = date(2019, 9, 22)
# 표본평균 6000, 표본표준편차(n − 1) 정확히 4000 → 16000원은 z = 정확히 2.5
EXACT_BASELINE = [1000, 1000, 2000, 2000, 7000, 8000, 9000, 10000, 10000, 10000]


def var(day: date, amount: int, category: str = "Restaurants") -> VariableExpense:
    return VariableExpense(next(_ids), day, category, amount)


def spread(amounts: list[int], end: date = TARGET_DAY - timedelta(days=1)) -> list[VariableExpense]:
    """기준 분포 창 안의 서로 다른 날짜에 금액을 놓는다."""
    return [var(end - timedelta(days=i), a) for i, a in enumerate(amounts)]


def judge_one(
    amount: int, baseline: list[VariableExpense], day: date = TARGET_DAY
) -> AnomalyJudgement:
    results = detect([AnomalyTarget(var(day, amount), 0)], baseline)
    assert len(results) == 1
    return results[0]


# ----- z 경계 (A3) -----


def test_exact_z_of_two_point_five_is_anomaly() -> None:
    result = judge_one(16000, spread(EXACT_BASELINE))

    assert result.is_anomaly is True
    assert result.anomaly_reason == "Z_SCORE"
    assert result.anomaly_score == "2.500"
    assert (result.sample_size, result.sample_mean, result.sample_std) == (10, "6000.00", "4000.00")


def test_just_below_boundary_is_not_anomaly_even_if_displayed_as_2_500() -> None:
    # z = 9999 / 4000 = 2.49975 → 출력은 반올림해 "2.500"이지만 판정은 반올림 전 값으로 한다.
    result = judge_one(15999, spread(EXACT_BASELINE))

    assert result.is_anomaly is False
    assert result.anomaly_reason is None
    assert result.anomaly_score == "2.500"


def test_boundary_holds_for_large_amounts_without_float_error() -> None:
    scale = 10**8  # 금액 최대 1조 원 근처에서도 정확해야 한다
    baseline = spread([a * scale // 1000 for a in EXACT_BASELINE])
    assert judge_one(16 * scale, baseline).is_anomaly is True
    assert judge_one(16 * scale - 1, baseline).is_anomaly is False


def test_below_mean_is_never_anomaly() -> None:
    result = judge_one(1, spread(EXACT_BASELINE))
    assert result.is_anomaly is False
    assert result.anomaly_score is not None and result.anomaly_score.startswith("-")


def test_sample_standard_deviation_uses_n_minus_one() -> None:
    amounts = [1200, 3400, 2500, 8000, 4100, 3900, 2200, 3100, 5000, 2700, 4400]
    result = judge_one(30000, spread(amounts))

    expected = Decimal(str(statistics.stdev(amounts))).quantize(Decimal("0.01"))
    assert result.sample_std == str(expected)
    assert result.sample_std != str(
        Decimal(str(statistics.pstdev(amounts))).quantize(Decimal("0.01"))
    )


def test_score_matches_documented_three_decimal_format() -> None:
    result = judge_one(25000, spread(EXACT_BASELINE))
    assert result.anomaly_score == "4.750"  # (25000 − 6000) / 4000


# ----- 표본 수 -----


def test_nine_samples_is_insufficient() -> None:
    result = judge_one(10**9, spread(EXACT_BASELINE[:9]))

    assert (result.is_anomaly, result.anomaly_reason, result.sample_size) == (
        False,
        "INSUFFICIENT_SAMPLES",
        9,
    )
    assert (result.anomaly_score, result.sample_mean, result.sample_std) == (None, None, None)


def test_ten_samples_is_judged() -> None:
    result = judge_one(10**9, spread(EXACT_BASELINE))
    assert (result.is_anomaly, result.sample_size) == (True, 10)


def test_zero_variance_is_not_judged() -> None:
    result = judge_one(10**9, spread([5000] * 12))

    assert (result.is_anomaly, result.anomaly_reason, result.anomaly_score) == (
        False,
        "ZERO_VARIANCE",
        None,
    )
    assert (result.sample_mean, result.sample_std) == ("5000.00", "0.00")


# ----- 기준 분포 범위 -----


def test_same_day_and_future_transactions_are_not_in_baseline() -> None:
    same_day = [var(TARGET_DAY, a) for a in EXACT_BASELINE]
    future = [var(TARGET_DAY + timedelta(days=i + 1), a) for i, a in enumerate(EXACT_BASELINE)]

    assert judge_one(16000, same_day + future).sample_size == 0


def test_same_day_targets_do_not_affect_each_other() -> None:
    baseline = spread(EXACT_BASELINE)
    a, b = var(TARGET_DAY, 16000), var(TARGET_DAY, 900000)
    together = detect([AnomalyTarget(a, 0), AnomalyTarget(b, 0)], baseline)
    alone = detect([AnomalyTarget(a, 0)], baseline)
    assert together[0] == alone[0]


def test_twelve_month_window_is_inclusive() -> None:
    assert baseline_window(TARGET_DAY) == (date(2018, 9, 22), date(2019, 9, 21))
    inside = [var(date(2018, 9, 22), 1000)] + spread(EXACT_BASELINE[1:])
    outside = [var(date(2018, 9, 21), 1000)] + spread(EXACT_BASELINE[1:])

    assert judge_one(16000, inside).sample_size == 10
    assert judge_one(16000, outside).sample_size == 9


def test_window_on_leap_day_clamps_to_month_end() -> None:
    leap = date(2020, 2, 29)
    assert baseline_window(leap) == (date(2019, 2, 28), date(2020, 2, 28))
    base = [var(date(2020, 1, 1) + timedelta(days=i), a) for i, a in enumerate(EXACT_BASELINE[1:])]
    assert judge_one(16000, [var(date(2019, 2, 28), 1000), *base], leap).sample_size == 10
    assert judge_one(16000, [var(date(2019, 2, 27), 1000), *base], leap).sample_size == 9


def test_other_categories_are_not_in_baseline() -> None:
    baseline = [var(TARGET_DAY - timedelta(days=i + 1), 1000, "Groceries") for i in range(20)]
    assert judge_one(16000, baseline).sample_size == 0


def test_past_anomalies_stay_in_baseline() -> None:
    # 과거에 이상 지출로 판정된 큰 금액도 기준 분포에 넣는다 (빼면 판정이 연쇄적으로 늘어난다)
    normal = spread([5000 + i * 10 for i in range(9)])
    past_spike = var(TARGET_DAY - timedelta(days=60), 200000)
    result = judge_one(60000, [*normal, past_spike])

    assert result.sample_size == 10
    assert result.is_anomaly is False


def test_targets_are_baseline_for_later_targets() -> None:
    earlier = [AnomalyTarget(e, 0) for e in spread(EXACT_BASELINE)]
    later = AnomalyTarget(var(TARGET_DAY, 16000), 3)
    results = detect([later, *earlier], [])

    final = next(r for r in results if r.transaction_id == later.expense.transaction_id)
    assert (final.is_anomaly, final.sample_size, final.version) == (True, 10, 3)


# ----- 재현성 -----


def test_result_does_not_depend_on_input_order() -> None:
    rng = random.Random(7)
    baseline = [
        var(TARGET_DAY - timedelta(days=rng.randint(1, 400)), rng.randint(1000, 90000))
        for _ in range(60)
    ]
    targets = [AnomalyTarget(var(TARGET_DAY - timedelta(days=d), 150000), 0) for d in (0, 30, 90)]
    expected = detect(targets, baseline)

    for _ in range(20):
        t, b = targets[:], baseline[:]
        rng.shuffle(t)
        rng.shuffle(b)
        assert detect(t, b) == expected


# ----- HTTP -----


def test_endpoint_returns_exact_boundary_result() -> None:
    baseline = [
        {
            "transaction_id": 100 + i,
            "transacted_on": str(TARGET_DAY - timedelta(days=i + 1)),
            "category": "Restaurants",
            "amount_krw": a,
        }
        for i, a in enumerate(EXACT_BASELINE)
    ]
    body = {
        "request_id": "req-anomaly",
        "as_of_date": "2019-10-01",
        "ledger_version": 9,
        "targets": [
            {
                "transaction_id": 1,
                "version": 2,
                "transacted_on": "2019-09-22",
                "category": "Restaurants",
                "amount_krw": 16000,
            }
        ],
        "baseline": baseline,
    }
    response = TestClient(app).post(
        "/internal/v1/anomaly-detections", json=body, headers=AUTH_HEADERS
    )

    assert response.status_code == 200
    assert response.json()["results"] == [
        {
            "transaction_id": 1,
            "version": 2,
            "is_anomaly": True,
            "anomaly_reason": "Z_SCORE",
            "anomaly_score": "2.500",
            "sample_size": 10,
            "sample_mean": "6000.00",
            "sample_std": "4000.00",
        }
    ]
    assert response.json()["ledger_version"] == 9


@pytest.mark.parametrize("reason", ["BASELINE_TOO_LARGE"])
def test_core_only_reason_is_never_produced(reason: str) -> None:
    # BASELINE_TOO_LARGE는 Core가 정한다 (P5). Analytics 결과에는 나오지 않는다.
    results = detect([AnomalyTarget(var(TARGET_DAY, 1), 0)], spread(list(range(1, 5001))))
    assert all(r.anomaly_reason != reason for r in results)


def test_single_and_batch_requests_agree_given_same_baseline() -> None:
    # 결정 ③: 대상끼리 기준 분포가 되는 일괄 요청과, 같은 거래를 baseline으로 보낸 단건 요청이 같다.
    expenses = spread([*EXACT_BASELINE, 16000, 3000, 90000])
    batch = {r.transaction_id: r for r in detect([AnomalyTarget(e, 0) for e in expenses], [])}
    for e in expenses:
        others = [o for o in expenses if o.transaction_id != e.transaction_id]
        assert detect([AnomalyTarget(e, 0)], others) == [batch[e.transaction_id]]


def test_target_repeated_in_baseline_is_counted_once_and_never_for_itself() -> None:
    baseline = spread(EXACT_BASELINE)
    tgt = var(TARGET_DAY - timedelta(days=30), 16000)
    alone = detect([AnomalyTarget(tgt, 0)], baseline)
    repeated = detect([AnomalyTarget(tgt, 0)], [*baseline, tgt])  # 같은 거래가 baseline에도 있음
    assert repeated == alone

    later = var(TARGET_DAY, 16000)
    with_dup = detect([AnomalyTarget(tgt, 0), AnomalyTarget(later, 0)], [*baseline, tgt])
    without_dup = detect([AnomalyTarget(tgt, 0), AnomalyTarget(later, 0)], baseline)
    assert with_dup == without_dup  # 나중 거래의 기준 분포에도 한 번만 들어간다


def test_endpoint_accepts_same_transaction_in_targets_and_baseline() -> None:
    # 결정 ①: 내용이 같은 거래가 두 목록에 함께 오는 정상 사용 사례는 거부하지 않는다.
    item = {
        "transaction_id": 1,
        "transacted_on": "2019-08-01",
        "category": "Restaurants",
        "amount_krw": 5000,
    }
    body = {
        "request_id": "req-overlap",
        "as_of_date": "2019-10-01",
        "ledger_version": 1,
        "targets": [dict(item, version=0)],
        "baseline": [item],
    }
    client = TestClient(app)
    assert (
        client.post("/internal/v1/anomaly-detections", json=body, headers=AUTH_HEADERS).status_code
        == 200
    )

    body["baseline"] = [dict(item, amount_krw=5001)]
    response = client.post("/internal/v1/anomaly-detections", json=body, headers=AUTH_HEADERS)
    assert (response.status_code, response.json()["code"]) == (400, "INVALID_REQUEST")
