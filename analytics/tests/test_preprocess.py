"""단계 6 오프라인 전처리 (DATASET §4, §6).

직접 만든 가짜 CSV만 쓴다. 실제 Kaggle 파일은 읽지 않는다.
"""

import csv
import hashlib
import json
import shutil
from datetime import UTC, datetime
from pathlib import Path

import pytest

from training.preprocess_d1 import (
    PREPROCESS_VERSION,
    PreprocessError,
    normalize_description,
    parse_d1,
    preprocess_file,
)

FIXTURES = Path(__file__).parent / "fixtures" / "offline"
FIXED_TIME = datetime(2026, 11, 26, 0, 0, tzinfo=UTC)


@pytest.fixture
def raw_copy(tmp_path: Path) -> Path:
    raw_dir = tmp_path / "raw"
    raw_dir.mkdir()
    return Path(shutil.copy(FIXTURES / "fake_d1.csv", raw_dir / "fake_d1.csv"))


def read_rows(path: Path) -> list[dict[str, str]]:
    with path.open(encoding="utf-8", newline="") as handle:
        return list(csv.DictReader(handle))


def test_rows_are_validated_and_failures_recorded() -> None:
    rows, failed, duplicates = parse_d1((FIXTURES / "fake_d1.csv").read_bytes())

    assert len(rows) == 8
    assert [(f.row_number, f.reason) for f in failed] == [
        (9, "INVALID_DATE"),  # 02/30
        (10, "INVALID_AMOUNT"),  # 음수
        (11, "INVALID_AMOUNT"),  # 소수 셋째 자리
        (12, "UNKNOWN_TRANSACTION_TYPE"),
        (13, "MISSING_FIELD"),
    ]
    assert duplicates == 1  # 완전 중복도 지우지 않고 건수만 센다
    assert sum(1 for r in rows if r.description == "Fake Bakery") == 3


def test_usd_is_converted_with_fixed_rate_half_up() -> None:
    rows, _, _ = parse_d1((FIXTURES / "fake_d1.csv").read_bytes())
    by_amount = {r.original_amount: r.amount_krw for r in rows}

    assert by_amount == {
        "1.75": 2354,  # 2353.75 → 2354
        "10.10": 13585,  # 13584.5 → 13585 (정확히 .5는 올림)
        "2000.00": 2_690_000,
        "500.00": 672_500,
        "9200.00": 12_374_000,
    }
    assert {(r.original_currency, r.exchange_rate) for r in rows} == {("USD", "1345")}


def test_card_payment_is_kept_but_excluded_in_both_directions() -> None:
    rows, _, _ = parse_d1((FIXTURES / "fake_d1.csv").read_bytes())
    card = [r for r in rows if r.category == "Credit Card Payment"]

    assert sorted(r.tx_type for r in card) == ["EXPENSE", "INCOME"]
    assert all(r.is_excluded and r.exclusion_reason == "CARD_PAYMENT" for r in card)
    assert not any(r.is_excluded for r in rows if r.category != "Credit Card Payment")


def test_type_mapping_dates_and_description_normalization() -> None:
    rows, _, _ = parse_d1((FIXTURES / "fake_d1.csv").read_bytes())

    assert rows[0].tx_type == "EXPENSE" and rows[2].tx_type == "INCOME"
    assert rows[1].transacted_on == "2018-01-02"  # 1/2/2018 (앞자리 0 생략)
    assert rows[1].description == "Fake Diner, Inc."
    movie = rows[-1]
    assert (movie.description, movie.normalized_description) == (
        "Fake  Movie   Club.",
        "fake movie club",
    )
    assert movie.category == "Movies & DVDs"  # 카테고리는 추정 매핑 없이 그대로
    assert movie.account_name == ""


@pytest.mark.parametrize(
    ("text", "expected"),
    [
        (
            "  Mike's  Construction Co. ",
            "mike s construction co",
        ),  # Core DescriptionNormalizer 예시
        ("NETFLIX.COM", "netflix com"),
        ("Ｓｐｏｔｉｆｙ", "spotify"),  # NFKC
        ("", ""),
    ],
)
def test_normalize_description_matches_core_rule(text: str, expected: str) -> None:
    assert normalize_description(text) == expected


def test_other_dataset_formats_are_rejected() -> None:
    with pytest.raises(PreprocessError, match="헤더"):
        parse_d1((FIXTURES / "fake_d2_format.csv").read_bytes())


def test_preprocess_writes_outputs_and_keeps_source_unchanged(
    raw_copy: Path, tmp_path: Path
) -> None:
    before = hashlib.sha256(raw_copy.read_bytes()).hexdigest()
    mtime = raw_copy.stat().st_mtime_ns
    out = tmp_path / "processed" / "run1"

    manifest = preprocess_file(raw_copy, out, FIXED_TIME)

    assert hashlib.sha256(raw_copy.read_bytes()).hexdigest() == before
    assert raw_copy.stat().st_mtime_ns == mtime
    assert manifest["source_sha256"] == before
    assert manifest["source_file"] == "fake_d1.csv"
    assert str(tmp_path) not in json.dumps(manifest, ensure_ascii=False)  # 절대 경로 없음
    assert manifest["preprocess_version"] == PREPROCESS_VERSION
    assert manifest["exchange_rate_usd_krw"] == "1345"
    assert manifest["currency_status"] == "ASSUMED_USD_UNVERIFIED"
    assert (manifest["total_rows"], manifest["processed_rows"]) == (13, 8)
    assert manifest["excluded_rows"] == {"CARD_PAYMENT": 2}
    assert (manifest["period_start"], manifest["period_end"]) == ("2018-01-01", "2018-01-31")
    assert manifest["generated_at"] == "2026-11-26T00:00:00+00:00"

    written = (out / "transactions.csv").read_bytes()
    assert hashlib.sha256(written).hexdigest() == manifest["output_sha256"]
    assert json.loads((out / "manifest.json").read_text("utf-8")) == manifest
    assert read_rows(out / "transactions.csv")[0]["amount_krw"] == "2354"


def test_same_input_gives_identical_output(raw_copy: Path, tmp_path: Path) -> None:
    first = preprocess_file(raw_copy, tmp_path / "a", FIXED_TIME)
    second = preprocess_file(raw_copy, tmp_path / "b", FIXED_TIME)

    assert first == {**second, "generated_at": first["generated_at"]}
    assert (tmp_path / "a" / "transactions.csv").read_bytes() == (
        tmp_path / "b" / "transactions.csv"
    ).read_bytes()


def test_existing_output_is_not_overwritten(raw_copy: Path, tmp_path: Path) -> None:
    out = tmp_path / "out"
    preprocess_file(raw_copy, out, FIXED_TIME)
    original = (out / "transactions.csv").read_bytes()

    with pytest.raises(PreprocessError, match="이미"):
        preprocess_file(raw_copy, out, FIXED_TIME)
    assert (out / "transactions.csv").read_bytes() == original


@pytest.mark.parametrize("relative", [".", "sub"])
def test_output_inside_source_folder_is_refused(raw_copy: Path, relative: str) -> None:
    with pytest.raises(PreprocessError, match="원본"):
        preprocess_file(raw_copy, raw_copy.parent / relative, FIXED_TIME)
    assert sorted(p.name for p in raw_copy.parent.iterdir()) == ["fake_d1.csv"]
