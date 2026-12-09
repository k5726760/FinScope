"""D1 형식(Kaggle `personal_transactions.csv`) 오프라인 전처리 (DATASET §4, §6).

이 스크립트는 오프라인 평가 준비용이며 서비스 API와 무관하다. 표준 라이브러리만 쓴다.

정책
- 원본은 읽기 전용으로 연다. 처리 전후 SHA-256을 비교해 원본이 바뀌지 않았음을 확인한다.
- 결과는 원본과 다른 폴더에 새 파일로만 만든다(덮어쓰지 않음).
  기본 위치 `data/processed/`는 git 제외.
- 금액: 원본 USD 금액·통화를 보존하고, 학습용 고정 환율 1 USD = 1,345 KRW를 Decimal × HALF_UP으로
  원 단위 정수화한다. 서비스 업로드의 사용자 지정 환율(SPEC §2.2)과는 별개다.
- `Credit Card Payment`는 행을 지우지 않고 `is_excluded = true`, `CARD_PAYMENT`로 표시한다
  (SPEC §2.2).
- 완전 중복 행도 지우지 않는다(날짜·금액만으로 중복 삭제 금지, DATASET §4.6). 건수만 기록한다.
- 카테고리는 원본 값을 그대로 둔다. 매핑은 미확정이라 추정하지 않는다 (DATASET §4.3, §8).
- D1 형식만 받는다(헤더가 다르면 거부). D2·D3는 다른 용도, D4는 D1 파생이라
  평가에 쓰지 않는다 (DATASET §2).

실제 파일 실행 (2026-12-09 정정): G5는 2026-12-08 완료됐다(DATASET §2.8). 실제 D1 실행은
별도 사용자 승인 단계(PLAN P34-3)에서만 한다. 테스트는 가짜 CSV만 쓴다.

입력 식별 (2026-12-09, PLAN P34-2):
- `--expected-sha256`(선택)을 주면 원본 바이트의 SHA-256이 이 값과 같을 때만 처리한다.
  형식(16진수 64자, 대소문자 무관)이 틀리거나 값이 다르면 출력 폴더·파일을 만들지 않고 실패한다.
- 생략하면 예전과 똑같이 동작한다(하위 호환). 단, 실제 D1 공식 전처리에서는 DATASET에 기록된
  D1 SHA-256을 반드시 넘긴다(DATASET §5.1).
- 이 옵션은 전처리 결과(정규화 CSV 바이트·manifest 필드)를 바꾸지 않으므로
  `PREPROCESS_VERSION`은 그대로다. 이 버전은 `eval_baseline.py` 결과의 재현 블록에도
  들어가므로 바꾸면 기준선 비교가 달라진다.

실행 예 (analytics 폴더, 승인된 실행에서만):
    .venv\\Scripts\\python.exe -m training.preprocess_d1 `
        --input <D1 경로> --output-dir data\\processed\\d1\\run-1 `
        --expected-sha256 <DATASET 기록 D1 SHA-256>
"""

import argparse
import csv
import hashlib
import io
import json
import re
import sys
import unicodedata
from collections import Counter
from collections.abc import Sequence
from dataclasses import asdict, dataclass
from datetime import UTC, date, datetime
from decimal import Decimal
from pathlib import Path

from app.money import TRAINING_USD_KRW_RATE, convert_to_krw
from app.version import ANALYTICS_VERSION

PREPROCESS_VERSION = "d1-preprocess-v1"
D1_HEADER = ["Date", "Description", "Amount", "Transaction Type", "Category", "Account Name"]
CARD_PAYMENT_CATEGORY = "Credit Card Payment"
SOURCE_CURRENCY = "USD"
# DATASET §2.1: 미국 가맹점명·센트 단위로 USD로 간주. 출처 페이지 확인 전까지 추정값이다 (G5).
CURRENCY_STATUS = "ASSUMED_USD_UNVERIFIED"
PROCESSED_FILE = "transactions.csv"
MANIFEST_FILE = "manifest.json"

_DATE = re.compile(r"^(\d{1,2})/(\d{1,2})/(\d{4})$")
_AMOUNT = re.compile(r"^\d+(\.\d{1,2})?$")
_SHA256 = re.compile(r"^[0-9a-fA-F]{64}$")
PROCESSED_COLUMNS = [
    "row_number",
    "transacted_on",
    "description",
    "normalized_description",
    "original_amount",
    "original_currency",
    "exchange_rate",
    "amount_krw",
    "tx_type",
    "category",
    "account_name",
    "is_excluded",
    "exclusion_reason",
]


class PreprocessError(ValueError):
    """파일 단위 오류(헤더 불일치, 출력 위치 문제 등). 행 단위 오류는 실패 행으로 기록한다."""


@dataclass(frozen=True)
class ProcessedRow:
    row_number: int
    transacted_on: str
    description: str
    normalized_description: str
    original_amount: str
    original_currency: str
    exchange_rate: str
    amount_krw: int
    tx_type: str
    category: str
    account_name: str
    is_excluded: bool
    exclusion_reason: str


@dataclass(frozen=True)
class FailedRow:
    row_number: int
    reason: str


def normalize_description(description: str) -> str:
    """Core의 `DescriptionNormalizer`와 같은 규칙.

    NFKC → 소문자 → 문자·숫자가 아니면 공백 → 연속 공백 하나 → 앞뒤 공백 제거.
    예: "  Mike's  Construction Co. " → "mike s construction co".
    """
    text = unicodedata.normalize("NFKC", description).lower()
    cleaned = "".join(ch if ch.isalnum() else " " for ch in text)
    return " ".join(cleaned.split())


def _parse_date(value: str) -> date | None:
    match = _DATE.match(value)
    if not match:
        return None
    month, day, year = (int(part) for part in match.groups())
    try:
        return date(year, month, day)
    except ValueError:
        return None


def _parse_row(row_number: int, values: Sequence[str]) -> ProcessedRow | FailedRow:
    if len(values) != len(D1_HEADER):
        return FailedRow(row_number, "COLUMN_COUNT_MISMATCH")
    raw_date, description, raw_amount, raw_type, category, account = (v.strip() for v in values)
    if not all((raw_date, description, raw_amount, raw_type, category)):
        return FailedRow(row_number, "MISSING_FIELD")
    transacted_on = _parse_date(raw_date)
    if transacted_on is None:
        return FailedRow(row_number, "INVALID_DATE")
    if not _AMOUNT.match(raw_amount) or Decimal(raw_amount) <= 0:
        return FailedRow(row_number, "INVALID_AMOUNT")
    tx_type = {"debit": "EXPENSE", "credit": "INCOME"}.get(raw_type.lower())
    if tx_type is None:
        return FailedRow(row_number, "UNKNOWN_TRANSACTION_TYPE")
    amount = Decimal(raw_amount)
    is_card_payment = category == CARD_PAYMENT_CATEGORY
    return ProcessedRow(
        row_number=row_number,
        transacted_on=transacted_on.isoformat(),
        description=description,
        normalized_description=normalize_description(description),
        original_amount=str(amount.quantize(Decimal("0.01"))),
        original_currency=SOURCE_CURRENCY,
        exchange_rate=str(TRAINING_USD_KRW_RATE),
        amount_krw=convert_to_krw(amount),
        tx_type=tx_type,
        category=category,
        account_name=account,
        is_excluded=is_card_payment,
        exclusion_reason="CARD_PAYMENT" if is_card_payment else "",
    )


def parse_d1(content: bytes) -> tuple[list[ProcessedRow], list[FailedRow], int]:
    """(정상 행, 실패 행, 완전 중복 행 수). 행 번호는 헤더를 1행으로 센 파일 행 번호다."""
    try:
        text = content.decode("utf-8-sig")
    except UnicodeDecodeError as exc:
        raise PreprocessError("D1 파일은 UTF-8이어야 합니다.") from exc
    reader = csv.reader(io.StringIO(text, newline=""))
    header = next(reader, None)
    if header is None or [h.strip() for h in header] != D1_HEADER:
        raise PreprocessError("D1 형식 헤더가 아닙니다.")
    processed: list[ProcessedRow] = []
    failed: list[FailedRow] = []
    seen: Counter[tuple[str, ...]] = Counter()
    for row_number, values in enumerate(reader, start=2):
        if not any(v.strip() for v in values):
            continue  # 빈 줄
        seen[tuple(values)] += 1
        result = _parse_row(row_number, values)
        if isinstance(result, ProcessedRow):
            processed.append(result)
        else:
            failed.append(result)
    duplicates = sum(count - 1 for count in seen.values())
    return processed, failed, duplicates


def sha256_of(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def normalize_sha256(value: str) -> str:
    """기대 SHA-256 형식을 확인하고 소문자로 돌려준다. 공백·접두어·길이 오류는 거부한다."""
    if not _SHA256.fullmatch(value):
        raise PreprocessError("기대 SHA-256 형식이 아닙니다(16진수 64자).")
    return value.lower()


def _render_processed(rows: Sequence[ProcessedRow]) -> bytes:
    buffer = io.StringIO(newline="")
    writer = csv.DictWriter(buffer, fieldnames=PROCESSED_COLUMNS, lineterminator="\n")
    writer.writeheader()
    for row in rows:
        record = asdict(row)
        record["is_excluded"] = "true" if row.is_excluded else "false"
        writer.writerow(record)
    return buffer.getvalue().encode("utf-8")


def preprocess_file(
    input_path: Path,
    output_dir: Path,
    generated_at: datetime,
    expected_sha256: str | None = None,
) -> dict[str, object]:
    """원본을 읽어 `output_dir`에 정규화 CSV와 manifest를 만든다. manifest를 돌려준다.

    `expected_sha256`을 주면 원본 해시가 같을 때만 처리하고, 다르면 아무것도 쓰지 않고 실패한다.
    """
    expected = None if expected_sha256 is None else normalize_sha256(expected_sha256)
    source = input_path.resolve()
    target = output_dir.resolve()
    if not source.is_file():
        raise PreprocessError("입력 파일이 없습니다.")
    if target == source.parent or source.parent in target.parents:
        raise PreprocessError("출력 폴더는 원본 파일이 있는 폴더(또는 그 하위)가 아니어야 합니다.")
    processed_path, manifest_path = target / PROCESSED_FILE, target / MANIFEST_FILE
    if processed_path.exists() or manifest_path.exists():
        raise PreprocessError("출력 파일이 이미 있습니다. 덮어쓰지 않습니다.")

    with source.open("rb") as handle:  # 읽기 전용
        content = handle.read()
    source_hash = hashlib.sha256(content).hexdigest()
    if expected is not None and source_hash != expected:
        raise PreprocessError("입력 파일 SHA-256이 기대값과 다릅니다. 승인된 원본이 아닙니다.")
    rows, failed, duplicates = parse_d1(content)
    processed_bytes = _render_processed(rows)

    dates = [row.transacted_on for row in rows]
    manifest: dict[str, object] = {
        "preprocess_version": PREPROCESS_VERSION,
        "analytics_version": ANALYTICS_VERSION,
        "source_file": source.name,  # 절대 경로는 남기지 않는다
        "source_sha256": source_hash,
        "source_currency": SOURCE_CURRENCY,
        "currency_status": CURRENCY_STATUS,
        "exchange_rate_usd_krw": str(TRAINING_USD_KRW_RATE),
        "rounding": "HALF_UP",
        "total_rows": len(rows) + len(failed),
        "processed_rows": len(rows),
        "failed_rows": [asdict(f) for f in failed],
        "excluded_rows": {"CARD_PAYMENT": sum(1 for row in rows if row.is_excluded)},
        "exact_duplicate_rows": duplicates,
        "period_start": min(dates) if dates else None,
        "period_end": max(dates) if dates else None,
        "output_file": PROCESSED_FILE,
        "output_sha256": hashlib.sha256(processed_bytes).hexdigest(),
        "generated_at": generated_at.isoformat(timespec="seconds"),
    }

    target.mkdir(parents=True, exist_ok=True)
    with processed_path.open("xb") as out:  # x: 이미 있으면 실패
        out.write(processed_bytes)
    with manifest_path.open("x", encoding="utf-8") as out:
        json.dump(manifest, out, ensure_ascii=False, indent=2)
        out.write("\n")

    if sha256_of(source) != source_hash:
        raise PreprocessError("처리 중 원본 파일이 바뀌었습니다.")
    return manifest


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="D1 형식 CSV 오프라인 전처리 (DATASET §4)")
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument(
        "--expected-sha256",
        default=None,
        help="원본 SHA-256 기대값. 다르면 아무것도 만들지 않고 실패한다(실제 D1 실행에서는 필수).",
    )
    args = parser.parse_args(argv)
    try:
        manifest = preprocess_file(
            args.input, args.output_dir, datetime.now(UTC), args.expected_sha256
        )
    except PreprocessError as exc:
        print(f"preprocess_d1: 실패: {exc}", file=sys.stderr)
        return 2
    print(
        json.dumps(
            {k: manifest[k] for k in ("processed_rows", "output_sha256")}, ensure_ascii=False
        )
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
