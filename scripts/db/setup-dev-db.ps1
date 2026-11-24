# 로컬 PostgreSQL에 개발 전용 DB·계정을 만든다.
# - 관리자(postgres) 비밀번호는 psql이 직접 묻는다. 스크립트에 저장하지 않는다.
# - 개발 계정 비밀번호와 JWT 비밀키는 무작위로 만들어 저장소 루트의 .env(git 제외)에만 기록한다. 화면에 출력하지 않는다.
# - .env에 이미 있는 값은 그대로 둔다. 기존 DB(scargo 등)·계정·데이터·권한은 바꾸지 않는다.
# 실행 (저장소 루트에서): powershell -ExecutionPolicy Bypass -File .\scripts\db\setup-dev-db.ps1
param(
    [string]$DbHost = 'localhost',
    [int]$Port = 5432,
    [string]$DbName = 'soloproject',
    [string]$Role = 'soloproject_app',
    [string]$AdminUser = 'postgres',
    [string]$Psql = 'C:\Program Files\PostgreSQL\16\bin\psql.exe',
    [switch]$ResetPassword
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$envFile = Join-Path $root '.env'

foreach ($name in @($DbName, $Role)) {
    if ($name -notmatch '^[a-z][a-z0-9_]*$') { throw "이름은 소문자·숫자·밑줄만 쓸 수 있습니다: $name" }
    if ($name -like '*_test') { throw "개발용 이름은 '_test'로 끝날 수 없습니다(테스트 전용 이름과 구분): $name" }
}
if ($Role -eq $AdminUser) { throw '개발 계정은 관리자 계정과 달라야 합니다.' }
if (-not (Test-Path $Psql)) { throw "psql을 찾을 수 없습니다: $Psql (-Psql 경로 지정)" }

function New-Secret([int]$bytes) {
    $b = New-Object byte[] $bytes
    [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b)
    return [Convert]::ToBase64String($b).Replace('+', 'A').Replace('/', 'B').TrimEnd('=')
}

# 기존 .env 값 보존 (줄 순서 유지)
$lines = New-Object System.Collections.Generic.List[string]
$values = @{}
if (Test-Path $envFile) {
    foreach ($line in [System.IO.File]::ReadAllLines($envFile)) {
        $lines.Add($line)
        if ($line -match '^\s*([A-Z0-9_]+)\s*=\s*(.*)$') { $values[$Matches[1]] = $Matches[2].Trim() }
    }
}
$defaults = [ordered]@{
    DB_URL                   = "jdbc:postgresql://${DbHost}:${Port}/${DbName}"
    DB_USERNAME              = $Role
    DB_PASSWORD              = (New-Secret 24)
    APP_JWT_SECRET           = (New-Secret 48)
    APP_CORS_ALLOWED_ORIGINS = 'http://localhost:5173'
    ANALYTICS_BASE_URL       = 'http://localhost:8000'
    ANALYTICS_INTERNAL_TOKEN = (New-Secret 24)
}
if ($lines.Count -eq 0) { $lines.Add('# 개발용 환경 변수 (scripts/db/setup-dev-db.ps1이 생성, git 제외). 값을 출력·공유하지 마세요.') }
foreach ($k in $defaults.Keys) {
    if (-not $values.ContainsKey($k) -or [string]::IsNullOrEmpty($values[$k])) {
        $values[$k] = $defaults[$k]
        $lines.Add("$k=$($values[$k])")
    }
}
if ($values['DB_USERNAME'] -ne $Role) { throw ".env의 DB_USERNAME($($values['DB_USERNAME']))이 -Role($Role)과 다릅니다. 확인 후 다시 실행하세요." }

Write-Host "관리자 계정 '$AdminUser'로 $DbHost`:$Port 에 접속합니다. psql이 비밀번호를 물으면 입력하세요."
$env:DEV_DB_PASSWORD = $values['DB_PASSWORD']
try {
    $reset = if ($ResetPassword) { 'true' } else { 'false' }
    & $Psql -h $DbHost -p $Port -U $AdminUser -d postgres -v "db=$DbName" -v "role=$Role" -v "reset_pw=$reset" `
        -f (Join-Path $PSScriptRoot 'setup-dev-db.sql')
    if ($LASTEXITCODE -ne 0) { throw "psql 실패 (exit $LASTEXITCODE)" }
} finally {
    Remove-Item Env:DEV_DB_PASSWORD -ErrorAction SilentlyContinue
}

[System.IO.File]::WriteAllText($envFile, (($lines -join "`n") + "`n"), (New-Object System.Text.UTF8Encoding($false)))
Write-Host "완료: $envFile 에 개발용 접속 정보를 기록했습니다 (비밀 값은 출력하지 않음)."
