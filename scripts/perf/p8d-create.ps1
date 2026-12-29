#Requires -Version 7.0
# P8-D 성능 비교 전용 PostgreSQL 인스턴스를 비어 있는 상태로 만든다. 기존 서비스·DB·복사본은 읽지도 바꾸지도 않는다.
# 비밀값은 여기서 무작위로 만들어 secrets 폴더에만 저장하고 화면에 출력하지 않는다. 폴더가 이미 있으면 중단한다.
$ErrorActionPreference = 'Stop'
$bin = 'C:\Program Files\PostgreSQL\16\bin'; $base = 'D:\soloProject-verify\p8d-perf'
if (Test-Path $base) { throw "이미 있습니다: $base. 중단합니다." }
foreach ($d in 'secrets', 'logs', 'results', 'import-storage', 'profile-images', 'backups') { New-Item -ItemType Directory "$base\$d" | Out-Null }
function New-Secret { [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(24)) }
$admin = New-Secret; $app = New-Secret
[IO.File]::WriteAllText("$base\secrets\admin.pw", $admin)
[IO.File]::WriteAllText("$base\secrets\manual.env", (@(
    'MANUAL_DB_URL=jdbc:postgresql://127.0.0.1:5432/soloproject_manual', 'MANUAL_DB_USERNAME=soloproject_manual', "MANUAL_DB_PASSWORD=$app",
    'MANUAL_IMPORT_STORAGE_DIR=D:/soloProject-verify/p8d-perf/import-storage',
    'MANUAL_PROFILE_IMAGE_STORAGE_DIR=D:/soloProject-verify/p8d-perf/profile-images') -join "`n") + "`n")
[IO.File]::WriteAllText("$base\secrets\pgpass.conf", "127.0.0.1:*:*:p8_admin:$admin`n127.0.0.1:*:*:soloproject_manual:$app`n")
& "$bin\initdb.exe" -D "$base\pgdata" -U p8_admin -A scram-sha-256 "--pwfile=$base\secrets\admin.pw" -E UTF8 --locale=Korean_Korea.949 | Out-File "$base\logs\initdb.log" -Encoding utf8
if ($LASTEXITCODE -ne 0) { throw "initdb 실패($LASTEXITCODE)" }
# 측정에 영향을 주는 메모리·플래너 값은 기본값 그대로 두고, 식별·바인딩·계측만 더한다.
Add-Content "$base\pgdata\postgresql.conf" @"

# --- P8 ---
listen_addresses = '127.0.0.1'
port = 5433
cluster_name = 'p8d-perf'
shared_preload_libraries = 'pg_stat_statements'
"@
'생성 완료(비밀값은 표시하지 않음)'
