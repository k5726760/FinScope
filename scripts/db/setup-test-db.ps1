# 로컬 PostgreSQL에 통합 테스트 전용 DB·계정을 만든다 (AGENTS §9.4).
# - 관리자(postgres) 비밀번호는 psql이 직접 묻는다. 스크립트에 저장하지 않는다.
# - 테스트 계정 비밀번호는 무작위로 만들어 저장소 루트의 .env.test(git 제외)에만 기록한다. 화면에 출력하지 않는다.
# - 이미 있는 DB·계정·데이터는 지우거나 초기화하지 않는다.
# 실행 (저장소 루트에서): powershell -ExecutionPolicy Bypass -File .\scripts\db\setup-test-db.ps1
param(
    [string]$DbHost = 'localhost',
    [int]$Port = 5432,
    [string]$DbName = 'soloproject_test',
    [string]$Role = 'soloproject_test',
    [string]$AdminUser = 'postgres',
    [string]$Psql = 'C:\Program Files\PostgreSQL\16\bin\psql.exe',
    [switch]$ResetPassword
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$envFile = Join-Path $root '.env.test'

foreach ($name in @($DbName, $Role)) {
    if ($name -notmatch '^[a-z][a-z0-9_]*_test$') { throw "이름은 소문자로 시작하고 '_test'로 끝나야 합니다: $name" }
}
if (-not (Test-Path $Psql)) { throw "psql을 찾을 수 없습니다: $Psql (-Psql 경로 지정)" }

# 기존 .env.test가 있으면 그 비밀번호를 다시 쓴다
$values = [ordered]@{}
if (Test-Path $envFile) {
    foreach ($line in Get-Content $envFile -Encoding UTF8) {
        if ($line -match '^\s*([A-Z_]+)\s*=\s*(.*)$') { $values[$Matches[1]] = $Matches[2].Trim() }
    }
}
$password = $values['TEST_DB_PASSWORD']
$newFile = [string]::IsNullOrEmpty($password)
if ($newFile) {
    $bytes = New-Object byte[] 24
    [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
    $password = [Convert]::ToBase64String($bytes).Replace('+', 'A').Replace('/', 'B').TrimEnd('=')
}

Write-Host "관리자 계정 '$AdminUser'로 $DbHost`:$Port 에 접속합니다. psql이 비밀번호를 물으면 입력하세요."
$env:TEST_DB_PASSWORD = $password
try {
    # 이미 있는 계정의 비밀번호는 -ResetPassword를 줬을 때만 바꾼다 (기존 설정 임의 변경 금지)
    $reset = if ($ResetPassword) { 'true' } else { 'false' }
    & $Psql -h $DbHost -p $Port -U $AdminUser -d postgres -v "db=$DbName" -v "role=$Role" -v "reset_pw=$reset" `
        -f (Join-Path $PSScriptRoot 'setup-test-db.sql')
    if ($LASTEXITCODE -ne 0) { throw "psql 실패 (exit $LASTEXITCODE)" }
} finally {
    Remove-Item Env:TEST_DB_PASSWORD -ErrorAction SilentlyContinue
}

$content = @(
    '# 통합 테스트 전용 DB 접속 정보 (scripts/db/setup-test-db.ps1이 생성, git 제외)'
    "TEST_DB_URL=jdbc:postgresql://${DbHost}:${Port}/${DbName}"
    "TEST_DB_USERNAME=$Role"
    "TEST_DB_PASSWORD=$password"
) -join "`n"
[System.IO.File]::WriteAllText($envFile, $content + "`n", (New-Object System.Text.UTF8Encoding($false)))
Write-Host "완료: $envFile 에 접속 정보를 기록했습니다 (비밀번호는 출력하지 않음)."
