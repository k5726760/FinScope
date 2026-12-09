"""D1 정식 전처리 결과의 고정 시간순 분할 (DATASET §5.1, PLAN P34-2).

목적: 데이터 관리 계약과 시간순 분할·데이터 누출 방지 검증. 머신러닝 모델을 학습하지 않는다
(DATASET §3). 기존 rolling-origin 평가(`eval_baseline.py`)와 별개이며 그 계산을 바꾸지 않는다.
표준 라이브러리와 `training.preprocess_d1`의 상수만 쓴다.

분할 구간 (반열림 `[시작, 끝)`, 경계일이 겹치거나 빠지지 않는다)
- train      [2018-01-01, 2019-01-01)
- validation [2019-01-01, 2019-04-01)
- test       [2019-04-01, 2019-10-01)
"train"은 데이터 관리 이름일 뿐 모델 학습을 뜻하지 않는다.

입력 계약 (모두 실패 시 아무 파일도 쓰지 않는다)
- 전처리 폴더 하나(`transactions.csv` + `manifest.json`). 여러 데이터셋을 합치는 기능은 없다.
- manifest 필수 필드와 지원 버전(`d1-preprocess-v1`), `output_file`은 정확히 `transactions.csv`.
- `source_sha256`이 호출자가 넘긴 승인 원본 해시와 같아야 한다(D4 등 다른 원본 차단).
- 정규화 CSV의 **실제** SHA-256이 manifest `output_sha256`과 같아야 한다(manifest 값만 믿지 않음).
- 헤더가 전처리 열 목록과 정확히 같고, `row_number`는 양의 정수·중복 없음, 날짜는 `YYYY-MM-DD`.
- 실제 행 수 = manifest `processed_rows`, 실제 최소·최대 날짜 = manifest 기간.
- 모든 행이 분할 범위 안이어야 한다. 범위 밖 행은 조용히 빼지 않고 실패한다.
- 빈 분할 구간은 실패다(평가 구간이 비면 분할 계약을 쓸 수 없다). 입력 행 0건도 실패다.
- 실제 D1의 행 수(806)는 이 도구에 넣지 않는다. 실제 실행 결과에서 따로 확인한다.

출력 계약 (`--output-dir`, 아직 없는 새 폴더만)
- `train_rows.txt`·`validation_rows.txt`·`test_rows.txt`: 오름차순 `row_number` 한 줄에 하나(LF).
  거래 설명·금액 등 원본 내용은 복제하지 않는다.
- `split_manifest.json`: 마지막에 쓴다. **이 파일이 있어야 완료된 분할이다.** 쓰는 도중 실패하면
  이번 실행이 만든 파일과 폴더를 지운다. 사용하는 쪽은 manifest의 파일별 SHA-256을 확인한다.
- 같은 입력·같은 설정으로 다시 실행하면 `generated_at`만 다르고 나머지는 바이트 단위로 같다.

실행 예 (analytics 폴더, 승인된 실행에서만):
    .venv\\Scripts\\python.exe -m training.split_d1 `
        --processed-dir data\\processed\\d1\\run-1 `
        --output-dir data\\processed\\d1\\splits\\run-1 `
        --expected-source-sha256 <DATASET 기록 D1 SHA-256>
"""

import argparse
import csv
import hashlib
import io
import json
import re
import sys
from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from datetime import UTC, date, datetime
from pathlib import Path

from training.preprocess_d1 import (
    MANIFEST_FILE,
    PREPROCESS_VERSION,
    PROCESSED_COLUMNS,
    PROCESSED_FILE,
    PreprocessError,
    normalize_sha256,
)

SPLIT_VERSION = "d1-split-v1"
SPLIT_MANIFEST_FILE = "split_manifest.json"
SUPPORTED_PREPROCESS_VERSIONS = frozenset({PREPROCESS_VERSION})
REQUIRED_MANIFEST_FIELDS = (
    "preprocess_version",
    "source_sha256",
    "output_file",
    "output_sha256",
    "processed_rows",
    "period_start",
    "period_end",
)

_ROW_NUMBER = re.compile(r"^[1-9][0-9]*$")
_ISO_DATE = re.compile(r"^\d{4}-\d{2}-\d{2}$")


class SplitError(ValueError):
    """분할 입력·계약 위반. 이 오류가 나면 결과 파일을 남기지 않는다."""


@dataclass(frozen=True)
class SplitWindow:
    name: str
    start: date  # 포함
    end: date  # 제외

    def contains(self, day: date) -> bool:
        return self.start <= day < self.end


SPLITS: tuple[SplitWindow, ...] = (
    SplitWindow("train", date(2018, 1, 1), date(2019, 1, 1)),
    SplitWindow("validation", date(2019, 1, 1), date(2019, 4, 1)),
    SplitWindow("test", date(2019, 4, 1), date(2019, 10, 1)),
)


@dataclass(frozen=True)
class InputRow:
    row_number: int
    transacted_on: date


def _sha256(content: bytes) -> str:
    return hashlib.sha256(content).hexdigest()


def _checked_hash(value: object, field: str) -> str:
    if not isinstance(value, str):
        raise SplitError(f"manifest `{field}`가 문자열이 아닙니다.")
    try:
        return normalize_sha256(value)
    except PreprocessError as exc:
        raise SplitError(f"manifest `{field}` 형식이 SHA-256이 아닙니다.") from exc


def _parse_iso_date(value: str, what: str) -> date:
    if not _ISO_DATE.fullmatch(value):
        raise SplitError(f"{what} 날짜 형식이 YYYY-MM-DD가 아닙니다.")
    try:
        return date.fromisoformat(value)
    except ValueError as exc:
        raise SplitError(f"{what} 날짜가 존재하지 않는 날짜입니다.") from exc


def load_manifest(processed_dir: Path, expected_source_sha256: str) -> dict[str, object]:
    """전처리 manifest를 읽고 필수 필드·버전·원본 해시를 확인한다."""
    try:
        expected = normalize_sha256(expected_source_sha256)
    except PreprocessError as exc:
        raise SplitError("기대 원본 SHA-256 형식이 아닙니다(16진수 64자).") from exc
    path = processed_dir / MANIFEST_FILE
    if not path.is_file():
        raise SplitError("전처리 manifest가 없습니다.")
    try:
        manifest = json.loads(path.read_text("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise SplitError("전처리 manifest를 JSON으로 읽을 수 없습니다.") from exc
    if not isinstance(manifest, dict):
        raise SplitError("전처리 manifest가 JSON 객체가 아닙니다.")
    missing = [field for field in REQUIRED_MANIFEST_FIELDS if field not in manifest]
    if missing:
        raise SplitError(f"전처리 manifest 필수 필드가 없습니다: {', '.join(missing)}")
    if manifest["preprocess_version"] not in SUPPORTED_PREPROCESS_VERSIONS:
        raise SplitError("지원하지 않는 전처리 버전입니다.")
    if manifest["output_file"] != PROCESSED_FILE:
        raise SplitError("manifest `output_file`이 전처리 결과 파일 이름과 다릅니다.")
    rows = manifest["processed_rows"]
    if not isinstance(rows, int) or isinstance(rows, bool) or rows < 0:
        raise SplitError("manifest `processed_rows`가 0 이상의 정수가 아닙니다.")
    if _checked_hash(manifest["source_sha256"], "source_sha256") != expected:
        raise SplitError(
            "원본 SHA-256이 승인된 원본과 다릅니다. 다른 데이터셋은 분할하지 않습니다."
        )
    _checked_hash(manifest["output_sha256"], "output_sha256")
    return manifest


def load_rows(processed_dir: Path, manifest: Mapping[str, object]) -> list[InputRow]:
    """정규화 CSV의 실제 해시를 manifest와 대조한 뒤 행 번호와 날짜만 읽는다."""
    path = processed_dir / PROCESSED_FILE
    if not path.is_file():
        raise SplitError("전처리 결과 CSV가 없습니다.")
    content = path.read_bytes()
    if _sha256(content) != _checked_hash(manifest["output_sha256"], "output_sha256"):
        raise SplitError("전처리 결과 CSV의 실제 SHA-256이 manifest 기록과 다릅니다(변조 의심).")
    try:
        text = content.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise SplitError("전처리 결과 CSV가 UTF-8이 아닙니다.") from exc
    reader = csv.reader(io.StringIO(text, newline=""))
    if next(reader, None) != PROCESSED_COLUMNS:
        raise SplitError("전처리 결과 CSV 헤더가 계약과 다릅니다.")
    rows: list[InputRow] = []
    seen: set[int] = set()
    for line, values in enumerate(reader, start=2):
        if len(values) != len(PROCESSED_COLUMNS):
            raise SplitError(f"{line}행의 열 수가 계약과 다릅니다.")
        raw_number, raw_date = values[0], values[1]
        if not _ROW_NUMBER.fullmatch(raw_number):
            raise SplitError(f"{line}행의 row_number가 양의 정수가 아닙니다.")
        number = int(raw_number)
        if number in seen:
            raise SplitError(f"row_number {number}이 중복됩니다.")
        seen.add(number)
        rows.append(InputRow(number, _parse_iso_date(raw_date, f"{line}행")))
    if len(rows) != manifest["processed_rows"]:
        raise SplitError("실제 행 수가 manifest `processed_rows`와 다릅니다.")
    if not rows:
        raise SplitError("분할할 행이 없습니다.")
    period = (manifest["period_start"], manifest["period_end"])
    actual = (
        min(r.transacted_on for r in rows).isoformat(),
        max(r.transacted_on for r in rows).isoformat(),
    )
    if period != actual:
        raise SplitError("실제 기간이 manifest `period_start`·`period_end`와 다릅니다.")
    return rows


def assign_splits(rows: Sequence[InputRow]) -> dict[str, list[InputRow]]:
    """각 행을 정확히 한 구간에 넣는다. 범위 밖 행이나 빈 구간이 있으면 실패한다."""
    result: dict[str, list[InputRow]] = {window.name: [] for window in SPLITS}
    for row in rows:
        matches = [window.name for window in SPLITS if window.contains(row.transacted_on)]
        if len(matches) != 1:
            raise SplitError(
                f"row_number {row.row_number}의 날짜가 분할 범위 밖입니다"
                f"({SPLITS[0].start.isoformat()} 이상 {SPLITS[-1].end.isoformat()} 미만)."
            )
        result[matches[0]].append(row)
    for name, members in result.items():
        members.sort(key=lambda r: r.row_number)
        if not members:
            raise SplitError(f"`{name}` 구간이 비어 있습니다. 빈 분할은 허용하지 않습니다.")
    verify_partition(rows, result)
    return result


def verify_partition(rows: Sequence[InputRow], splits: Mapping[str, Sequence[InputRow]]) -> None:
    """누출 방지 불변 조건을 구성 방식과 별도로 다시 확인한다."""
    sets = {name: {r.row_number for r in members} for name, members in splits.items()}
    names = list(sets)
    for i, first in enumerate(names):
        for second in names[i + 1 :]:
            if sets[first] & sets[second]:
                raise SplitError(f"`{first}`와 `{second}` 구간에 같은 행이 있습니다.")
    if set().union(*sets.values()) != {r.row_number for r in rows}:
        raise SplitError("분할 합집합이 전체 입력과 다릅니다.")
    if sum(len(members) for members in splits.values()) != len(rows):
        raise SplitError("분할 건수 합이 전체 입력 건수와 다릅니다.")
    ordered = [splits[window.name] for window in SPLITS]
    for earlier, later in zip(ordered, ordered[1:], strict=False):
        if max(r.transacted_on for r in earlier) >= min(r.transacted_on for r in later):
            raise SplitError("앞 구간의 날짜가 다음 구간과 겹칩니다.")


def _render_rows(members: Sequence[InputRow]) -> bytes:
    return "".join(f"{r.row_number}\n" for r in members).encode("ascii")


def build_split(
    processed_dir: Path, expected_source_sha256: str, generated_at: datetime
) -> tuple[dict[str, bytes], dict[str, object]]:
    """검증과 분할을 메모리에서 끝낸다. (파일 이름 → 내용, split manifest)."""
    manifest = load_manifest(processed_dir, expected_source_sha256)
    rows = load_rows(processed_dir, manifest)
    splits = assign_splits(rows)
    files: dict[str, bytes] = {}
    summary: dict[str, object] = {}
    for window in SPLITS:
        members = splits[window.name]
        name = f"{window.name}_rows.txt"
        files[name] = _render_rows(members)
        summary[window.name] = {
            "file": name,
            "sha256": _sha256(files[name]),
            "rows": len(members),
            "first_date": min(r.transacted_on for r in members).isoformat(),
            "last_date": max(r.transacted_on for r in members).isoformat(),
        }
    split_manifest: dict[str, object] = {
        "split_version": SPLIT_VERSION,
        "interval_rule": "[start, end)",
        "split_definition": [
            {"name": w.name, "start": w.start.isoformat(), "end_exclusive": w.end.isoformat()}
            for w in SPLITS
        ],
        "preprocess_version": manifest["preprocess_version"],
        "source_sha256": manifest["source_sha256"],
        "processed_file": PROCESSED_FILE,
        "processed_sha256": manifest["output_sha256"],
        "processed_rows": len(rows),
        "total_split_rows": sum(len(m) for m in splits.values()),
        "splits": summary,
        "generated_at": generated_at.isoformat(timespec="seconds"),
    }
    return files, split_manifest


def split_file(
    processed_dir: Path, output_dir: Path, expected_source_sha256: str, generated_at: datetime
) -> dict[str, object]:
    """분할 결과를 새 폴더에 쓴다. 검증 실패면 아무것도 쓰지 않는다."""
    source = processed_dir.resolve()
    target = output_dir.resolve()
    if target == source or source in target.parents:
        raise SplitError("출력 폴더는 전처리 폴더(또는 그 하위)가 아니어야 합니다.")
    if target.exists():
        raise SplitError("출력 폴더가 이미 있습니다. 덮어쓰지 않습니다.")
    files, split_manifest = build_split(source, expected_source_sha256, generated_at)
    target.parent.mkdir(parents=True, exist_ok=True)
    target.mkdir()  # 이미 있으면 실패(동시 실행 방지)
    created: list[Path] = []
    try:
        for name, content in files.items():
            path = target / name
            with path.open("xb") as out:
                created.append(path)
                out.write(content)
        path = target / SPLIT_MANIFEST_FILE
        with path.open("x", encoding="utf-8", newline="\n") as out:
            created.append(path)
            json.dump(split_manifest, out, ensure_ascii=False, indent=2)
            out.write("\n")
    except BaseException:
        for path in reversed(created):
            path.unlink(missing_ok=True)
        target.rmdir()
        raise
    return split_manifest


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="D1 전처리 결과 고정 시간순 분할 (DATASET §5.1)")
    parser.add_argument("--processed-dir", type=Path, required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument(
        "--expected-source-sha256",
        required=True,
        help="승인된 원본(D1)의 SHA-256. 전처리 manifest의 source_sha256과 같아야 한다.",
    )
    args = parser.parse_args(argv)
    try:
        result = split_file(
            args.processed_dir, args.output_dir, args.expected_source_sha256, datetime.now(UTC)
        )
    except SplitError as exc:
        print(f"split_d1: 실패: {exc}", file=sys.stderr)
        return 2
    print(
        json.dumps(
            {k: result[k] for k in ("total_split_rows", "processed_sha256")}, ensure_ascii=False
        )
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
