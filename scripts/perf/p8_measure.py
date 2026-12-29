"""P8-B 대표 SQL 측정. 사용: python p8_measure.py T1 | T2 | T3 | T4  (p8-seed.sql의 같은 단계를 만든 직후 한 번)

- 조건마다 준비 3회, 측정 10회. 원문은 plans/<단계>/ 에 모두 남기고, 숫자는 results/<단계>.json 에 모은다.
- 제품은 JDBC 준비된 문장을 쓴다. PREPARE로 같은 형태를 만들고 custom(값을 보고 계획)과 generic(값 없이 계획)을 따로 잰다.
- 쓰기 SQL은 트랜잭션 안에서 실행하고 롤백한다. 앱 서버와 Relay는 쓰지 않는다.
"""
import json, os, pathlib, re, statistics as st, subprocess, sys

STAGE = sys.argv[1]
assert STAGE in ("T1", "T2", "T3", "T4")
ROOT = pathlib.Path(__file__).resolve().parents[2]
EV = ROOT / "test-evidence" / "p8b-20261228"
PLANS = EV / "plans" / STAGE
if PLANS.exists():
    sys.exit("이미 측정한 단계입니다. 원본을 덮어쓰지 않습니다.")
PLANS.mkdir(parents=True)
ENV = dict(os.environ, PGPASSFILE=r"D:\soloProject-verify\p8-perf\secrets\pgpass.conf", PGCLIENTENCODING="UTF8")
PSQL = [r"C:\Program Files\PostgreSQL\16\bin\psql.exe", "-X", "-w", "-At", "-q", "-v", "ON_ERROR_STOP=1", "-h", "127.0.0.1", "-p", "5433",
        "-U", "soloproject_manual", "-d", "soloproject_manual"]
WARM, RUNS = 3, 10


def psql(sql: str) -> str:
    r = subprocess.run(PSQL, input=sql.encode(), capture_output=True, env=ENV)
    out, err = r.stdout.decode().replace("\r", ""), r.stderr.decode("utf-8", "replace").replace("\r", "")
    if r.returncode:
        sys.exit(f"SQL 실패, 중단합니다.\n{err[:1500]}")
    return out + err


COLS = ("id,account_name,amount_krw,is_anomaly,anomaly_checked_at,anomaly_reason,anomaly_score,billing_day,category,classification_reason,created_at,"
        "deleted_at,description,entry_kind,is_excluded,exclusion_reason,expense_type,import_id,normalized_description,original_amount,original_currency,"
        "refund_of_id,row_fingerprint,source,transacted_on,tx_type,updated_at,user_id,is_user_overridden,version")
# JPA가 만드는 SQL을 열 목록(실제 로그에서 확인)과 JPQL에 맞춰 손으로 다시 쓴 것이다. C 단계에서 실제 문장과 대조한다.
LIST = "select " + ",".join("t." + c for c in COLS.split(",")) + " from transactions t where t.user_id=$1 and t.deleted_at is null{f} and t.is_excluded=false order by t.transacted_on desc,t.id desc{p}"
CURSOR = " and (t.transacted_on<$2 or (t.transacted_on=$2 and t.id<$3))"
COUNTED = "t.user_id = $1 AND t.entry_kind = 'NORMAL' AND t.is_excluded = FALSE AND t.deleted_at IS NULL"
F6, F3, TO = "2026-07-01", "2026-10-01", "2026-12-28"
SUMMARY = {"stage": STAGE, "cases": [], "checks": {}}


def parse(block: str) -> dict:
    top = re.search(r"\(cost=.*? rows=(\d+) width.*?\) \(actual time=.*? rows=(\d+) loops=(\d+)\)", block)
    buf = re.search(r"Buffers: ([^\n]*)", block)
    b = buf.group(1) if buf else ""
    return {"exec": float(re.search(r"Execution Time: ([\d.]+)", block)[1]), "plan": float(re.search(r"Planning Time: ([\d.]+)", block)[1]),
            "est": int(top[1]) if top else None, "rows": int(top[2]) if top else None,
            "removed": sum(int(x) for x in re.findall(r"Rows Removed by (?:Filter|Index Recheck): (\d+)", block)),
            "hit": int((re.search(r"shared hit=(\d+)", b) or [0, 0])[1]), "read": int((re.search(r"(?:shared|hit=\d+) read=(\d+)", b) or [0, 0])[1]),
            "sort": re.findall(r"Sort Method: ([^\n]*)", block),
            "scan": sorted(set(re.findall(r"((?:Bitmap )?(?:Index Only |Index |Heap |Seq )Scan(?: Backward)?(?: using \w+)?(?: on \w+)?)", block))),
            "maxloops": max(int(x) for x in re.findall(r"loops=(\d+)", block))}


def record(name: str, blocks: list[str], **extra) -> dict:
    assert len(blocks) == WARM + RUNS, f"{name}: 실행 {len(blocks)}회"
    (PLANS / f"{name}.txt").write_text("\n".join(f"### {'준비' if i < WARM else '측정'} {i + 1 if i < WARM else i - WARM + 1}\n{b}" for i, b in enumerate(blocks)), encoding="utf-8")
    m = [parse(b) for b in blocks[WARM:]]
    ex, pl = [x["exec"] for x in m], [x["plan"] for x in m]
    med = st.median(ex)
    rep = min(range(RUNS), key=lambda i: (abs(ex[i] - med), i))      # 대표 계획: 실행 시간이 중앙값에 가장 가까운 회차(같으면 앞 회차)
    c = {"name": name, **extra, "exec_ms": ex, "plan_ms": pl, "median": round(med, 3), "min": min(ex), "max": max(ex), "stdev": round(st.stdev(ex), 3),
         "plan_median": round(st.median(pl), 3), "rep_run": rep + 1, **{k: m[rep][k] for k in ("est", "rows", "removed", "hit", "read", "sort", "scan", "maxloops")}}
    SUMMARY["cases"].append(c)
    print(f"{name:34s} 중앙 {med:9.3f}ms ({min(ex):.3f}~{max(ex):.3f}) 계획 {c['plan_median']:.3f} 예상/실제 {c['est']}/{c['rows']} 버림 {c['removed']} hit {c['hit']} read {c['read']} {'; '.join(c['scan'])[:110]}")
    return c


def read_case(name: str, user: str, types: str, sql: str, args: str) -> None:
    for mode in ("custom", "generic"):
        s = f"SET plan_cache_mode = force_{mode}_plan;\nPREPARE q({types}) AS {sql};\n"
        s += f"\\echo @@RUN\nEXPLAIN (ANALYZE, BUFFERS, SETTINGS) EXECUTE q({args});\n" * (WARM + RUNS)
        record(f"{name}-{user}-{mode}", psql(s).split("@@RUN\n")[1:], user=user, mode=mode, sql=sql, args=args)


def state() -> dict:
    o = psql("""SELECT count(*), coalesce(md5(string_agg(md5(t::text), '' ORDER BY id)), '-') FROM transactions t;
SELECT count(*), md5(string_agg(md5(t::text), '' ORDER BY id)) FROM outbox_events t;
SELECT count(*), md5(string_agg(md5(t::text), '' ORDER BY id)) FROM users t;
SELECT count(*), md5(string_agg(md5(t::text), '' ORDER BY id)) FROM import_batches t;
SELECT last_value FROM transactions_id_seq; SELECT last_value FROM outbox_events_id_seq;
SELECT count(*) FROM pg_locks l JOIN pg_stat_activity a USING (pid) WHERE a.pid <> pg_backend_pid() AND a.datname = current_database();
SELECT count(*) FROM pg_constraint WHERE connamespace = 'public'::regnamespace AND NOT convalidated;
SELECT pg_relation_size('transactions'), pg_relation_size('outbox_events');""").split()
    return dict(zip(("transactions", "outbox", "users", "imports", "tx_seq", "ob_seq", "other_locks", "invalid_constraints", "bytes"), o))


users = {"S": "s", "M": "m", "L": "l"}
active = ["S"] if STAGE in ("T1", "T2") else ["S", "M"] if STAGE == "T3" else ["S", "M", "L"]
uid = {k: int(psql(f"SELECT id FROM users WHERE email = '{v}@p8.perf.test'")) for k, v in users.items()}
SUMMARY["checks"]["before"] = before = state()

# ---------------------------------------------------------------- 읽기
for u in active:
    i = uid[u]
    vis = f"FROM transactions WHERE user_id = {i} AND deleted_at IS NULL AND NOT is_excluded"
    n = int(psql(f"SELECT count(*) {vis}"))
    SUMMARY["checks"][f"matching_{u}"] = {"목록 대상": n, **{k: int(psql(f"SELECT count(*) {vis} AND {w}")) for k, w in {
        "3개월+외식": f"category = 'Restaurants' AND transacted_on BETWEEN '{F3}' AND '{TO}'", "미용 전체": "category = 'Haircut'",
        "6개월": f"transacted_on BETWEEN '{F6}' AND '{TO}'", "6개월 이상 지출": f"is_anomaly AND transacted_on BETWEEN '{F6}' AND '{TO}'"}.items()}}
    read_case("Q1-first", u, "bigint,int", LIST.format(f="", p=" fetch first $2 rows only"), f"{i},51")
    for pos, frac in (("mid", 0.5), ("deep", 0.95)):
        off = int(n * frac) // 50 * 50
        d, tid = psql(f"SELECT transacted_on, id {vis} ORDER BY transacted_on DESC, id DESC OFFSET {off - 1} LIMIT 1").strip().split("|")
        cur = LIST.format(f=CURSOR, p=" fetch first $4 rows only")
        ofs = LIST.format(f="", p=" offset $3 rows fetch first $2 rows only")
        row = LIST.format(f=" and (t.transacted_on,t.id)<($2,$3)", p=" fetch first $4 rows only")
        ids = []
        for q, t, a in ((cur, "bigint,date,bigint,int", f"{i},'{d}',{tid},51"), (ofs, "bigint,int,bigint", f"{i},51,{off}"), (row, "bigint,date,bigint,int", f"{i},'{d}',{tid},51")):
            ids.append([x.split("|")[0] for x in psql(f"PREPARE q({t}) AS {q};\nEXECUTE q({a});").splitlines()])
        assert ids[0] == ids[1] == ids[2] and len(ids[0]) > 0, "커서와 Offset의 거래 ID·순서가 다릅니다"
        SUMMARY["checks"][f"same_ids_{u}_{pos}"] = {"offset": off, "rows": len(ids[0]), "cursor=offset=row비교": True}
        read_case(f"Q2-{pos}", u, "bigint,date,bigint,int", cur, f"{i},'{d}',{tid},51")
        read_case(f"X-offset-{pos}", u, "bigint,int,bigint", ofs, f"{i},51,{off}")
        if pos == "deep":
            read_case(f"X-row-{pos}", u, "bigint,date,bigint,int", row, f"{i},'{d}',{tid},51")
    read_case("Q3a-3months-restaurants", u, "bigint,date,date,varchar,int",
              LIST.format(f=" and t.transacted_on>=$2 and t.transacted_on<=$3 and t.category=$4", p=" fetch first $5 rows only"), f"{i},'{F3}','{TO}','Restaurants',51")
    read_case("Q3b-haircut", u, "bigint,varchar,int", LIST.format(f=" and t.category=$2", p=" fetch first $3 rows only"), f"{i},'Haircut',51")
    read_case("Q4a-groups-6months", u, "bigint,date,date", "SELECT t.tx_type, t.category, t.expense_type, t.is_anomaly, count(*), sum(t.amount_krw) FROM transactions t WHERE "
              + COUNTED + " AND t.transacted_on BETWEEN $2 AND $3 GROUP BY t.tx_type, t.category, t.expense_type, t.is_anomaly", f"{i},'{F6}','{TO}'")
    read_case("Q4b-monthly-6months", u, "bigint,date,date", "SELECT date_trunc('month', t.transacted_on)::date, sum(t.amount_krw) FROM transactions t WHERE " + COUNTED
              + " AND t.tx_type = 'EXPENSE' AND t.transacted_on BETWEEN $2 AND $3 GROUP BY 1", f"{i},'{F6}','{TO}'")
    read_case("Q5-anomalies-6months", u, "bigint,date,date,int", "SELECT t.id, t.transacted_on, t.description, t.category, t.amount_krw, t.anomaly_reason, t.anomaly_score FROM transactions t WHERE "
              + COUNTED + " AND t.tx_type = 'EXPENSE' AND t.is_anomaly = TRUE AND t.transacted_on BETWEEN $2 AND $3 ORDER BY t.transacted_on DESC, t.id DESC LIMIT $4", f"{i},'{F6}','{TO}',21")

# ---------------------------------------------------------------- Q6 CSV 중복 확인 (롤백)
INS_COLS = ("user_id, import_id, source, transacted_on, description, normalized_description, amount_krw, original_amount, original_currency, tx_type, entry_kind, category, "
            "account_name, expense_type, is_excluded, exclusion_reason, row_fingerprint, created_at, updated_at")
for u in active:
    i = uid[u]
    src = (f"CREATE TEMP TABLE b AS SELECT * FROM transactions WHERE user_id = {i} AND source = 'CSV' AND entry_kind = 'NORMAL' ORDER BY id DESC LIMIT 1000;\nANALYZE b;\n"
           "SELECT count(*) FROM b;\n")
    for kind in ("new", "dup"):
        fp = "encode(sha256(convert_to('new:' || row_fingerprint, 'UTF8')), 'hex')" if kind == "new" else "row_fingerprint"
        one = psql(f"SELECT format('%s,%s,%L,%L,%L,%L,NULL,NULL,%L,%L,%L,%L,%L,%L,%L,%L,now(),now()', user_id, import_id, transacted_on, description, normalized_description, amount_krw, "
                   f"tx_type, entry_kind, category, account_name, expense_type, is_excluded, exclusion_reason, {fp}) FROM transactions WHERE user_id = {i} AND source = 'CSV' "
                   "AND entry_kind = 'NORMAL' AND NOT is_excluded ORDER BY id DESC LIMIT 1").strip()
        sql = (f"INSERT INTO transactions ({INS_COLS}) VALUES ($1,$2,'CSV',$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14,$15,$16,$17,$18) ON CONFLICT (user_id, row_fingerprint) DO NOTHING")
        s = (f"PREPARE q(bigint,bigint,date,varchar,varchar,bigint,numeric,varchar,varchar,varchar,varchar,varchar,varchar,boolean,varchar,varchar,timestamptz,timestamptz) AS {sql};\n")
        s += f"BEGIN;\n\\echo @@RUN\nEXPLAIN (ANALYZE, BUFFERS, SETTINGS) EXECUTE q({one});\nROLLBACK;\n" * (WARM + RUNS)
        record(f"Q6-one-{kind}-{u}", psql(s).split("@@RUN\n")[1:], user=u, mode="auto", sql=sql, args="(최근 CSV 거래 1건)" + kind)
        loop = f"""DO $$ DECLARE r record; c int := 0; k int; t0 timestamptz; rs b[]; BEGIN
  SELECT array_agg(x ORDER BY x.id) INTO rs FROM (SELECT * FROM b) x; t0 := clock_timestamp();
  FOREACH r IN ARRAY rs LOOP
    INSERT INTO transactions ({INS_COLS}) VALUES (r.user_id, r.import_id, 'CSV', r.transacted_on, r.description, r.normalized_description, r.amount_krw, r.original_amount,
      r.original_currency, r.tx_type, r.entry_kind, r.category, r.account_name, r.expense_type, r.is_excluded, r.exclusion_reason, r.row_fingerprint, now(), now())
      ON CONFLICT (user_id, row_fingerprint) DO NOTHING;
    GET DIAGNOSTICS k = ROW_COUNT; c := c + k;
  END LOOP;
  RAISE NOTICE '@@ % % %', extract(epoch FROM clock_timestamp() - t0) * 1000, array_length(rs, 1), c; END $$;"""
        s = src + (f"UPDATE b SET row_fingerprint = {fp};\n" if kind == "new" else "") + f"BEGIN;\n{loop}\nROLLBACK;\n" * (WARM + RUNS)
        got = re.findall(r"@@ ([\d.]+) (\d+) (\d+)", psql(s))
        assert len(got) == WARM + RUNS and all(g[2] == (g[1] if kind == "new" else "0") for g in got), "신규·중복 처리 건수가 예상과 다릅니다"
        ms = [float(g[0]) for g in got[WARM:]]
        c = {"name": f"Q6-batch-{kind}-{u}", "user": u, "batch_rows": int(got[0][1]), "inserted": int(got[0][2]), "all_ms": [float(g[0]) for g in got], "exec_ms": ms,
             "median": round(st.median(ms), 2), "min": round(min(ms), 2), "max": round(max(ms), 2), "stdev": round(st.stdev(ms), 2)}
        SUMMARY["cases"].append(c)
        print(f"{c['name']:34s} 중앙 {c['median']:9.2f}ms ({c['min']}~{c['max']}) 행 {c['batch_rows']} 저장 {c['inserted']}")
        psql("VACUUM (ANALYZE) transactions;")      # 롤백이 남긴 죽은 행을 다음 조건 전에 정리한다

# ---------------------------------------------------------------- Q7 Outbox 선점 (롤백)
CLAIM = """SELECT o.id, o.status, o.retry_count FROM outbox_events o
 WHERE o.event_type IN ('ClassificationRequested', 'AnomalyCheckRequested', 'ForecastRequested')
   AND ((o.status = 'PENDING' AND o.next_retry_at <= $1) OR (o.status = 'PROCESSING' AND o.locked_until <= $2))
   AND NOT EXISTS (SELECT 1 FROM outbox_events p WHERE p.user_id = o.user_id AND p.status = 'PROCESSING' AND p.locked_until > $3)
 ORDER BY o.id LIMIT 1 FOR UPDATE OF o SKIP LOCKED"""
UPD = """UPDATE outbox_events SET status = 'PROCESSING', claim_token = $1, locked_until = $2, retry_count = retry_count + $3, last_error = CASE WHEN $4 THEN $5 ELSE last_error END
 WHERE id = $6 AND ((status = 'PENDING' AND next_retry_at <= $7) OR (status = 'PROCESSING' AND locked_until <= $8))
RETURNING id, event_id, user_id, aggregate_type, aggregate_id, event_type, payload::text AS payload, retry_count, created_at"""
def add(tag, n, start, status, retry, lock="NULL", token="NULL"):
    return (f"INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status, next_retry_at, claim_token, locked_until) SELECT md5('{tag}' || g)::uuid, 'USER', "
            f"u, u, 'ClassificationRequested', '{{\"trigger\": \"CSV_IMPORTED\"}}', '{status}', {retry}, {token}, {lock} FROM generate_series(1, {n}) g CROSS JOIN LATERAL (SELECT (SELECT min(id) FROM users) + ({start} + g) % 181 AS u) x;\n")
SCEN = {"0ready": "", "1ready": add("a", 1, 0, "PENDING", "now()"),
        "1000ready": add("p", 50, 0, "PROCESSING", "now()", "now() + interval '2 minutes'", "md5('t' || g)::uuid") + add("f", 500, 0, "PENDING", "now() + interval '1 hour'") + add("a", 1000, 0, "PENDING", "now()")}
for sc, setup in SCEN.items():
    s = "BEGIN;\n" + setup + "ANALYZE outbox_events;\nSET LOCAL plan_cache_mode = force_custom_plan;\nSELECT 1 FROM (SELECT pg_advisory_xact_lock(22576625603068249)) l;\n"
    s += "\\echo @@STATE\nSELECT count(*), count(*) FILTER (WHERE status = 'PUBLISHED'), count(*) FILTER (WHERE status = 'PENDING'), count(*) FILTER (WHERE status = 'PENDING' AND next_retry_at <= now() AND NOT EXISTS (SELECT 1 FROM outbox_events p WHERE p.user_id = o.user_id AND p.status = 'PROCESSING' AND p.locked_until > now())), count(*) FILTER (WHERE status = 'PROCESSING') FROM outbox_events o;\n"
    s += f"PREPARE q(timestamptz,timestamptz,timestamptz) AS {CLAIM};\n" + "\\echo @@RUN\nEXPLAIN (ANALYZE, BUFFERS, SETTINGS) EXECUTE q(now(),now(),now());\n" * (WARM + RUNS)
    if sc != "0ready":
        s += "\\echo @@UPD\n" + f"PREPARE w(uuid,timestamptz,int,boolean,varchar,bigint,timestamptz,timestamptz) AS {UPD};\nCREATE TEMP TABLE pick ON COMMIT DROP AS EXECUTE q(now(),now(),now());\nSELECT id AS pid FROM pick \\gset\n"
        s += "SAVEPOINT a;\n\\echo @@RUN\nEXPLAIN (ANALYZE, BUFFERS, SETTINGS) EXECUTE w(md5('x')::uuid, now() + interval '2 minutes', 0, false, 'LEASE_EXPIRED', :pid, now(), now());\nROLLBACK TO a;\n" * (WARM + RUNS)
    out = psql(s + "ROLLBACK;\n")
    head, *rest = out.split("@@UPD\n")
    counts = [int(x) for x in re.search(r"@@STATE\n([\d|]+)", head)[1].split("|")]
    info = dict(zip(("전체", "처리 완료", "대기", "선점 가능", "처리 중"), counts))
    c = record(f"Q7-claim-{sc}", head.split("@@RUN\n")[1:], mode="custom", sql=CLAIM, events=info)
    assert c["rows"] == (0 if sc == "0ready" else 1), "선점 행 수가 예상과 다릅니다"
    if rest:
        record(f"Q7-update-{sc}", rest[0].split("@@RUN\n")[1:], mode="custom", sql=UPD, events=info)
psql("VACUUM (ANALYZE) outbox_events;")

SUMMARY["checks"]["after"] = after = state()
same = {k: before[k] == after[k] for k in before}
SUMMARY["checks"]["same"] = same
(EV / "results" / f"{STAGE}.json").write_text(json.dumps(SUMMARY, ensure_ascii=False, indent=1), encoding="utf-8")
print("롤백 확인", {k: v for k, v in same.items()}, "시퀀스", before["tx_seq"], "→", after["tx_seq"], "/", before["ob_seq"], "→", after["ob_seq"])
if not all(same[k] for k in ("transactions", "outbox", "users", "imports", "invalid_constraints")) or after["other_locks"] != "0":
    sys.exit("롤백 뒤 데이터가 다릅니다. 중단합니다.")
