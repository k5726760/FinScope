"""P8-B 원인 확인용 보조 측정(T4 상태). 개선안이 아니라 해석을 위한 비교이며 모두 롤백한다. 준비 3회, 측정 10회.

X1: 같은 1,000행을 한 문장(INSERT ... SELECT)으로 넣을 때. 제품의 행별 문장과 비교해 문장마다 반복되는 비용을 본다.
X2: Outbox 선점을 generic 계획으로 실행할 때.
"""
import json, os, pathlib, re, statistics as st, subprocess, sys
ROOT = pathlib.Path(__file__).resolve().parents[2]
EV = ROOT / "test-evidence" / "p8b-20261228"
src = (ROOT / "scripts/perf/p8_measure.py").read_text(encoding="utf-8")
CLAIM = re.search(r'CLAIM = """(.*?)"""', src, re.S)[1]
COLS = "".join(re.findall(r'"([^"]*)"', re.search(r"INS_COLS = \((.*?)\)\n", src, re.S)[1]))
ENV = dict(os.environ, PGPASSFILE=r"D:\soloProject-verify\p8-perf\secrets\pgpass.conf", PGCLIENTENCODING="UTF8")
PSQL = [r"C:\Program Files\PostgreSQL\16\bin\psql.exe", "-X", "-w", "-At", "-q", "-v", "ON_ERROR_STOP=1", "-h", "127.0.0.1", "-p", "5433", "-U", "soloproject_manual", "-d", "soloproject_manual"]
def psql(s):
    r = subprocess.run(PSQL, input=s.encode(), capture_output=True, env=ENV)
    if r.returncode: sys.exit("중단: " + r.stderr.decode("utf-8", "replace")[:800])
    return r.stdout.decode().replace("\r", "")
HASH = "SELECT count(*), md5(string_agg(md5(t::text), '' ORDER BY id)) FROM transactions t; SELECT count(*), md5(string_agg(md5(t::text), '' ORDER BY id)) FROM outbox_events t;"
before, res = psql(HASH), {}
def save(name, out):
    b = out.split("@@RUN\n")[1:]; assert len(b) == 13
    (EV / "plans/extra" / f"{name}.txt").write_text("\n".join(b), encoding="utf-8")
    ms = [float(re.search(r"Execution Time: ([\d.]+)", x)[1]) for x in b[3:]]
    res[name] = {"exec_ms": ms, "median": st.median(ms), "min": min(ms), "max": max(ms)}
    print(name, res[name]["median"], min(ms), max(ms)); return b[6]
sel = COLS.replace("source", "'CSV'", 1).replace("created_at, updated_at", "now(), now()")
for kind in ("new", "dup"):
    s = "CREATE TEMP TABLE b AS SELECT t.* FROM transactions t JOIN users u ON u.id = t.user_id WHERE u.email = 'l@p8.perf.test' AND source = 'CSV' AND entry_kind = 'NORMAL' ORDER BY t.id DESC LIMIT 1000;\n"
    if kind == "new": s += "UPDATE b SET row_fingerprint = encode(sha256(convert_to('x1:' || row_fingerprint, 'UTF8')), 'hex');\n"
    s += "ANALYZE b;\n" + f"BEGIN;\n\\echo @@RUN\nEXPLAIN (ANALYZE, BUFFERS, SETTINGS) INSERT INTO transactions ({COLS}) SELECT {sel} FROM b ORDER BY id ON CONFLICT (user_id, row_fingerprint) DO NOTHING;\nROLLBACK;\n" * 13
    rep = save(f"X1-one-statement-{kind}", psql(s))
    assert f"Tuples Inserted: {1000 if kind == 'new' else 0}" in rep and f"Conflicting Tuples: {0 if kind == 'new' else 1000}" in rep
    psql("VACUUM (ANALYZE) transactions;")
for n in (0, 1, 1000):
    s = ("BEGIN;\nINSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload) SELECT md5('x2' || g)::uuid, 'USER', u, u, 'ClassificationRequested', '{}' "
         f"FROM generate_series(1, {n}) g CROSS JOIN LATERAL (SELECT (SELECT min(id) FROM users) + g % 181 AS u) x;\nANALYZE outbox_events;\nSET LOCAL plan_cache_mode = force_generic_plan;\nPREPARE q(timestamptz,timestamptz,timestamptz) AS {CLAIM};\n")
    rep = save(f"X2-claim-generic-{n}ready", psql(s + "\\echo @@RUN\nEXPLAIN (ANALYZE, BUFFERS, SETTINGS) EXECUTE q(now(),now(),now());\n" * 13 + "ROLLBACK;\n"))
    print("   ", "; ".join(sorted(set(re.findall(r"(?:Index|Seq|Bitmap Heap) Scan[^(]*", rep)))))
psql("VACUUM (ANALYZE) outbox_events;")
res["롤백 뒤 같음"] = psql(HASH) == before; print("롤백 뒤 같음", res["롤백 뒤 같음"])
(EV / "results/extra.json").write_text(json.dumps(res, ensure_ascii=False, indent=1), encoding="utf-8")
sys.exit(0 if res["롤백 뒤 같음"] else 1)
