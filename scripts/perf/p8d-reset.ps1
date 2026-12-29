#Requires -Version 7.0
# p8d-perf를 공통 시작 상태로 만든다. -Save: 지금 pgdata를 원본으로 보관. -Keep 이름: 쓴 pgdata를 그 이름으로 남기고 원본을 다시 복사한다. 아무것도 지우지 않는다.
param([switch]$Save, [string]$Keep)
$ErrorActionPreference = 'Stop'; $base = 'D:\soloProject-verify\p8d-perf'; $data = "$base\pgdata"; $tpl = "$base\pgdata-start"
if (Test-Path "$data\postmaster.pid") { throw 'DB가 켜져 있습니다.' }
function Copy-Tree($a, $b) { if (Test-Path $b) { throw "이미 있습니다: $b" }; robocopy $a $b /E /COPY:DAT /DCOPY:DAT /NFL /NDL /NJH /NJS /NP | Out-Null; if ($LASTEXITCODE -ge 8) { throw "복사 실패 $LASTEXITCODE" }
    $m = { param($d) $f = Get-ChildItem $d -Recurse -File; "$($f.Count) $(($f | Measure-Object Length -Sum).Sum)" }; $x = & $m $a; $y = & $m $b; if ($x -ne $y) { throw "파일 수나 크기가 다릅니다: $x / $y" }; "복사 완료: 파일 수와 크기 $x" }
if ($Save) { Copy-Tree $data $tpl }
else { if (-not $Keep) { throw '-Keep 이름이 필요합니다.' }; if (Test-Path "$base\pgdata-$Keep") { throw '같은 이름이 이미 있습니다.' }; Rename-Item $data "pgdata-$Keep"; Copy-Tree $tpl $data }
exit 0
