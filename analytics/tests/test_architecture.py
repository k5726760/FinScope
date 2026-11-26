"""구조 규칙 검사: Analytics는 DB에 접속하지 않는다 (AGENTS §1.2, DATASET §7)."""

import ast
from pathlib import Path

APP_DIR = Path(__file__).resolve().parent.parent / "app"
FORBIDDEN_MODULES = {"sqlalchemy", "psycopg", "psycopg2", "asyncpg", "sqlite3", "pymysql"}


def _imported_roots(source: str) -> set[str]:
    roots: set[str] = set()
    for node in ast.walk(ast.parse(source)):
        if isinstance(node, ast.Import):
            roots.update(alias.name.split(".")[0] for alias in node.names)
        elif isinstance(node, ast.ImportFrom) and node.module:
            roots.add(node.module.split(".")[0])
    return roots


def test_app_does_not_import_database_drivers() -> None:
    offenders = {
        str(path.relative_to(APP_DIR)): sorted(
            _imported_roots(path.read_text("utf-8")) & FORBIDDEN_MODULES
        )
        for path in APP_DIR.rglob("*.py")
    }
    assert {k: v for k, v in offenders.items() if v} == {}


TRAINING_DIR = APP_DIR.parent / "training"
# 머신러닝·외부 AI 라이브러리는 쓰지 않는다 (DATASET §3, 2026-11-24 결정)
FORBIDDEN_ML_MODULES = {"sklearn", "torch", "tensorflow", "keras", "xgboost", "openai", "anthropic"}


def test_training_does_not_import_database_drivers() -> None:
    offenders = {
        str(path.relative_to(TRAINING_DIR)): sorted(
            _imported_roots(path.read_text("utf-8")) & FORBIDDEN_MODULES
        )
        for path in TRAINING_DIR.rglob("*.py")
    }
    assert {k: v for k, v in offenders.items() if v} == {}


def test_no_machine_learning_or_ai_libraries() -> None:
    offenders = {
        str(path): sorted(_imported_roots(path.read_text("utf-8")) & FORBIDDEN_ML_MODULES)
        for base in (APP_DIR, TRAINING_DIR)
        for path in base.rglob("*.py")
    }
    assert {k: v for k, v in offenders.items() if v} == {}


def test_domain_does_not_depend_on_web_framework() -> None:
    # 분석 로직은 FastAPI·Pydantic 없이 테스트할 수 있어야 한다 (AGENTS §1.2)
    domain_dir = APP_DIR / "domain"
    offenders = {
        path.name: sorted(
            _imported_roots(path.read_text("utf-8")) & {"fastapi", "starlette", "pydantic"}
        )
        for path in domain_dir.rglob("*.py")
    }
    offenders.update(
        {
            path.name: ["app.errors"]
            for path in domain_dir.rglob("*.py")
            if "app.errors" in path.read_text("utf-8")
        }
    )
    assert {k: v for k, v in offenders.items() if v} == {}
