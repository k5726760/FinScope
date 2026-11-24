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
