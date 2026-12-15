#Requires -Version 7.3
# 검증 스크립트 (AGENTS §9.4). 하나라도 실패하면 즉시 종료한다.
# 실행: 저장소 루트에서 `pwsh -File .\scripts\verify.ps1`
#       오프라인(X13-B, 2026-12-14 승인): `pwsh -File .\scripts\verify.ps1 -Offline`
#       → Gradle에 --offline, npm은 캐시 검사 후 `npm ci --offline --no-audit --no-fund`(실패하면 기존 node_modules 복구). 다른 단계는 같다.
[CmdletBinding(PositionalBinding = $false)]
param([switch]$Offline)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
Set-Location (Split-Path -Parent $PSScriptRoot)
if ($Offline) { Write-Host 'verify: mode=offline (gradle --offline, npm ci --offline --no-audit --no-fund)' } else { Write-Host 'verify: mode=default' }

# 0. 테스트 전용 DB 접속 정보 확인 (로컬 PostgreSQL, scripts\db\setup-test-db.ps1로 준비)
if (-not ($env:TEST_DB_URL -or (Test-Path .\.env.test))) {
    throw '테스트 전용 DB 접속 정보가 없습니다. scripts\db\setup-test-db.ps1을 먼저 실행하세요.'
}

# 1. Backend: 컴파일, 단위·통합 테스트(테스트 전용 DB, Flyway 마이그레이션 검증 포함), 정적 분석
$gradleArgs = @('clean', 'build'); if ($Offline) { $gradleArgs += '--offline' }
Write-Host "verify: gradlew.bat $($gradleArgs -join ' ')"
Push-Location backend; try { .\gradlew.bat @gradleArgs } finally { Pop-Location }

# 2. Analytics: lint, 타입 검사, 테스트 (analytics\.venv가 있으면 그 Python을 쓴다)
Push-Location analytics
try {
    $py = if (Test-Path .\.venv\Scripts\python.exe) { '.\.venv\Scripts\python.exe' } else { 'python' }
    & $py -m ruff check .
    & $py -m mypy .
    & $py -m pytest -q
} finally { Pop-Location }

# 3. Frontend (Vue): 의존성 설치, lint, 타입 검사, 단위 테스트, 빌드
#    오프라인: 필수 패키지가 npm 캐시에 없으면 node_modules를 건드리기 전에 실패한다(외부 다운로드로 바꾸지 않음)
Push-Location frontend
try {
    if ($Offline) { node ..\scripts\check-npm-offline-cache.mjs --install } else { npm ci }
    npm run lint; npm run type-check; npm run test:unit -- --run; npm run build
} finally { Pop-Location }

# 4. 비밀 정보 커밋 검사 (git grep은 찾은 게 없으면 종료 코드 1을 내므로, 이 단계만 자동 중단을 끈다)
#    --untracked: 아직 add하지 않은 파일도 검사한다(.gitignore 대상은 제외)
$PSNativeCommandUseErrorActionPreference = $false
$hits = git grep --untracked -nE '(jwt[._-]?secret|password)\s*[:=]\s*["''][^"''$]+' -- ':!*.example' ':!*.md'
$code = $LASTEXITCODE
$PSNativeCommandUseErrorActionPreference = $true
if ($code -eq 0) { $hits; throw '하드코딩된 비밀 정보가 있습니다.' }
elseif ($code -ne 1) { throw "git grep 실패 (exit $code)" }

Write-Host 'verify: OK'
