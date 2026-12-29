"""이상 지출 판정 (SPEC §3.C).

- 판정 대상과 기준 분포는 Core가 변동비·집계 포함·일반 거래만 골라 보낸다 (API.md §7.4).
- 기준 분포: 같은 카테고리, 거래일이 [판정 거래일 − 12개월, 판정 거래일 − 1일]인 거래.
  판정 거래 자신, 같은 날짜의 다른 거래, 미래 거래는 넣지 않는다. 과거 이상치는 넣는다.
- 표본 10건 미만 → INSUFFICIENT_SAMPLES, 표본표준편차(n − 1) 0 → ZERO_VARIANCE.
- z ≥ 2.5 → 이상 지출(Z_SCORE). 판정은 반올림 전 정확한 값으로 한다 (P4 결정 A3):
  z ≥ 2.5 ⇔ (금액 − 평균) ≥ 0 이고 (금액 − 평균)² ≥ 6.25 × 분산. 평균·분산은 `Fraction`이라
  부동소수점 오차가 경계 판정을 바꾸지 않는다.
- 출력: anomaly_score 소수 셋째 자리, sample_mean·sample_std 소수 둘째 자리 (HALF_UP).
"""

from collections.abc import Sequence
from dataclasses import dataclass
from datetime import date, timedelta
from decimal import Decimal, localcontext
from fractions import Fraction
from typing import Literal

from app.domain.dates import minus_months
from app.money import to_decimal_string

BASELINE_MONTHS = 12
MIN_SAMPLES = 10
Z_THRESHOLD = Fraction(5, 2)
_SQRT_PRECISION = 50

Reason = Literal["Z_SCORE", "INSUFFICIENT_SAMPLES", "ZERO_VARIANCE"]


@dataclass(frozen=True)
class VariableExpense:
    transaction_id: int
    transacted_on: date
    category: str
    amount_krw: int


@dataclass(frozen=True)
class AnomalyTarget:
    expense: VariableExpense
    version: int


@dataclass(frozen=True)
class AnomalyJudgement:
    transaction_id: int
    version: int
    is_anomaly: bool
    anomaly_reason: Reason | None
    anomaly_score: str | None
    sample_size: int
    sample_mean: str | None
    sample_std: str | None


def baseline_window(day: date) -> tuple[date, date]:
    """[거래일 − 12개월, 거래일 − 1일] (양 끝 포함, 월말 보정은 A5)."""
    return minus_months(day, BASELINE_MONTHS), day - timedelta(days=1)


def _sqrt(value: Fraction) -> Decimal:
    with localcontext() as ctx:
        ctx.prec = _SQRT_PRECISION
        return (Decimal(value.numerator) / Decimal(value.denominator)).sqrt()


def _z_string(deviation: Fraction, variance: Fraction) -> str:
    with localcontext() as ctx:
        ctx.prec = _SQRT_PRECISION
        z = (Decimal(deviation.numerator) / Decimal(deviation.denominator)) / _sqrt(variance)
    return to_decimal_string(z, 3)


def judge(target: AnomalyTarget, pool: Sequence[VariableExpense]) -> AnomalyJudgement:
    expense = target.expense
    start, end = baseline_window(expense.transacted_on)
    samples = [
        p.amount_krw
        for p in pool
        if p.category == expense.category
        and start <= p.transacted_on <= end
        and p.transaction_id != expense.transaction_id
    ]
    n = len(samples)
    if n < MIN_SAMPLES:
        return AnomalyJudgement(
            expense.transaction_id,
            target.version,
            False,
            "INSUFFICIENT_SAMPLES",
            None,
            n,
            None,
            None,
        )
    total = sum(samples)
    mean = Fraction(total, n)
    # 표본분산 (n − 1): Σ(a − 평균)² = Σa² − (Σa)²/n. 정수로 구해 오차 없이 표본별 합과 같다.
    variance = Fraction(n * sum(a * a for a in samples) - total * total, n * (n - 1))
    mean_text = to_decimal_string(mean, 2)
    if variance == 0:
        return AnomalyJudgement(
            expense.transaction_id,
            target.version,
            False,
            "ZERO_VARIANCE",
            None,
            n,
            mean_text,
            to_decimal_string(0, 2),
        )
    deviation = Fraction(expense.amount_krw) - mean
    is_anomaly = deviation >= 0 and deviation * deviation >= Z_THRESHOLD * Z_THRESHOLD * variance
    return AnomalyJudgement(
        transaction_id=expense.transaction_id,
        version=target.version,
        is_anomaly=is_anomaly,
        anomaly_reason="Z_SCORE" if is_anomaly else None,
        anomaly_score=_z_string(deviation, variance),
        sample_size=n,
        sample_mean=mean_text,
        sample_std=to_decimal_string(_sqrt(variance), 2),
    )


def detect(
    targets: Sequence[AnomalyTarget], baseline: Sequence[VariableExpense]
) -> list[AnomalyJudgement]:
    """대상끼리도 서로의 기준 분포가 될 수 있다. 결과는 transaction_id 오름차순."""
    pool_by_id = {b.transaction_id: b for b in baseline}
    pool_by_id.update({t.expense.transaction_id: t.expense for t in targets})
    pool = list(pool_by_id.values())
    return [judge(t, pool) for t in sorted(targets, key=lambda t: t.expense.transaction_id)]
