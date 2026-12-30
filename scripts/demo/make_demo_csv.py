"""분석 체험용 합성 CSV를 만든다. 실제 거래나 공개 데이터는 쓰지 않는다.

실행 날짜(한국 시간)의 직전 3개월 전체와 이번 달 1일부터 실행 날짜까지의 지출을
국내 카드 형식(SOLO-CARD-V1)으로 쓴다. 난수를 쓰지 않아 날짜가 같으면 결과도 같다.
파일만 만들며 DB나 네트워크에는 접속하지 않는다. 같은 이름의 파일이 있으면 덮어쓰지 않는다.

실행: py -3.12 scripts/demo/make_demo_csv.py
"""

import argparse
import calendar
import csv
from datetime import date, datetime, timedelta, timezone
from pathlib import Path

KST = timezone(timedelta(hours=9))
DEFAULT_OUT = Path(__file__).resolve().parents[2] / "storage" / "demo"
HEADER = ("이용일자", "카드명", "가맹점명", "이용금액", "업종", "취소여부")
CARD = "합성카드"

# 매달 반복하는 지출: 일, 가맹점, 금액, 업종. 모든 달에 있는 28일까지만 쓴다.
FIXED = (
    (5, "합성주거", 700_000, "주거비"),
    (10, "합성통신", 55_000, "이동통신"),
    (15, "합성영상", 13_500, "OTT구독"),
    (20, "합성공과금", 48_000, "공과금"),
)
VARIABLE = (
    (1, "합성식당", 12_000, "일반음식점"),
    (3, "합성마트", 32_000, "슈퍼마켓"),
    (6, "합성카페", 4_500, "커피전문점"),
    (8, "합성식당", 15_000, "일반음식점"),
    (11, "합성쇼핑", 39_000, "온라인쇼핑"),
    (12, "합성마트", 36_000, "슈퍼마켓"),
    (14, "합성식당", 11_000, "일반음식점"),
    (16, "합성카페", 5_500, "커피전문점"),
    (18, "합성식당", 14_000, "일반음식점"),
    (20, "합성마트", 30_000, "슈퍼마켓"),
    (22, "합성쇼핑", 45_000, "온라인쇼핑"),
    (23, "합성식당", 16_000, "일반음식점"),
    (25, "합성카페", 5_000, "커피전문점"),
    (27, "합성식당", 13_000, "일반음식점"),
    (28, "합성마트", 34_000, "슈퍼마켓"),
)
# 실행 날짜에 한 번 넣는 평소보다 큰 지출
LARGE = ("합성회식", 180_000, "일반음식점")

# 안내 문서에서 입력하라고 하는 재무정보. 예상값 계산에만 쓴다.
MONTHLY_INCOME = 3_000_000
TARGET_SAVINGS = 500_000

Row = tuple[date, str, int, str]


def basis_months(today: date) -> list[date]:
    """직전 3개월의 1일. 오래된 달부터."""
    index = today.year * 12 + today.month - 1
    return [date(i // 12, i % 12 + 1, 1) for i in range(index - 3, index)]


def build_rows(today: date) -> list[Row]:
    rows: list[Row] = [
        (first.replace(day=day), shop, amount, industry)
        for first in [*basis_months(today), today.replace(day=1)]
        for day, shop, amount, industry in FIXED + VARIABLE
        if first.replace(day=day) <= today
    ]
    rows.append((today, *LARGE))
    return sorted(rows, key=lambda row: row[0])


def expected(today: date) -> dict[str, int]:
    """SPEC §3.B, §3.D, §3.F의 식으로 구한 예상값. 정수로 계산해 원 단위로 올리거나 버린다."""
    fixed = sum(amount for _, _, amount, _ in FIXED)
    variable = 3 * sum(amount for _, _, amount, _ in VARIABLE)
    observed = sum(calendar.monthrange(m.year, m.month)[1] for m in basis_months(today))
    days = calendar.monthrange(today.year, today.month)[1]
    long_term = fixed - (-variable * 487 // (16 * observed))  # 한 달 평균 30.4375일 = 487/16
    this_month = today.replace(day=1)
    return {
        "이번 달 총 소비 금액": sum(row[2] for row in build_rows(today) if row[0] >= this_month),
        "이번 달 예상 지출": fixed - (-variable * days // observed),
        "장기 예상 월 지출": long_term,
        "월 순현금흐름": MONTHLY_INCOME - long_term,
        "일일 예산": (MONTHLY_INCOME - fixed - TARGET_SAVINGS) // days,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description="분석 체험용 합성 CSV를 만듭니다.")
    parser.add_argument("--date", type=date.fromisoformat, help="기준 날짜 YYYY-MM-DD(기본: 오늘)")
    parser.add_argument("--out", type=Path, default=DEFAULT_OUT, help="저장할 폴더")
    args = parser.parse_args()
    now = datetime.now(KST).date()
    today: date = args.date or now
    if today > now:
        parser.error("미래 날짜는 쓸 수 없습니다. 업로드할 때 거절됩니다.")

    args.out.mkdir(parents=True, exist_ok=True)
    path: Path = args.out / f"demo_{today.isoformat()}.csv"
    rows = build_rows(today)
    try:
        with path.open("x", encoding="utf-8-sig", newline="") as file:
            writer = csv.writer(file)
            writer.writerow(HEADER)
            writer.writerows(
                (day.isoformat(), CARD, shop, amount, kind, "N") for day, shop, amount, kind in rows
            )
    except FileExistsError:
        parser.error(f"이미 있는 파일이라 덮어쓰지 않았습니다: {path}")

    print(f"파일: {path}")
    print(f"거래: {len(rows)}건 ({rows[0][0]} ~ {rows[-1][0]})")
    print(f"재무정보의 잔액 기준일에는 {today.isoformat()}을 넣어 주세요.")
    print("안내대로 입력했을 때의 예상값")
    for name, amount in expected(today).items():
        print(f"  {name}: {amount:,}원")


if __name__ == "__main__":
    main()
