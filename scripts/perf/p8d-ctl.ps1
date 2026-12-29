#Requires -Version 7.0
# P8-D용: p8d-perf를 5432로 켜고 끈다. 기존 PostgreSQL 서비스는 사용자가 직접 중지한 뒤에만 켠다.
# postgresql.conf는 바꾸지 않고 기동 인수로만 포트를 준다(인수 없이 켜면 계속 5433).
param([Parameter(Mandatory)][ValidateSet('start', 'stop')][string]$Action, [ValidateSet(5432, 5433)][int]$Port = 5432)
$ErrorActionPreference = 'Stop'; $base = 'D:\soloProject-verify\p8d-perf'; $data = "$base\pgdata"
if ($Action -eq 'start') {
    $svc = Get-Service 'postgresql-x64-16'
    if ($Port -eq 5432 -and $svc.Status -ne 'Stopped') { throw "기존 서비스가 $($svc.Status) 상태입니다. 켜지 않습니다." }
    if (Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue) { throw "$Port 포트를 이미 쓰고 있습니다. 켜지 않습니다." }
    if ((Get-Item $base).LinkType -or (Get-Item $data).LinkType) { throw '폴더가 링크입니다.' }
    $conf = Get-Content "$data\postgresql.conf" | Where-Object { $_ -match '^(cluster_name|port|listen_addresses)\s*=' }
    if (($conf -join ';') -ne "listen_addresses = '127.0.0.1';port = 5433;cluster_name = 'p8d-perf'") { throw '기동 전 설정이 기대값과 다릅니다.' }
    "OK 기동 전: 기존 서비스 $($svc.Status), $Port 비어 있음, 폴더와 설정 3개"
    $a = 'start', '-w', '-t', '60', '-D', $data, '-l', "$base\logs\postgres.log", '-o', "`"-p $Port`""
} else { $a = 'stop', '-m', 'fast', '-w', '-t', '60', '-D', $data }
$p = Start-Process 'C:\Program Files\PostgreSQL\16\bin\pg_ctl.exe' -ArgumentList $a -WindowStyle Hidden -PassThru; $null = $p.Handle
if (-not $p.WaitForExit(70000)) { throw '시간 초과' }
"$Action 종료 코드=$($p.ExitCode)"; exit $p.ExitCode
