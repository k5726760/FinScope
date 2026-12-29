#Requires -Version 7.0
# p8-perf 인스턴스만 켜고 끈다. 기존 PostgreSQL 서비스는 다루지 않는다. B 단계 포트는 5433뿐이다.
param([Parameter(Mandatory)][ValidateSet('start', 'stop')][string]$Action)
$ErrorActionPreference = 'Stop'; $base = 'D:\soloProject-verify\p8-perf'; $data = "$base\pgdata"
if ($Action -eq 'start') {
    if (Get-NetTCPConnection -State Listen -LocalPort 5433 -ErrorAction SilentlyContinue) { throw '5433을 이미 쓰고 있습니다. 켜지 않습니다.' }
    if ((Get-Item $base).LinkType -or (Get-Item $data).LinkType) { throw '폴더가 링크입니다.' }
    $conf = Get-Content "$data\postgresql.conf" | Where-Object { $_ -match '^(cluster_name|port|listen_addresses)\s*=' }
    if (($conf -join ';') -ne "listen_addresses = '127.0.0.1';port = 5433;cluster_name = 'p8-perf'") { throw '기동 전 설정이 기대값과 다릅니다.' }
    'OK 기동 전: 폴더, 설정 3개, 5433 비어 있음'
    $a = 'start', '-w', '-t', '60', '-D', $data, '-l', "$base\logs\postgres.log"
} else { $a = 'stop', '-m', 'fast', '-w', '-t', '60', '-D', $data }
$p = Start-Process 'C:\Program Files\PostgreSQL\16\bin\pg_ctl.exe' -ArgumentList $a -WindowStyle Hidden -PassThru; $null = $p.Handle
if (-not $p.WaitForExit(70000)) { throw '시간 초과' }
"$Action 종료 코드=$($p.ExitCode)"; exit $p.ExitCode
