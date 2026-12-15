#!/usr/bin/env bash
# 검증 스크립트 (AGENTS §9.4) — verify.ps1과 같은 내용의 Bash 버전
# 오프라인(X13-B, 2026-12-14 승인): ./scripts/verify.sh --offline
#   → Gradle에 --offline, npm은 캐시 검사 후 `npm ci --offline --no-audit --no-fund`(실패하면 기존 node_modules 복구). 다른 단계는 같다.
set -euo pipefail
OFFLINE=0
for arg in "$@"; do
  case "$arg" in
    --offline) OFFLINE=1 ;;
    *) echo "알 수 없는 인자: $arg (사용: scripts/verify.sh [--offline])" >&2; exit 2 ;;
  esac
done
cd "$(dirname "$0")/.."
if [ "$OFFLINE" = 1 ]; then echo "verify: mode=offline (gradle --offline, npm ci --offline --no-audit --no-fund)"; else echo "verify: mode=default"; fi

# 0. 테스트 전용 DB 접속 정보 확인 (로컬 PostgreSQL, scripts/db/setup-test-db.ps1로 준비)
if [ -z "${TEST_DB_URL:-}" ] && [ ! -f .env.test ]; then
  echo "테스트 전용 DB 접속 정보가 없습니다. scripts/db/setup-test-db.ps1을 먼저 실행하세요." >&2
  exit 1
fi

# 1. Backend: 컴파일, 단위·통합 테스트(테스트 전용 DB, Flyway 마이그레이션 검증 포함), 정적 분석
GRADLE_ARGS=(clean build)
if [ "$OFFLINE" = 1 ]; then GRADLE_ARGS+=(--offline); fi
echo "verify: gradlew ${GRADLE_ARGS[*]}"
(cd backend && ./gradlew "${GRADLE_ARGS[@]}")

# 2. Analytics: lint, 타입 검사, 테스트 (venv가 있으면 그 Python을 쓴다)
(
  cd analytics
  if [ -x .venv/bin/python ]; then PY=.venv/bin/python
  elif [ -x .venv/Scripts/python.exe ]; then PY=.venv/Scripts/python.exe
  else PY=python3; fi
  "$PY" -m ruff check . && "$PY" -m mypy . && "$PY" -m pytest -q
)

# 3. Frontend (Vue): 의존성 설치, lint, 타입 검사, 단위 테스트, 빌드
#    오프라인: 필수 패키지가 npm 캐시에 없으면 node_modules를 건드리기 전에 실패한다(외부 다운로드로 바꾸지 않음)
if [ "$OFFLINE" = 1 ]; then NPM_INSTALL=(node ../scripts/check-npm-offline-cache.mjs --install); else NPM_INSTALL=(npm ci); fi
(cd frontend && "${NPM_INSTALL[@]}" && npm run lint && npm run type-check && npm run test:unit -- --run && npm run build)

# 4. 비밀 정보 커밋 검사 (--untracked: 아직 add하지 않은 파일도 검사, .gitignore 대상 제외)
if git grep --untracked -nE '(jwt[._-]?secret|password)\s*[:=]\s*["'\''][^"'\''$]+' -- ':!*.example' ':!*.md'; then
  echo "하드코딩된 비밀 정보가 있습니다." >&2
  exit 1
fi

echo "verify: OK"
