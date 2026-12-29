#Requires -Version 7.0
# p8-perf 보호 검사(읽기 전용). 하나라도 다르면 종료 코드 1. 시스템 식별자는 참고로만 표시한다.
$ErrorActionPreference = 'Stop'; $base = 'D:\soloProject-verify\p8-perf'; $data = "$base\pgdata"; $port = 5433; $bad = 0
function Check($n, $ok, $v) { "$(if ($ok) { 'OK' } else { $script:bad++; 'NG' }) $n : $v" }
"검사 시각 $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')"
$l = @(Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue); $ids = @($l.OwningProcess | Sort-Object -Unique)
Check '포트 소유 프로세스 1개, 127.0.0.1만' ($ids.Count -eq 1 -and (($l.LocalAddress | Sort-Object -Unique) -join ',') -eq '127.0.0.1') "$($l.LocalAddress -join ',') PID $($ids -join ',')"
if ($ids.Count -ne 1) { exit 1 }
$p = Get-CimInstance Win32_Process -Filter "ProcessId=$($ids[0])"
$d = if ($p.CommandLine -match '-D"?\s+"?([^"]+?)"?(\s+"?-|\s*$)') { ($Matches[1] -replace '/', '\').TrimEnd('\') } else { '없음' }
Check '프로세스 데이터 폴더' ($d -eq $data) "$d 시작 $($p.CreationDate.ToString('HH:mm:ss'))"
$pm = @(Get-Content "$data\postmaster.pid" -TotalCount 4)
Check 'postmaster.pid' ([int]$pm[0] -eq $ids[0] -and ($pm[1] -replace '/', '\') -eq $data -and $pm[3] -eq "$port") "$($pm[0]) $($pm[3])"
$svc = Get-CimInstance Win32_Service -Filter "Name='postgresql-x64-16'"
Check '기존 서비스는 실행 중이고 다른 프로세스' ($svc.State -eq 'Running' -and $svc.ProcessId -ne $ids[0]) "$($svc.State) PID $($svc.ProcessId)"
Check '앱·분석 서버 없음(8080, 8000)' (-not (Get-NetTCPConnection -State Listen -LocalPort 8080, 8000 -ErrorAction SilentlyContinue)) '-'
$kv = @{}; Get-Content "$base\secrets\manual.env" | ForEach-Object { $a = $_ -split '=', 2; $kv[$a[0]] = $a[1] }
Check '환경 파일과 전용 저장소' ($kv.MANUAL_IMPORT_STORAGE_DIR -eq 'D:/soloProject-verify/p8-perf/import-storage' -and $kv.MANUAL_PROFILE_IMAGE_STORAGE_DIR -eq 'D:/soloProject-verify/p8-perf/profile-images') "$base\secrets\manual.env"
$env:PGPASSFILE = "$base\secrets\pgpass.conf"; $env:PGOPTIONS = '-c default_transaction_read_only=on'
$q = "select current_setting('cluster_name'), current_setting('data_directory'), current_database(), current_user, inet_server_addr(), inet_server_port(), (select count(*) from public.users where email not like '%@p8.perf.test'), (select max(version::int) from flyway_schema_history), (select bool_or(enabled) from service_mode), (select count(*) from pg_stat_activity where datname=current_database() and pid<>pg_backend_pid()), (select system_identifier from pg_control_system())"
$r = "$(& 'C:\Program Files\PostgreSQL\16\bin\psql.exe' -X -w -At -h 127.0.0.1 -p $port -U soloproject_manual -d soloproject_manual -c $q)"
if ($LASTEXITCODE -ne 0) { 'NG 접속 실패'; exit 1 }
$c = $r.Split('|')
Check 'cluster_name과 서버가 답한 데이터 폴더' ($c[0] -eq 'p8-perf' -and ($c[1] -replace '/', '\') -eq $data) "$($c[0]) $($c[1])"
Check 'DB, 계정, 주소, 포트' (($c[2..5] -join '|') -eq "soloproject_manual|soloproject_manual|127.0.0.1|$port") ($c[2..5] -join '|')
Check '합성 표식이 없는 회원 0명' ($c[6] -eq '0') $c[6]
Check '스키마 V16, 서비스 점검 OFF' ($c[7] -eq '16' -and $c[8] -eq 'f') "$($c[7]) $($c[8])"
Check '다른 접속 0개' ($c[9] -eq '0') $c[9]
"참고 시스템 식별자 $($c[10])"
if ($bad) { "판정: 불일치 $bad"; exit 1 }; '판정: 성능 전용 인스턴스가 맞습니다.'; exit 0
