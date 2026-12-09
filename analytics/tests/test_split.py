"""D1 고정 시간순 분할 도구 (DATASET §5.1, PLAN P34-2).

직접 만든 가짜 CSV만 쓴다. 실제 Kaggle 파일·전처리 결과는 읽지 않는다.
기대값은 분할 정의(반열림 구간)와 fixture 내용에서 손으로 정했다. 도구 출력을 복사하지 않았다.
"""

import csv
import hashlib
import io
import json
from collections.abc import Sequence
from datetime import UTC, date, datetime
from pathlib import Path

import pytest

from training.preprocess_d1 import PROCESSED_COLUMNS, preprocess_file
from training.split_d1 import (
    InputRow,
    SplitError,
    main,
    split_file,
    verify_partition,
)

FIXTURES = Path(__file__).parent / "fixtures" / "offline"
FIXED_TIME = datetime(2026, 12, 9, 0, 0, tzinfo=UTC)
LATER_TIME = datetime(2026, 12, 10, 12, 30, tzinfo=UTC)
HEADER = "Date,Description,Amount,Transaction Type,Category,Account Name\n"

# fake_d1_split.csv: 행 번호는 헤더를 1행으로 센 파일 행 번호다.
#  2 2018-01-01 / 3 2018-06-15 / 4 2018-12-31 / 10 2018-07-04  → train
#  5 2019-01-01 / 6 2019-03-31                                  → validation
#  7·8 2019-04-01 / 9 2019-09-30                                → test
EXPECTED_FIXTURE_SPLIT = {"train": [2, 3, 4, 10], "validation": [5, 6], "test": [7, 8, 9]}


def sha256_hex(content: bytes) -> str:
    return hashlib.sha256(content).hexdigest()


def preprocess(tmp_path: Path, csv_bytes: bytes, name: str = "run") -> tuple[Path, str]:
    """가짜 원본을 정식 전처리 도구로 처리하고 (전처리 폴더, 원본 해시)를 돌려준다."""
    raw = tmp_path / "raw" / name / "source.csv"
    raw.parent.mkdir(parents=True)
    raw.write_bytes(csv_bytes)
    out = tmp_path / "processed" / name
    preprocess_file(raw, out, FIXED_TIME)
    return out, sha256_hex(csv_bytes)


def fixture_processed(tmp_path: Path) -> tuple[Path, str]:
    return preprocess(tmp_path, (FIXTURES / "fake_d1_split.csv").read_bytes())


def csv_with_dates(dates: Sequence[str]) -> bytes:
    """D1 형식 가짜 원본. 날짜는 M/D/YYYY."""
    lines = [f"{d},Fake Shop {i},1.00,debit,Groceries,Fake Card\n" for i, d in enumerate(dates)]
    return (HEADER + "".join(lines)).encode("utf-8")


def rewrite_processed(processed: Path, rows: Sequence[Sequence[str]], **overrides: object) -> None:
    """행 단위 검증용: 정규화 CSV를 직접 쓰고 manifest 해시·행 수를 맞춘다(필요하면 덮어씀)."""
    buffer = io.StringIO(newline="")
    writer = csv.writer(buffer, lineterminator="\n")
    writer.writerow(PROCESSED_COLUMNS)
    writer.writerows(rows)
    content = buffer.getvalue().encode("utf-8")
    (processed / "transactions.csv").write_bytes(content)
    manifest = json.loads((processed / "manifest.json").read_text("utf-8"))
    manifest.update(output_sha256=sha256_hex(content), processed_rows=len(rows))
    manifest.update(overrides)
    (processed / "manifest.json").write_text(json.dumps(manifest), "utf-8")


def row(number: str, day: str) -> list[str]:
    values = [
        number,
        day,
        "Fake",
        "fake",
        "1.00",
        "USD",
        "1345",
        "1345",
        "EXPENSE",
        "Groceries",
        "",
        "false",
        "",
    ]
    assert len(values) == len(PROCESSED_COLUMNS)
    return values


VALID_ROWS = [row("2", "2018-03-01"), row("3", "2019-02-01"), row("4", "2019-05-01")]


def read_split(output: Path, name: str) -> list[int]:
    return [int(line) for line in (output / f"{name}_rows.txt").read_text("ascii").splitlines()]


# --- 정상 분할과 경계 ---


def test_fixture_is_split_by_half_open_windows(tmp_path: Path) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    output = tmp_path / "splits" / "run-1"

    manifest = split_file(processed, output, source_hash, FIXED_TIME)

    assert {name: read_split(output, name) for name in EXPECTED_FIXTURE_SPLIT} == (
        EXPECTED_FIXTURE_SPLIT
    )
    assert manifest["split_definition"] == [
        {"name": "train", "start": "2018-01-01", "end_exclusive": "2019-01-01"},
        {"name": "validation", "start": "2019-01-01", "end_exclusive": "2019-04-01"},
        {"name": "test", "start": "2019-04-01", "end_exclusive": "2019-10-01"},
    ]
    assert manifest["interval_rule"] == "[start, end)"
    assert (manifest["processed_rows"], manifest["total_split_rows"]) == (9, 9)
    assert manifest["source_sha256"] == source_hash
    splits = manifest["splits"]
    assert isinstance(splits, dict)
    assert {k: (v["rows"], v["first_date"], v["last_date"]) for k, v in splits.items()} == {
        "train": (4, "2018-01-01", "2018-12-31"),
        "validation": (2, "2019-01-01", "2019-03-31"),
        "test": (3, "2019-04-01", "2019-09-30"),
    }
    for entry in splits.values():
        assert entry["sha256"] == sha256_hex((output / entry["file"]).read_bytes())
    assert sorted(p.name for p in output.iterdir()) == [
        "split_manifest.json",
        "test_rows.txt",
        "train_rows.txt",
        "validation_rows.txt",
    ]


@pytest.mark.parametrize(
    ("day", "expected"),
    [
        ("01/01/2018", "train"),
        ("12/31/2018", "train"),
        ("01/01/2019", "validation"),
        ("03/31/2019", "validation"),
        ("04/01/2019", "test"),
        ("09/30/2019", "test"),
    ],
)
def test_boundary_days_fall_in_exactly_one_window(tmp_path: Path, day: str, expected: str) -> None:
    # 2~4행은 각 구간 안쪽 기준 행, 5행이 검사 대상
    processed, source_hash = preprocess(
        tmp_path, csv_with_dates(["06/01/2018", "02/01/2019", "06/01/2019", day])
    )
    output = tmp_path / "out"
    split_file(processed, output, source_hash, FIXED_TIME)

    owners = [name for name in ("train", "validation", "test") if 5 in read_split(output, name)]
    assert owners == [expected]


@pytest.mark.parametrize("day", ["10/01/2019", "12/31/2017", "01/01/2020"])
def test_rows_outside_the_windows_fail_instead_of_being_dropped(tmp_path: Path, day: str) -> None:
    processed, source_hash = preprocess(
        tmp_path, csv_with_dates(["06/01/2018", "02/01/2019", "06/01/2019", day])
    )
    output = tmp_path / "out"

    with pytest.raises(SplitError, match="범위 밖"):
        split_file(processed, output, source_hash, FIXED_TIME)
    assert not output.exists()


def test_empty_window_is_refused(tmp_path: Path) -> None:
    # validation 구간에 행이 없다
    processed, source_hash = preprocess(tmp_path, csv_with_dates(["06/01/2018", "06/01/2019"]))
    output = tmp_path / "out"

    with pytest.raises(SplitError, match="`validation` 구간이 비어"):
        split_file(processed, output, source_hash, FIXED_TIME)
    assert not output.exists()


def test_zero_rows_are_refused(tmp_path: Path) -> None:
    processed, source_hash = preprocess(tmp_path, HEADER.encode("utf-8"))
    with pytest.raises(SplitError, match="행이 없습니다"):
        split_file(processed, tmp_path / "out", source_hash, FIXED_TIME)


# --- 누출 방지 불변 조건 ---


def test_partition_is_disjoint_complete_and_ordered(tmp_path: Path) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    output = tmp_path / "out"
    split_file(processed, output, source_hash, FIXED_TIME)
    parts = {name: read_split(output, name) for name in ("train", "validation", "test")}

    all_rows = [
        int(r["row_number"])
        for r in csv.DictReader((processed / "transactions.csv").read_text("utf-8").splitlines())
    ]
    sets = {k: set(v) for k, v in parts.items()}
    assert sets["train"].isdisjoint(sets["validation"])
    assert sets["train"].isdisjoint(sets["test"])
    assert sets["validation"].isdisjoint(sets["test"])
    assert sets["train"] | sets["validation"] | sets["test"] == set(all_rows)
    assert sum(len(v) for v in parts.values()) == len(all_rows) == 9
    assert all(v == sorted(v) for v in parts.values())
    # 출력에는 행 번호만 있고 거래 설명·금액은 없다
    for name in parts:
        text = (output / f"{name}_rows.txt").read_text("ascii")
        assert text.endswith("\n") and all(line.isdigit() for line in text.splitlines())


def test_verify_partition_detects_overlap_and_missing_rows() -> None:
    a, b, c = (
        InputRow(2, date(2018, 3, 1)),
        InputRow(3, date(2019, 2, 1)),
        InputRow(4, date(2019, 5, 1)),
    )
    with pytest.raises(SplitError, match="같은 행"):
        verify_partition([a, b, c], {"train": [a], "validation": [b, a], "test": [c]})
    with pytest.raises(SplitError, match="합집합"):
        verify_partition([a, b, c], {"train": [a], "validation": [b], "test": []})
    with pytest.raises(SplitError, match="겹칩니다"):
        verify_partition([a, b, c], {"train": [b], "validation": [a], "test": [c]})


# --- 입력 검증: 행 단위 ---


@pytest.mark.parametrize("bad_day", ["2018-02-30", "2018/03/01", "20180301", "", "2018-3-1"])
def test_invalid_dates_are_refused(tmp_path: Path, bad_day: str) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    rewrite_processed(processed, [*VALID_ROWS, row("5", bad_day)])

    with pytest.raises(SplitError, match="날짜"):
        split_file(processed, tmp_path / "out", source_hash, FIXED_TIME)


def test_duplicate_row_numbers_are_refused(tmp_path: Path) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    rewrite_processed(processed, [*VALID_ROWS, row("3", "2019-06-01")])

    with pytest.raises(SplitError, match="중복"):
        split_file(processed, tmp_path / "out", source_hash, FIXED_TIME)


@pytest.mark.parametrize("bad_number", ["0", "-1", "01", "1.0", "a", "", " 5"])
def test_invalid_row_identifiers_are_refused(tmp_path: Path, bad_number: str) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    rewrite_processed(processed, [*VALID_ROWS, row(bad_number, "2019-06-01")])

    with pytest.raises(SplitError, match="row_number"):
        split_file(processed, tmp_path / "out", source_hash, FIXED_TIME)


def test_wrong_column_count_and_header_are_refused(tmp_path: Path) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    rewrite_processed(processed, [*VALID_ROWS, row("5", "2019-06-01")[:-1]])
    with pytest.raises(SplitError, match="열 수"):
        split_file(processed, tmp_path / "out", source_hash, FIXED_TIME)

    content = b"row_number,transacted_on\n2,2018-03-01\n"
    (processed / "transactions.csv").write_bytes(content)
    manifest = json.loads((processed / "manifest.json").read_text("utf-8"))
    manifest.update(output_sha256=sha256_hex(content), processed_rows=1)
    (processed / "manifest.json").write_text(json.dumps(manifest), "utf-8")
    with pytest.raises(SplitError, match="헤더"):
        split_file(processed, tmp_path / "out", source_hash, FIXED_TIME)


# --- 입력 검증: manifest·해시 ---


def test_missing_manifest_or_csv_is_refused(tmp_path: Path) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    (processed / "manifest.json").unlink()
    with pytest.raises(SplitError, match="manifest가 없습니다"):
        split_file(processed, tmp_path / "out", source_hash, FIXED_TIME)

    processed2, source_hash2 = preprocess(
        tmp_path, (FIXTURES / "fake_d1_split.csv").read_bytes(), name="second"
    )
    (processed2 / "transactions.csv").unlink()
    with pytest.raises(SplitError, match="CSV가 없습니다"):
        split_file(processed2, tmp_path / "out2", source_hash2, FIXED_TIME)


@pytest.mark.parametrize(
    "field",
    [
        "preprocess_version",
        "source_sha256",
        "output_file",
        "output_sha256",
        "processed_rows",
        "period_start",
        "period_end",
    ],
)
def test_missing_required_manifest_field_is_refused(tmp_path: Path, field: str) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    manifest = json.loads((processed / "manifest.json").read_text("utf-8"))
    del manifest[field]
    (processed / "manifest.json").write_text(json.dumps(manifest), "utf-8")

    with pytest.raises(SplitError, match=f"필수 필드가 없습니다: {field}"):
        split_file(processed, tmp_path / "out", source_hash, FIXED_TIME)


@pytest.mark.parametrize(
    ("field", "value", "message"),
    [
        ("preprocess_version", "d1-preprocess-v2", "지원하지 않는 전처리 버전"),
        ("preprocess_version", "d4-preprocess-v1", "지원하지 않는 전처리 버전"),
        ("output_file", "../transactions.csv", "output_file"),
        ("processed_rows", "9", "processed_rows"),
        ("processed_rows", True, "processed_rows"),
        ("source_sha256", "not-a-hash", "source_sha256"),
        ("output_sha256", "0" * 63, "output_sha256"),
    ],
)
def test_bad_manifest_values_are_refused(
    tmp_path: Path, field: str, value: object, message: str
) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    manifest = json.loads((processed / "manifest.json").read_text("utf-8"))
    manifest[field] = value
    (processed / "manifest.json").write_text(json.dumps(manifest), "utf-8")

    with pytest.raises(SplitError, match=message):
        split_file(processed, tmp_path / "out", source_hash, FIXED_TIME)


def test_manifest_that_is_not_a_json_object_is_refused(tmp_path: Path) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    for content in ("not json", "[1, 2]"):
        (processed / "manifest.json").write_text(content, "utf-8")
        with pytest.raises(SplitError, match="JSON"):
            split_file(processed, tmp_path / "out", source_hash, FIXED_TIME)


def test_source_hash_other_than_the_approved_source_is_refused(tmp_path: Path) -> None:
    processed, _ = fixture_processed(tmp_path)

    with pytest.raises(SplitError, match="승인된 원본과 다릅니다"):
        split_file(processed, tmp_path / "out", "a" * 64, FIXED_TIME)
    with pytest.raises(SplitError, match="기대 원본 SHA-256 형식"):
        split_file(processed, tmp_path / "out", "a" * 63, FIXED_TIME)
    assert not (tmp_path / "out").exists()


def test_processed_result_of_an_altered_source_is_refused(tmp_path: Path) -> None:
    """같은 헤더·다른 내용의 원본에서 만든 전처리 결과는 승인된 원본 해시로 걸러진다."""
    original = (FIXTURES / "fake_d1_split.csv").read_bytes()
    _, approved_hash = preprocess(tmp_path, original, name="approved")
    altered_dir, altered_hash = preprocess(
        tmp_path, original.replace(b"Fake Cafe", b"Fake Cafx", 1), name="altered"
    )
    assert altered_hash != approved_hash

    with pytest.raises(SplitError, match="승인된 원본과 다릅니다"):
        split_file(altered_dir, tmp_path / "out", approved_hash, FIXED_TIME)


def test_tampered_processed_csv_is_detected_by_actual_hash(tmp_path: Path) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    path = processed / "transactions.csv"
    path.write_bytes(path.read_bytes().replace(b"2019-03-31", b"2019-04-30", 1))

    with pytest.raises(SplitError, match="실제 SHA-256"):
        split_file(processed, tmp_path / "out", source_hash, FIXED_TIME)


def test_manifest_output_hash_mismatch_is_detected(tmp_path: Path) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    manifest = json.loads((processed / "manifest.json").read_text("utf-8"))
    manifest["output_sha256"] = "b" * 64
    (processed / "manifest.json").write_text(json.dumps(manifest), "utf-8")

    with pytest.raises(SplitError, match="실제 SHA-256"):
        split_file(processed, tmp_path / "out", source_hash, FIXED_TIME)


def test_manifest_row_count_mismatch_is_refused(tmp_path: Path) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    rewrite_processed(processed, VALID_ROWS, processed_rows=len(VALID_ROWS) + 1)

    with pytest.raises(SplitError, match="processed_rows"):
        split_file(processed, tmp_path / "out", source_hash, FIXED_TIME)


def test_manifest_period_mismatch_is_refused(tmp_path: Path) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    rewrite_processed(processed, VALID_ROWS, period_start="2018-01-01", period_end="2019-05-01")

    with pytest.raises(SplitError, match="기간"):
        split_file(processed, tmp_path / "out", source_hash, FIXED_TIME)


# --- 재현성·출력 보호 ---


def test_same_input_twice_gives_identical_split(tmp_path: Path) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    first = split_file(processed, tmp_path / "run-1", source_hash, FIXED_TIME)
    second = split_file(processed, tmp_path / "run-2", source_hash, LATER_TIME)

    assert first["generated_at"] != second["generated_at"]
    assert {**first, "generated_at": None} == {**second, "generated_at": None}
    for name in ("train_rows.txt", "validation_rows.txt", "test_rows.txt"):
        assert (tmp_path / "run-1" / name).read_bytes() == (tmp_path / "run-2" / name).read_bytes()


def test_existing_output_folder_is_never_overwritten(tmp_path: Path) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    output = tmp_path / "out"
    split_file(processed, output, source_hash, FIXED_TIME)
    snapshot = {p.name: p.read_bytes() for p in output.iterdir()}

    with pytest.raises(SplitError, match="이미 있습니다"):
        split_file(processed, output, source_hash, LATER_TIME)
    assert {p.name: p.read_bytes() for p in output.iterdir()} == snapshot

    empty = tmp_path / "empty"
    empty.mkdir()
    with pytest.raises(SplitError, match="이미 있습니다"):
        split_file(processed, empty, source_hash, FIXED_TIME)
    assert list(empty.iterdir()) == []


def test_output_inside_processed_folder_is_refused(tmp_path: Path) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    before = sorted(p.name for p in processed.iterdir())
    for target in (processed, processed / "splits"):
        with pytest.raises(SplitError, match="전처리 폴더"):
            split_file(processed, target, source_hash, FIXED_TIME)
    assert sorted(p.name for p in processed.iterdir()) == before


def test_failure_while_writing_leaves_no_partial_result(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    output = tmp_path / "out"

    def broken_dump(*_args: object, **_kwargs: object) -> None:
        raise OSError("disk full (simulated)")

    monkeypatch.setattr(json, "dump", broken_dump)  # split_d1이 쓰는 같은 json 모듈
    with pytest.raises(OSError, match="simulated"):
        split_file(processed, output, source_hash, FIXED_TIME)
    assert not output.exists()  # 행 목록 파일만 남아 완료로 오인되는 일이 없다


def test_input_files_are_not_modified(tmp_path: Path) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    before = {p.name: p.read_bytes() for p in processed.iterdir()}

    split_file(processed, tmp_path / "out", source_hash, FIXED_TIME)
    assert {p.name: p.read_bytes() for p in processed.iterdir()} == before


def test_cli_exit_codes(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    processed, source_hash = fixture_processed(tmp_path)
    args = ["--processed-dir", str(processed), "--expected-source-sha256"]

    assert main([*args, "c" * 64, "--output-dir", str(tmp_path / "bad")]) == 2
    assert "승인된 원본과 다릅니다" in capsys.readouterr().err
    assert not (tmp_path / "bad").exists()

    assert main([*args, source_hash, "--output-dir", str(tmp_path / "good")]) == 0
    assert json.loads(capsys.readouterr().out)["total_split_rows"] == 9
    assert (tmp_path / "good" / "split_manifest.json").is_file()


def test_fixture_files_are_synthetic() -> None:
    """새 fixture는 가짜 상호만 쓴다(실제 데이터 복사 방지 확인용)."""
    for name in ("fake_d1_split.csv", "fake_d4_format.csv"):
        rows = list(csv.DictReader((FIXTURES / name).read_text("utf-8").splitlines()))
        assert rows and all(r["Description"].startswith("Fake ") for r in rows)
