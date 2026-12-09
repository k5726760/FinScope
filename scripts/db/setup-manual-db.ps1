# 로컬 PostgreSQL에 수동 Swagger 검증 전용 DB·계정을 만든다 (AGENTS §9.4 수동 검증 DB 분리, 2026-12-08 준비).
# ※ 실제 실행(DB·계정·.env.manual 생성)은 별도 사용자 승인 후에만 한다.
# - 이름은 soloproject_manual / soloproject_manual(기본). '_manual'로 끝나야 하고 '_test'로 끝나면 안 된다
#   (자동 테스트 TestDatabaseGuard는 '_test'가 아닌 DB에 접속하지 않고, '_manual'이 있으면 초기화하지 않는다).
# - 관리자(postgres) 비밀번호는 psql이 직접 묻는다. 스크립트·명령줄에 쓰지 않는다.
# - 수동 계정 비밀번호는 무작위로 만들어 환경 변수(MANUAL_DB_PASSWORD, 이 프로세스 안에서만)로 psql에 넘기고,
#   성공한 뒤에만 저장소 루트 .env.manual(git 제외)에 기록한다. 화면에 출력하지 않는다.
# - 이미 .env.manual이 있으면 덮어쓰지 않고 중단한다. 이미 있는 DB·계정·데이터는 지우거나 초기화하지 않는다(DROP 없음).
# - 다른 DB(postgres, scargo, soloproject, soloproject_test)의 권한은 바꾸지 않는다. 교차 접속이 가능하면 중단하고 보고한다.
# 실행 (저장소 루트에서, 승인 후): pwsh -File .\scripts\db\setup-manual-db.ps1 -StorageDir 'D:\soloProject-manual\p6-7d-f1-f13-recheck-storage'
param(
    [string]$DbHost = 'localhost',
    [int]$Port = 5432,
    [string]$DbName = 'soloproject_manual',
    [string]$Role = 'soloproject_manual',
    [string]$AdminUser = 'postgres',
    [string]$Psql = 'C:\Program Files\PostgreSQL\16\bin\psql.exe',
    [Parameter(Mandatory = $true)][string]$StorageDir,
    [switch]$ResetPassword
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$envFile = Join-Path $root '.env.manual'

foreach ($name in @($DbName, $Role)) {
    if ($name -notmatch '^[a-z][a-z0-9_]*_manual$') { throw "이름은 소문자로 시작하고 '_manual'로 끝나야 합니다: $name" }
}
if ($DbHost -notin @('localhost', '127.0.0.1')) { throw "수동 검증 DB는 로컬 PostgreSQL만 지원합니다: $DbHost" }
if (-not (Test-Path $Psql)) { throw "psql을 찾을 수 없습니다: $Psql (-Psql 경로 지정)" }
if (Test-Path $envFile) { throw ".env.manual이 이미 있습니다. 덮어쓰지 않습니다(기존 값 확인 후 사용자 판단)." }
if (-not [System.IO.Path]::IsPathRooted($StorageDir)) { throw "StorageDir은 절대 경로여야 합니다: $StorageDir" }
$storageFull = [System.IO.Path]::GetFullPath($StorageDir).TrimEnd('\')
$protected = [System.IO.Path]::GetFullPath('D:\soloProject-manual\p6-7d-final-storage').TrimEnd('\')
if ($storageFull -ieq $protected -or $storageFull.StartsWith($protected + '\', [StringComparison]::OrdinalIgnoreCase)) {
    throw "StorageDir이 보존 대상 기존 업로드 폴더입니다. 새 폴더를 지정하세요."
}
if ($storageFull.StartsWith($root.TrimEnd('\') + '\', [StringComparison]::OrdinalIgnoreCase)) {
    throw "StorageDir은 저장소 밖 폴더여야 합니다(자동 테스트 저장 위치와 분리)."
}

$bytes = New-Object byte[] 24
[System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
$password = [Convert]::ToBase64String($bytes).Replace('+', 'A').Replace('/', 'B').TrimEnd('=')

Write-Host "관리자 계정 '$AdminUser'로 $DbHost`:$Port 에 접속합니다. psql이 비밀번호를 물으면 입력하세요."
$env:MANUAL_DB_PASSWORD = $password
$psqlFailed = $false
try {
    $reset = if ($ResetPassword) { 'true' } else { 'false' }
    & $Psql -X -h $DbHost -p $Port -U $AdminUser -d postgres -v "db=$DbName" -v "role=$Role" -v "reset_pw=$reset" `
        -f (Join-Path $PSScriptRoot 'setup-manual-db.sql')
    if ($LASTEXITCODE -ne 0) { $psqlFailed = $true }
} finally {
    Remove-Item Env:MANUAL_DB_PASSWORD -ErrorAction SilentlyContinue
}
if ($psqlFailed) {
    Write-Warning ("psql이 실패했습니다. .env.manual은 만들지 않았습니다. 위 출력에서 이미 만들어진 계정·DB(부분 생성)를 확인하고, " +
        "삭제하지 말고 보고하세요. 계정만 생겼다면 승인 후 -ResetPassword로 다시 실행할 수 있습니다.")
    exit 1
}
if (-not (Test-Path $storageFull)) { New-Item -ItemType Directory -Path $storageFull | Out-Null }

$content = @(
    '# 수동 Swagger 검증 전용 DB 접속 정보 (scripts/db/setup-manual-db.ps1이 생성, git 제외, 값 출력 금지)'
    "MANUAL_DB_URL=jdbc:postgresql://${DbHost}:${Port}/${DbName}"
    "MANUAL_DB_USERNAME=$Role"
    "MANUAL_DB_PASSWORD=$password"
    "MANUAL_IMPORT_STORAGE_DIR=$($storageFull.Replace('\', '/'))"
) -join "`n"
[System.IO.File]::WriteAllText($envFile, $content + "`n", (New-Object System.Text.UTF8Encoding($false)))
Write-Host "완료: .env.manual에 접속 정보를 기록했습니다(비밀번호는 출력하지 않음). 다음: .\gradlew.bat checkManualEnv (backend)"
