"""results/T1~T4.json을 규모별 비교표(results/summary.md)로 만든다."""
import json, pathlib
E = pathlib.Path(__file__).resolve().parents[2] / "test-evidence/p8b-20261228/results"
o = ["| 단계 | SQL | 회원 | 계획 | 중앙값 ms | 최소 | 최대 | 표준편차 | 계획 시간 | 예상 행 | 실제 행 | 버린 행 | 읽은 블록(hit/read) | 스캔 | 정렬 |", "|" + "---|" * 15]
for t in ("T1", "T2", "T3", "T4"):
    for c in json.loads((E / f"{t}.json").read_text(encoding="utf-8"))["cases"]:
        g = c.get
        n = c["name"].replace("-custom", "").replace("-generic", "")
        if g("user"): n = n.replace("-" + c["user"], "")
        o.append("| " + " | ".join(map(str, (t, n, g("user", "-"), g("mode", "묶음"), c["median"], c["min"], c["max"], c["stdev"], g("plan_median", "-"), g("est", "-"), g("rows", g("inserted", "-")), g("removed", "-"),
                 f"{c['hit']}/{c['read']}" if "hit" in c else "-", "; ".join(g("scan", [])) or "-", "; ".join(g("sort", [])) or "-"))) + " |")
(E / "summary.md").write_text("\n".join(o) + "\n", encoding="utf-8"); print(len(o) - 2, "행")
