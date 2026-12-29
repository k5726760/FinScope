#Requires -Version 7.0
# P8-D 보호 검사(읽기 전용). db: 5432의 DB만, app: 앱이 실제로 연결한 PostgreSQL까지. 하나라도 다르면 종료 코드 1.
param([Parameter(Mandatory)][ValidateSet('db', 'app')][string]$Stage, [switch]$AllowPending, [ValidateSet(5432, 5433)][int]$Port = 5432, [ValidateSet('before', 'd1', 'd1d2')][string]$Variant = 'before')
$ErrorActionPreference = 'Stop'; $base = 'D:\soloProject-verify\p8d-perf'; $data = "$base\pgdata"; $bad = 0
$jar = "$base\builds\$(if ($Variant -eq 'd1d2') { 'backend-d2' } else { 'backend-before' }).jar"
$pyDir = "$base\builds\$(if ($Variant -eq 'before') { 'analytics-before' } else { 'analytics-d1' })"
function Check($n, $ok, $v) { "$(if ($ok) { 'OK' } else { $script:bad++; 'NG' }) $n : $v" }
"검사 시각 $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') 단계 $Stage"
$l = @(Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue); $ids = @($l.OwningProcess | Sort-Object -Unique)
Check '포트 소유 프로세스 1개, 127.0.0.1만' ($ids.Count -eq 1 -and (($l.LocalAddress | Sort-Object -Unique) -join ',') -eq '127.0.0.1') "$($l.LocalAddress -join ',') PID $($ids -join ',')"
if ($ids.Count -ne 1) { exit 1 }
$p = Get-CimInstance Win32_Process -Filter "ProcessId=$($ids[0])"
$d = if ($p.CommandLine -match '-D"?\s+"?([^"]+?)"?(\s+"?-|\s*$)') { ($Matches[1] -replace '/', '\').TrimEnd('\') } else { '없음' }
Check '프로세스 데이터 폴더' ($d -eq $data) "$d 시작 $($p.CreationDate.ToString('HH:mm:ss'))"
$pm = @(Get-Content "$data\postmaster.pid" -TotalCount 4)
Check 'postmaster.pid' ([int]$pm[0] -eq $ids[0] -and ($pm[1] -replace '/', '\') -eq $data -and $pm[3] -eq "$port") "$($pm[0]) $($pm[3])"
$svc = Get-CimInstance Win32_Service -Filter "Name='postgresql-x64-16'"
Check '기존 서비스 상태(5432면 중지, 5433이면 별도 프로세스)' ($(if ($Port -eq 5432) { $svc.State -eq 'Stopped' } else { $svc.ProcessId -ne $ids[0] })) $svc.State
$kv = @{}; Get-Content "$base\secrets\manual.env" | ForEach-Object { $a = $_ -split '=', 2; $kv[$a[0]] = $a[1] }
$imp = 'D:/soloProject-verify/p8d-perf/import-storage'; $img = 'D:/soloProject-verify/p8d-perf/profile-images'
Check '환경 파일과 전용 저장소' ($kv.MANUAL_IMPORT_STORAGE_DIR -eq $imp -and $kv.MANUAL_PROFILE_IMAGE_STORAGE_DIR -eq $img -and -not (Get-Item $imp).LinkType -and -not (Get-Item $img).LinkType) "$base\secrets\manual.env"
$env:PGPASSFILE = "$base\secrets\pgpass.conf"; $env:PGOPTIONS = '-c default_transaction_read_only=on'
$q = "select current_setting('cluster_name'), current_setting('data_directory'), current_database(), current_user, inet_server_addr(), inet_server_port(), (select count(*) from public.users where email not like '%@p8.perf.test'), (select max(version::int) from flyway_schema_history), (select bool_or(enabled) from service_mode), (select count(*) from outbox_events where status <> 'PUBLISHED'), (select coalesce(string_agg(client_port::text, ','), '') from pg_stat_activity where datname=current_database() and pid<>pg_backend_pid() and backend_type='client backend')"
$r = "$(& 'C:\Program Files\PostgreSQL\16\bin\psql.exe' -X -w -At -h 127.0.0.1 -p $port -U soloproject_manual -d soloproject_manual -c $q)"
if ($LASTEXITCODE -ne 0) { 'NG 접속 실패'; exit 1 }
$c = $r.Split('|')
Check 'cluster_name과 서버가 답한 데이터 폴더' ($c[0] -eq 'p8d-perf' -and ($c[1] -replace '/', '\') -eq $data) "$($c[0]) $($c[1])"
Check 'DB, 계정, 주소, 포트' (($c[2..5] -join '|') -eq "soloproject_manual|soloproject_manual|127.0.0.1|$port") ($c[2..5] -join '|')
Check '합성 표식이 없는 회원 0명' ($c[6] -eq '0') $c[6]
Check '스키마 V16, 서비스 점검 OFF' ($c[7] -eq '16' -and $c[8] -eq 'f') "$($c[7]) $($c[8])"
Check "미처리 이벤트$(if ($AllowPending) { '(쓰기 단계라 개수만 기록)' } else { ' 0건' })" ($AllowPending -or $c[9] -eq '0') $c[9]
$ports = @($c[10] -split ',' | Where-Object { $_ })
if ($Stage -eq 'db') { Check '다른 접속 0개' ($ports.Count -eq 0) $ports.Count }
else {
    $w = @(Get-NetTCPConnection -State Listen -LocalPort 8080 -ErrorAction SilentlyContinue); $app = @($w.OwningProcess | Sort-Object -Unique)
    Check '앱 포트 8080 소유 1개, 127.0.0.1만' ($app.Count -eq 1 -and ($w.LocalAddress -join ',') -eq '127.0.0.1') "$($w.LocalAddress -join ',') PID $($app -join ',')"
    if ($app.Count -ne 1) { exit 1 }
    $j = Get-CimInstance Win32_Process -Filter "ProcessId=$($app[0])"; $line = $j.CommandLine
    $need = $jar, '--app.db-guard.mode=MANUAL', '--spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/soloproject_manual', '--spring.datasource.username=soloproject_manual', '--server.address=127.0.0.1', "--app.import.storage-dir=$imp", "--app.profile-image.storage-dir=$img", '--app.profile-image.cleanup.enabled=false', '--spring.flyway.clean-disabled=true'
    $miss = @($need | Where-Object { -not $line.Contains($_) })
    Check '앱 실행 인수(JAR, 보호 모드, DB, 저장소)' ($miss.Count -eq 0) "빠진 값 $($miss.Count)개, 시작 $($j.CreationDate.ToString('HH:mm:ss')), Relay $(if ($line.Contains('--app.outbox.relay.enabled=true')) { '켬' } else { '끔' })"
    $own = @($ports | ForEach-Object { (Get-NetTCPConnection -LocalPort ([int]$_) -RemotePort $port -State Established -ErrorAction SilentlyContinue).OwningProcess } | Sort-Object -Unique)
    Check 'p8d-perf의 DB 접속이 모두 앱 프로세스' ($ports.Count -gt 0 -and $own.Count -eq 1 -and $own[0] -eq $app[0]) "접속 $($ports.Count)개, 소유 PID $($own -join ',')"
    $other = @(Get-NetTCPConnection -OwningProcess $app[0] -State Established -ErrorAction SilentlyContinue | Where-Object { $_.RemotePort -in 5432, 5433 -and $_.RemotePort -ne $port })
    Check '앱의 다른 DB 접속 0개' ($other.Count -eq 0) $other.Count
    $y = @(Get-NetTCPConnection -State Listen -LocalPort 8000 -ErrorAction SilentlyContinue)
    $yc = if ($y) { (Get-CimInstance Win32_Process -Filter "ProcessId=$($y[0].OwningProcess)").CommandLine } else { '' }
    Check 'Python 8000 소유, 127.0.0.1만' (($y.LocalAddress -join ',') -eq '127.0.0.1' -and $yc -match 'uvicorn app\.main:app' -and $yc.Contains("--app-dir $pyDir")) "PID $($y.OwningProcess -join ',') $pyDir"
    "PIDS app=$($app[0]) python=$($y[0].OwningProcess) postmaster=$($ids[0])"
}
if ($bad) { "판정: 불일치 $bad"; exit 1 }; '판정: 성능 전용 환경이 맞습니다.'; exit 0
