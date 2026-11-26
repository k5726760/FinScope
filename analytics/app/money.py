"""금액·소수 값 계산 규칙 (AGENTS §1.2, §3, SPEC §2.3, P4 결정 A2·A3).

- 입력 금액은 원 단위 정수다. 중간 계산은 `Fraction`(정확한 유리수)으로 하고 반올림하지 않는다.
  `Decimal` 나눗셈은 정밀도(기본 28자리)에서 잘리므로, 정확히 정수가 되는 값을 올림할 때 1원이
  틀어질 수 있다. `Fraction`은 이런 손실이 없다. float는 쓰지 않는다.
- 반올림은 출력할 때 한 번만 한다. 출력용으로 반올림한 값을 다시 계산에 쓰지 않는다.
"""

import math
from decimal import ROUND_HALF_UP, Decimal
from fractions import Fraction

# 학습·평가용 고정 환율 (DATASET §4). 서비스 CSV 업로드의 사용자 지정 환율(SPEC §2.2)과는 별개다.
TRAINING_USD_KRW_RATE = Decimal("1345")

# 런웨이 장기 방향 계산용 평균 월 일수 (SPEC §3.D, AGENTS §3)
AVERAGE_DAYS_PER_MONTH = Fraction(304375, 10000)  # 30.4375


def ceil_won(value: Fraction) -> int:
    """예상 지출: 원 단위 올림 (MoneyRounding.EXPECTED_EXPENSE = UP)."""
    return math.ceil(value)


def to_decimal_string(value: Fraction | Decimal | int, places: int) -> str:
    """10진수 문자열, 소수 `places`자리 HALF_UP (0.5는 0에서 먼 쪽). 예: 28044.295 → "28044.30"."""
    exact = Fraction(value)
    scale = 10**places
    magnitude = abs(exact) * scale
    rounded = math.floor(magnitude + Fraction(1, 2))
    sign = "-" if exact < 0 and rounded != 0 else ""
    integer_part, fraction_part = divmod(rounded, scale)
    if places == 0:
        return f"{sign}{integer_part}"
    return f"{sign}{integer_part}.{fraction_part:0{places}d}"


def convert_to_krw(amount: Decimal, rate: Decimal = TRAINING_USD_KRW_RATE) -> int:
    """외화 → 원화. `amount × rate`를 원 단위 HALF_UP (DATASET §4, CURRENCY_CONVERSION)."""
    return int((amount * rate).quantize(Decimal("1"), rounding=ROUND_HALF_UP))
