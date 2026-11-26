"""날짜 계산. 기준일은 항상 인자로 받는다. Analytics는 자기 시계를 쓰지 않는다 (SPEC §3.0)."""

import calendar
from datetime import date


def days_in_month(year: int, month: int) -> int:
    return calendar.monthrange(year, month)[1]


def shift_month(year: int, month: int, delta: int) -> tuple[int, int]:
    """(연, 월)을 delta개월 옮긴다."""
    index = year * 12 + (month - 1) + delta
    return index // 12, index % 12 + 1


def minus_months(day: date, months: int) -> date:
    """months개월 전 같은 날. 그 달에 같은 날이 없으면 말일로 맞춘다 (P4 결정 A5).

    예: 2020-02-29 − 12개월 = 2019-02-28, 2019-03-31 − 1개월 = 2019-02-28.
    """
    year, month = shift_month(day.year, day.month, -months)
    return date(year, month, min(day.day, days_in_month(year, month)))


def month_start(day: date) -> date:
    return day.replace(day=1)
