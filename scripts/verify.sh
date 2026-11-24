#!/usr/bin/env bash
# 검증 스크립트 (AGENTS §9.4) — verify.ps1과 같은 내용의 Bash 버전
set -euo pipefail
cd "$(dirname "$0")/.."

# 0. 테스트 전용 DB 접속 정보 확인 (로컬 PostgreSQL, scripts/db/setup-test-db.ps1로 준비)
if [ -z "${TEST_DB_URL:-}" ] && [ ! -f .env.test ]; then
  echo "테스트 전용 DB 접속 정보가 없습니다. scripts/db/setup-test-db.ps1을 먼저 실행하세요." >&2
  exit 1
fi

# 1. Backend: 컴파일, 단위·통합 테스트(테스트 전용 DB, Flyway 마이그레이션 검증 포함), 정적 분석
(cd backend && ./gradlew clean build)

# 2. Analytics: lint, 타입 검사, 테스트 (venv가 있으면 그 Python을 쓴다)
(
  cd analytics
  if [ -x .venv/bin/python ]; then PY=.venv/bin/python
  elif [ -x .venv/Scripts/python.exe ]; then PY=.venv/Scripts/python.exe
  else PY=python3; fi
  "$PY" -m ruff check . && "$PY" -m mypy . && "$PY" -m pytest -q
)

# 3. Frontend (Vue): 의존성 설치, lint, 타입 검사, 단위 테스트, 빌드
(cd frontend && npm ci && npm run lint && npm run type-check && npm run test:unit -- --run && npm run build)

# 4. 비밀 정보 커밋 검사 (--untracked: 아직 add하지 않은 파일도 검사, .gitignore 대상 제외)
if git grep --untracked -nE '(jwt[._-]?secret|password)\s*[:=]\s*["'\''][^"'\''$]+' -- ':!*.example' ':!*.md'; then
  echo "하드코딩된 비밀 정보가 있습니다." >&2
  exit 1
fi

echo "verify: OK"
