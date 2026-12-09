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
    main,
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


# --- 입력 식별(--expected-sha256), 2026-12-09 P34-2. 가짜 CSV만 쓴다. ---


def sha256_hex(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def test_matching_expected_hash_gives_same_result_as_no_option(
    raw_copy: Path, tmp_path: Path
) -> None:
    plain = preprocess_file(raw_copy, tmp_path / "plain", FIXED_TIME)
    checked = preprocess_file(raw_copy, tmp_path / "checked", FIXED_TIME, sha256_hex(raw_copy))

    assert checked == plain  # manifest 계약 그대로(새 필드 없음)
    assert (tmp_path / "checked" / "transactions.csv").read_bytes() == (
        tmp_path / "plain" / "transactions.csv"
    ).read_bytes()


def test_expected_hash_is_case_insensitive(raw_copy: Path, tmp_path: Path) -> None:
    manifest = preprocess_file(raw_copy, tmp_path / "out", FIXED_TIME, sha256_hex(raw_copy).upper())

    assert manifest["source_sha256"] == sha256_hex(raw_copy)


def test_mismatched_expected_hash_writes_nothing(raw_copy: Path, tmp_path: Path) -> None:
    before = sha256_hex(raw_copy)
    out = tmp_path / "processed" / "run1"

    with pytest.raises(PreprocessError, match="기대값과 다릅니다"):
        preprocess_file(raw_copy, out, FIXED_TIME, "0" * 64)

    assert not out.exists() and not out.parent.exists()
    assert sha256_hex(raw_copy) == before


@pytest.mark.parametrize(
    "bad",
    [
        "",
        "abc",
        "0" * 63,
        "0" * 65,
        "g" * 64,
        " " + "0" * 64,
        "0" * 64 + "\n",
        "sha256:" + "0" * 64,
    ],
)
def test_malformed_expected_hash_is_refused_before_reading(
    raw_copy: Path, tmp_path: Path, bad: str
) -> None:
    out = tmp_path / "out"
    with pytest.raises(PreprocessError, match="형식"):
        preprocess_file(raw_copy, out, FIXED_TIME, bad)
    assert not out.exists()


def test_same_header_but_different_content_is_refused(raw_copy: Path, tmp_path: Path) -> None:
    approved = sha256_hex(raw_copy)
    altered = tmp_path / "altered" / "fake_d1.csv"
    altered.parent.mkdir()
    altered.write_bytes(raw_copy.read_bytes().replace(b"Fake Bakery", b"Fake Bakerz", 1))

    with pytest.raises(PreprocessError, match="기대값과 다릅니다"):
        preprocess_file(altered, tmp_path / "out", FIXED_TIME, approved)
    assert not (tmp_path / "out").exists()


def test_d4_like_header_with_month_column_is_refused(tmp_path: Path) -> None:
    content = (FIXTURES / "fake_d4_format.csv").read_bytes()
    with pytest.raises(PreprocessError, match="헤더"):
        parse_d1(content)

    raw = tmp_path / "raw" / "fake_d4_format.csv"
    raw.parent.mkdir()
    raw.write_bytes(content)
    with pytest.raises(PreprocessError, match="헤더"):
        preprocess_file(raw, tmp_path / "out", FIXED_TIME)
    assert not (tmp_path / "out").exists()


def test_existing_output_is_kept_even_with_expected_hash(raw_copy: Path, tmp_path: Path) -> None:
    out = tmp_path / "out"
    preprocess_file(raw_copy, out, FIXED_TIME, sha256_hex(raw_copy))
    snapshot = {p.name: p.read_bytes() for p in out.iterdir()}

    with pytest.raises(PreprocessError, match="이미"):
        preprocess_file(raw_copy, out, FIXED_TIME, sha256_hex(raw_copy))
    assert {p.name: p.read_bytes() for p in out.iterdir()} == snapshot


def test_cli_exit_codes_and_no_output_on_failure(
    raw_copy: Path, tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    bad_out = tmp_path / "bad"
    assert (
        main(
            [
                "--input",
                str(raw_copy),
                "--output-dir",
                str(bad_out),
                "--expected-sha256",
                "f" * 64,
            ]
        )
        == 2
    )
    assert "기대값과 다릅니다" in capsys.readouterr().err
    assert not bad_out.exists()

    good_out = tmp_path / "good"
    assert (
        main(
            [
                "--input",
                str(raw_copy),
                "--output-dir",
                str(good_out),
                "--expected-sha256",
                sha256_hex(raw_copy),
            ]
        )
        == 0
    )
    assert sorted(p.name for p in good_out.iterdir()) == ["manifest.json", "transactions.csv"]
    # 옵션 없는 기존 호출도 그대로 동작한다(하위 호환)
    assert main(["--input", str(raw_copy), "--output-dir", str(tmp_path / "legacy")]) == 0
