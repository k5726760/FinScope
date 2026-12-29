// 쓰기와 이벤트 처리 측정(p8-perf 전용). 사용법: p8c-write.mjs prepare | state <이름> | w2 | w3 | pending | watch | w4 | w1 | backlog
// 순서: w2, w3(Relay 끔) → pending → Relay 켜고 watch → w4 → Relay 끄고 w1 → Relay 켜고 backlog
import http from 'node:http'
import { randomUUID } from 'node:crypto'
import { isDeepStrictEqual } from 'node:util'
import { writeFileSync } from 'node:fs'
import { classify, latencyStats, round, runLoad, send, sleep } from './p8c-lib.mjs'
import { ACCOUNTS, BASE, EV, exec, guard, kst, login, monitor, prepareAccounts, requireTokens, save, say, sql, statementDiff, statements } from './p8c-env.mjs'

const phase = process.argv[2], stamp = kst().replaceAll(':', ''), url = new URL(BASE)
const stop = async (msg, data, mon) => { say(`중단: ${msg}`); if (data) save(`results/halt-${phase}-${stamp}.json`, data); if (mon) await mon.stop(); process.exit(3) }
const byName = n => ACCOUNTS.find(a => a.name === n), range = (a, b) => ACCOUNTS.filter(x => x.size === 'O' && x.id - 3 >= a && x.id - 3 <= b)

/** 응답 본문이 모두 같은 JSON 값인가. 객체의 필드 순서와 공백만 무시하고 필드 이름, 값, 자료형, 중첩 구조, 배열 순서는 모두 비교한다. */
function sameJson(bodies) {
  let v
  try { v = bodies.map(b => JSON.parse(b)) } catch { return false }
  return v.length > 0 && v.every(x => isDeepStrictEqual(x, v[0]))
}
// 원래 합성 거래 20만 건의 마지막 id. 이보다 큰 id는 모두 측정 중에 새로 만든 거래다.
const LAST_ORIGINAL_TX = 295368, ORIGINAL_TX_COUNT = 200000
/** 회원별 거래 수, 버전, 이벤트 수와 전체 무결성 값 */
function state() {
  const users = sql(`SELECT u.id, u.ledger_version AS lv, u.analysis_version AS av, u.token_version AS tv, coalesce(t.n, 0) AS tx, coalesce(e.n, 0) AS ev, coalesce(e.open, 0) AS open, coalesce(e.dead, 0) AS dead FROM users u
    LEFT JOIN (SELECT user_id, count(*) AS n FROM transactions GROUP BY 1) t ON t.user_id = u.id
    LEFT JOIN (SELECT user_id, count(*) AS n, count(*) FILTER (WHERE status IN ('PENDING', 'PROCESSING')) AS open, count(*) FILTER (WHERE status = 'DEAD') AS dead FROM outbox_events GROUP BY 1) e ON e.user_id = u.id ORDER BY 1`)
  const [sum] = sql(`SELECT (SELECT count(*) FROM transactions) AS tx, (SELECT count(*) FROM transactions) - (SELECT count(*) FROM (SELECT DISTINCT user_id, row_fingerprint FROM transactions) d) AS "duplicateFingerprints",
    (SELECT md5(string_agg(md5(t::text), '' ORDER BY id)) FROM transactions t WHERE user_id NOT IN (${ACCOUNTS.map(a => a.id)})) AS "otherUsersTx",
    (SELECT md5(string_agg(md5(concat_ws('|', id, user_id, source, transacted_on, description, amount_krw, tx_type, entry_kind, category, row_fingerprint, created_at, deleted_at, is_excluded, account_name, original_amount, original_currency, is_user_overridden)), '' ORDER BY id)) FROM transactions WHERE id <= ${LAST_ORIGINAL_TX}) AS "originalTxFixed",
    (SELECT count(*) FROM transactions WHERE id <= ${LAST_ORIGINAL_TX}) AS "originalTxCount", (SELECT count(*) FROM transactions WHERE id > ${LAST_ORIGINAL_TX}) AS "newTxCount", (SELECT count(*) FROM import_batches) AS imports, (SELECT count(*) FROM idempotency_keys) AS keys,
    (SELECT count(*) FROM monthly_pattern_snapshots) AS snapshots, (SELECT count(*) FROM alerts) AS alerts, (SELECT max(id) FROM outbox_events) AS "maxEvent"`)
  sum.events = sql('SELECT status, event_type AS type, count(*) AS n, max(retry_count) AS "maxRetry" FROM outbox_events GROUP BY 1, 2 ORDER BY 1, 2')
  return { at: kst(), sum, users }
}
/** 회원별 실제 변화량이 기대값과 정확히 같고, 기대하지 않은 회원은 변하지 않았는지 */
function diffCheck(before, after, want) {
  const bad = [], b = new Map(before.users.map(u => [u.id, u]))
  for (const u of after.users) {
    const p = b.get(u.id), w = want.get(u.id) ?? { tx: 0, lv: 0, ev: 0 }, d = { tx: u.tx - p.tx, lv: u.lv - p.lv, ev: u.ev - p.ev }
    if (d.tx !== w.tx || d.lv !== w.lv || d.ev !== w.ev || u.tv !== p.tv || u.dead !== p.dead) bad.push({ id: u.id, d, w })
  }
  for (const k of ['otherUsersTx', 'originalTxFixed', 'originalTxCount']) if (before.sum[k] !== after.sum[k]) bad.push(k)
  if (after.sum.originalTxCount !== ORIGINAL_TX_COUNT) bad.push('originalTxCount 20만 건 아님')
  if (after.sum.duplicateFingerprints !== 0) bad.push('duplicateFingerprints')
  return bad
}
const txSpec = (a, key, body, group = '') => ({
  method: 'POST', path: '/api/v1/me/transactions', headers: { ...a.auth, 'Content-Type': 'application/json', 'Idempotency-Key': key }, body: JSON.stringify(body), expect: [201], group,
  check: (j, r) => { const t = j.transaction; return t && t.amount === body.amount && t.description === body.description && t.source === 'MANUAL' && t.version === 0 && Array.isArray(j.possibleDuplicates) && r.headers.location === `/api/v1/me/transactions/${t.id}` ? { ok: true } : { ok: false, reason: 'BODY' } },
})
const rng = s => () => { s = s + 0x6D2B79F5 | 0; let t = Math.imul(s ^ s >>> 15, 1 | s); t = t + Math.imul(t ^ t >>> 7, 61 | t) ^ t; return ((t ^ t >>> 14) >>> 0) / 4294967296 }
/** P6-7C와 비슷한 분포(가맹점 60개, 업종 2개, 매달 고정비 2건)의 합성 CSV. label이 다르면 같은 회원에서도 모두 새 거래다. */
function csv(rows, label, from) {
  const r = rng([...label].reduce((a, c) => a * 31 + c.charCodeAt(0) | 0, 7)), start = Date.parse(from), days = (Date.parse('2026-12-28') - start) / 864e5 + 1
  const out = ['이용일자,카드명,가맹점명,이용금액,업종,취소여부']
  for (let i = 0; i < rows; i++) {
    const d = new Date(start + (i % days) * 864e5).toISOString().slice(0, 10), day = d.slice(8)
    if (day === '02' && i < days) out.push(`${d},시험카드,월세${label},1000000,주거비,N`)
    else if (day === '20' && i < days) out.push(`${d},시험카드,전기요금${label},80000,공과금,N`)
    else out.push(`${d},시험카드,시험가게${label} ${Math.floor(r() * 60)},${5000 + Math.floor(r() * 120000)},${r() < 1 / 3 ? '일반음식점' : '슈퍼마켓'},N`)
  }
  return Buffer.from(out.join('\n') + '\n', 'utf8')
}
async function upload(a, file, name) {
  const b = `----p8c${randomUUID()}`, agent = new http.Agent()
  const body = Buffer.concat([Buffer.from(`--${b}\r\nContent-Disposition: form-data; name="sourceType"\r\n\r\nDOMESTIC_CARD\r\n--${b}\r\nContent-Disposition: form-data; name="file"; filename="${name}.csv"\r\nContent-Type: text/csv\r\n\r\n`), file, Buffer.from(`\r\n--${b}--\r\n`)])
  const spec = { method: 'POST', path: '/api/v1/me/imports', headers: { ...a.auth, 'Content-Type': `multipart/form-data; boundary=${b}`, 'Idempotency-Key': randomUUID() }, body, expect: [202], check: j => ({ ok: Number.isInteger(j.importId) && j.status === 'PENDING' && j.duplicateOf === null, reason: 'BODY' }) }
  const r = await send(agent, url, spec, 30000), c = classify(spec, r)
  return { user: a.id, bytes: file.length, acceptMs: round(r.ms, 1), status: r.status ?? 0, ...c, importId: c.outcome === 'ok' ? JSON.parse(r.body).importId : null }
}
const get = async (a, path, check) => { const spec = { path, headers: a.auth, check }, r = await send(new http.Agent(), url, spec, 30000), c = classify(spec, r); return { ...c, status: r.status, ms: r.ms, json: c.outcome === 'ok' ? JSON.parse(r.body) : null } }
/** 업로드한 회원의 처리 상태를 실제 조회 API로 확인한다. 1초 간격, 최대 3분 */
async function waitImports(list, rows) {
  const t0 = Date.now(), open = new Set(list)
  while (open.size) {
    if (Date.now() - t0 > 180000) return '3분 안에 적재가 끝나지 않음'
    await sleep(1000)
    for (const u of open) {
      const g = await get(ACCOUNTS.find(a => a.id === u.user), `/api/v1/me/imports/${u.importId}`, j => ({ ok: j.importId === u.importId && ['PENDING', 'PROCESSING', 'COMPLETED', 'FAILED'].includes(j.status), reason: 'BODY' }))
      if (g.outcome !== 'ok') return `상태 조회 ${g.outcome} ${g.status}`
      if (g.json.status === 'FAILED') return `적재 실패 ${g.json.errorMessage}`
      if (g.json.status === 'COMPLETED') { if (g.json.insertedCount !== rows || g.json.skippedDuplicateCount || g.json.failedCount || g.json.totalRows !== rows) return `적재 건수 불일치 ${JSON.stringify(g.json).slice(0, 300)}`; open.delete(u) }
    }
  }
  return null
}
const importTimes = ids => sql(`SELECT id, user_id AS user, round(extract(epoch FROM started_at - created_at) * 1000) AS "queueMs", round(extract(epoch FROM completed_at - started_at) * 1000) AS "loadMs", round(extract(epoch FROM completed_at - created_at) * 1000) AS "totalMs", created_at AS "createdAt", completed_at AS "completedAt" FROM import_batches WHERE id IN (${ids}) ORDER BY id`)

if (phase === 'prepare') {
  guard('app'); say(JSON.stringify(await prepareAccounts())); process.exit(0)
}
if (phase === 'state') {
  const s = state(); save(`results/state-${process.argv[3]}.json`, s); say(JSON.stringify(s.sum, null, 1)); process.exit(0)
}
if (phase === 'comparetest') {
  const [k] = sql("SELECT response_body::text AS body FROM idempotency_keys ORDER BY created_at LIMIT 1"), v = JSON.parse(k.body), flip = o => Array.isArray(o) ? o.map(flip) : o && typeof o === 'object' ? Object.fromEntries(Object.entries(o).reverse().map(([a, b]) => [a, flip(b)])) : o
  const edit = f => { const c = structuredClone(v); f(c); return JSON.stringify(c) }, arr = a => JSON.stringify({ ...v, possibleDuplicates: a })
  const cases = [['필드 순서와 공백만 다름', true, k.body, JSON.stringify(flip(v))], ['완전히 같음', true, k.body, k.body], ['같은 배열', true, arr([1, 2]), arr([1, 2])],
    ['금액 1원 차이', false, k.body, edit(c => { c.transaction.amount++ })], ['거래 번호 차이', false, k.body, edit(c => { c.transaction.id++ })], ['숫자가 문자열로 바뀜', false, k.body, edit(c => { c.transaction.amount = String(c.transaction.amount) })],
    ['null이 빈 문자열로 바뀜', false, k.body, edit(c => { c.transaction.anomalyScore = '' })], ['false가 null로 바뀜', false, k.body, edit(c => { c.transaction.isAnomaly = null })], ['필드 누락', false, k.body, edit(c => { delete c.transaction.anomalyScore })],
    ['필드 추가', false, k.body, edit(c => { c.transaction.extra = null })], ['필드 이름 변경', false, k.body, edit(c => { c.transaction.memo = c.transaction.description; delete c.transaction.description })], ['중첩 구조 변경', false, k.body, JSON.stringify({ ...v.transaction, possibleDuplicates: v.possibleDuplicates })],
    ['배열 순서 차이', false, arr([1, 2]), arr([2, 1])], ['배열 원소 추가', false, arr([1]), arr([1, 2])], ['JSON이 아님', false, k.body, 'x']]
  let fail = 0
  for (const [n, want, a, b] of cases) for (const list of [[a, b], [b, a], [a, a, b]]) { const got = sameJson(list); if (got !== want) fail++; if (list.length === 3) say(`${got === want ? 'OK' : 'FAIL'} ${n}: ${got ? '같음' : '다름'}`) }
  if (k.body === JSON.stringify(flip(v))) fail++   // 첫 사례가 실제로 글자는 다른지
  say(`비교 시험 ${cases.length}종, 실패 ${fail}`); process.exit(fail ? 3 : 0)
}
if (phase === 'w2') {
  const pids = guard('app', true), users = range(1, 8), out = []
  await login(users); const mon = monitor(pids), first = state()
  let i = 0
  for (const c of [10, 50]) for (let b = 1; b <= 20; b++) {
    const a = users[i++ % users.length], before = state(), agent = new http.Agent({ keepAlive: true, maxSockets: c })
    const spec = txSpec(a, randomUUID(), { transactedOn: '2026-12-20', description: `P8C W2R c${c} b${b}`, amount: 1000 + i, txType: 'EXPENSE', category: 'Groceries', accountName: 'Cash' })
    const rs = await Promise.all(Array.from({ length: c }, () => send(agent, url, spec, 30000))); agent.destroy()
    const cs = rs.map(r => classify(spec, r)), after = state(), rowsN = sql(`SELECT count(*) AS n FROM transactions WHERE user_id = ${a.id} AND description = 'P8C W2R c${c} b${b}'`)[0].n
    const row = { concurrency: c, batch: b, user: a.id, ok: cs.filter(x => x.outcome === 'ok').length, sameBody: rs.every(r => r.body) && sameJson(rs.map(r => r.body.toString('utf8'))), statuses: rs.map(r => r.status ?? 0), distinctTexts: [...new Set(rs.map(r => r.body?.toString('utf8') ?? null))], rows: rowsN, latency: latencyStats(rs.map(r => r.ms)), ms: rs.map(r => round(r.ms, 1)), bad: diffCheck(before, after, new Map([[a.id, { tx: 1, lv: 1, ev: 1 }]])) }
    out.push(row)
    if (row.ok !== c || !row.sameBody || rowsN !== 1 || row.bad.length) await stop('멱등성 검사 불일치', { out, cs }, mon)
  }
  save('results/w2.json', { out, before: first, after: state() })
  for (const c of [10, 50]) { const x = out.filter(r => r.concurrency === c); say(`W2 동시 ${c}: ${x.length}묶음, 요청 ${c * x.length}건 모두 201, 묶음마다 거래 1건, 응답 같음. 묶음 최대 응답 중앙값 ${latencyStats(x.map(r => r.latency.max)).p50}ms 최대 ${Math.max(...x.map(r => r.latency.max))}ms`) }
  await mon.stop(); process.exit(0)
}
if (phase === 'w3') {
  const pids = guard('app', true), sets = { 1: range(11, 11), 5: range(12, 16), 10: range(17, 26) }, out = [], all = Object.values(sets).flat()
  await login(all); const mon = monitor(pids), sqlBefore = statements()
  for (const k of [1, 5, 10]) for (let rep = 1; rep <= 3; rep++) {
    const files = sets[k].map(a => csv(1000, `${'가나다'[rep - 1]}${a.name}`, '2026-01-01')), before = state(), t0 = Date.now()
    const ups = await Promise.all(sets[k].map((a, i) => upload(a, files[i], `p8c-w3-${a.name}-${rep}`)))
    if (ups.some(u => u.outcome !== 'ok')) await stop('업로드 접수 실패', ups, mon)
    const err = await waitImports(ups, 1000), t1 = Date.now(); if (err) await stop(err, ups, mon)
    const after = state(), bad = diffCheck(before, after, new Map(sets[k].map(a => [a.id, { tx: 1000, lv: 1, ev: 1 }])))
    const times = importTimes(ups.map(u => u.importId)), evs = sql(`SELECT id, user_id AS user, event_type AS type, status, created_at AS "createdAt" FROM outbox_events WHERE id > ${before.sum.maxEvent} ORDER BY id`)
    const wall = Math.max(...times.map(t => Date.parse(t.completedAt))) - Math.min(...times.map(t => Date.parse(t.createdAt)))
    out.push({ users: k, rep, accept: ups.map(u => u.acceptMs), bytes: ups[0].bytes, times, events: evs, allLoadedMs: wall, resources: mon.window(t0, t1), bad })
    say(`W3 ${k}명 ${rep}회: 접수 ${Math.min(...ups.map(u => u.acceptMs))}~${Math.max(...ups.map(u => u.acceptMs))}ms, 적재 1건 ${times.map(t => t.loadMs).join('/')}ms, 모두 적재까지 ${wall}ms, 분석 요청 이벤트 ${evs.length}건`)
    if (bad.length || evs.length !== k || evs.some(e => e.type !== 'ClassificationRequested' || e.status !== 'PENDING')) await stop('W3 정합성 불일치', { bad, evs }, mon)
  }
  save('results/w3.json', { out, statements: statementDiff(sqlBefore, statements()) }); await mon.stop(); process.exit(0)
}
if (phase === 'pending') {
  guard('db', true)
  const p = sql(`SELECT e.id, e.user_id AS user, u.email, e.event_type AS type, e.status, e.retry_count AS retry, e.created_at AS "createdAt", CASE WHEN e.aggregate_type = 'TRANSACTION' THEN (SELECT substr(description, 1, 6) FROM transactions t WHERE t.id = e.aggregate_id AND t.user_id = e.user_id) ELSE (SELECT substr(original_filename, 1, 6) FROM import_batches b WHERE b.id = e.aggregate_id AND b.user_id = e.user_id) END AS origin, e.aggregate_type AS agg FROM outbox_events e JOIN users u ON u.id = e.user_id WHERE e.status <> 'PUBLISHED' ORDER BY e.id`)
  const mine = p.every(e => ACCOUNTS.some(a => a.id === e.user && a.email === e.email)), group = p.reduce((m, e) => { const k = `${e.origin}/${e.type}/${e.status}`; m[k] = (m[k] ?? 0) + 1; return m }, {})
  save(`results/pending-${stamp}.json`, p); say(`대기 이벤트 ${p.length}건, 회원 ${new Set(p.map(e => e.user)).size}명, 모두 측정 계정 ${mine}, 원인별 ${JSON.stringify(group)}`); process.exit(mine ? 0 : 3)
}
const open = (user = null) => sql(`SELECT count(*) FILTER (WHERE status IN ('PENDING', 'PROCESSING')) AS open, count(*) FILTER (WHERE status = 'DEAD') AS dead, max(retry_count) AS retry FROM outbox_events${user ? ` WHERE user_id = ${user}` : ''}`)[0]
const versions = ids => sql(`SELECT u.id, u.ledger_version = s.ledger_version AND u.analysis_version = s.analysis_version AND p.version = s.profile_version AS latest FROM users u JOIN financial_profiles p ON p.user_id = u.id LEFT JOIN monthly_pattern_snapshots s ON s.user_id = u.id AND s.target_month = date '2026-12-01' WHERE u.id IN (${ids})`)
if (phase === 'watch') {
  const pids = guard('app', true), mon = monitor(pids, { events: true }), t0 = Date.now(), before = statements(), line = []
  for (;;) {
    const o = open(); line.push({ t: Date.now(), ...o })
    if (o.dead) await stop('DEAD 이벤트 발생', line, mon)
    if (o.open === 0) break
    if (Date.now() - t0 > 20 * 60000) await stop('20분 안에 끝나지 않음', line, mon)
    await sleep(2000)
  }
  await sleep(2500)
  save('results/w4-watch.json', { line, resources: mon.window(t0, Date.now()), statements: statementDiff(before, statements()), after: state() })
  say(`대기 0건까지 관찰 ${Math.round((Date.now() - t0) / 1000)}초, 최대 재시도 ${line.at(-1).retry}`); await mon.stop(); process.exit(0)
}
if (phase === 'w4') {
  const pids = guard('app'), small = byName('o009'), big = byName('o010'), out = []
  await login([small, big]); const mon = monitor(pids, { events: true })
  for (const [a, rows, label, from] of [[small, 1000, '라', '2026-01-01'], [small, 1000, '마', '2026-01-01'], [small, 1000, '바', '2026-01-01'], [big, 10000, '사', '2025-01-01']]) {
    const file = csv(rows, `${label}${a.name}`, from), before = state(), sql0 = statements(), t0 = Date.now(), u = await upload(a, file, `p8c-w4-${a.name}-${rows}-${label}`)
    if (u.outcome !== 'ok') await stop('업로드 접수 실패', u, mon)
    const err = await waitImports([u], rows); if (err) await stop(err, u, mon)
    for (;;) { const o = open(a.id); if (o.dead) await stop('DEAD 이벤트', o, mon); if (o.open === 0) break; if (Date.now() - t0 > 10 * 60000) await stop('10분 초과', o, mon); await sleep(500) }
    const t1 = Date.now(), evs = sql(`SELECT id, event_type AS type, status, retry_count AS retry, created_at AS "createdAt", published_at AS "publishedAt" FROM outbox_events WHERE user_id = ${a.id} AND id > ${before.sum.maxEvent} ORDER BY id`), [time] = importTimes([u.importId]), latest = versions([a.id])[0].latest
    const g = await get(a, '/api/v1/me/runway', j => ({ ok: j.monthlyBalances?.length === 60 && j.forecast.source === 'ANALYTICS' && j.forecast.analysisIntegrity === 'OK', reason: 'RUNWAY' }))
    const after = state(), bad = diffCheck(before, after, new Map([[a.id, { tx: rows, lv: after.users.find(x => x.id === a.id).lv - before.users.find(x => x.id === a.id).lv, ev: 3 }]]))
    const done = Date.parse(evs.at(-1).publishedAt) - Date.parse(time.createdAt)
    out.push({ user: a.name, rows, acceptMs: u.acceptMs, bytes: u.bytes, time, events: evs, analysisDoneMs: done, latestSnapshot: latest, runway: g.outcome, resources: mon.window(t0, t1), statements: statementDiff(sql0, statements()).slice(0, 25), bad })
    say(`W4 ${rows}행: 접수 ${u.acceptMs}ms, 적재 대기 ${time.queueMs}ms, 적재 ${time.loadMs}ms, 분석 갱신까지 ${done}ms, 이벤트 ${evs.length}건, 최신 스냅샷 ${latest}, 잔액 전망 ${g.outcome}`)
    if (bad.length || !latest || g.outcome !== 'ok' || evs.length !== 3) await stop('W4 정합성 불일치', out, mon)
  }
  save('results/w4.json', out); await mon.stop(); process.exit(0)
}
if (phase === 'w1') {
  const pids = guard('app', true); await login(ACCOUNTS); requireTokens(ACCOUNTS, 8 * 60000)
  const mon = monitor(pids), out = [], sqlBefore = statements()
  for (const c of [1, 10, 30]) for (let rep = 1; rep <= 3; rep++) {
    // 작업자마다 서로 다른 회원 묶음을 써서 같은 회원의 잠금 대기를 일부러 만들지 않는다.
    const sets = Array.from({ length: c }, (_, w) => ACCOUNTS.filter((_, i) => i % c === w)), turn = new Array(c).fill(0), ok = new Map(), ids = new Set(), tag = `P8C W1 c${c}r${rep}`, before = state()
    const r = await runLoad({ base: BASE, concurrency: c, durationMs: 20000, label: `W1 ${rep}회`, rawFile: `${EV}/raw/w1-c${c}-r${rep}.csv.gz`, next: (w, n) => {
      const a = sets[w][turn[w]++ % sets[w].length], s = txSpec(a, randomUUID(), { transactedOn: '2026-12-27', description: `${tag} ${n}`, amount: 1000 + n, txType: 'EXPENSE', category: 'Groceries', accountName: 'Cash' }, a.size)
      s.done = (rec, res) => { if (rec.outcome === 'ok') { ok.set(a.id, (ok.get(a.id) ?? 0) + 1); ids.add(JSON.parse(res.body).transaction.id) } }
      return s
    } })
    await sleep(300); r.resources = mon.window(r.wall0, r.wall1)
    const after = state(), bad = diffCheck(before, after, new Map([...ok].map(([id, n]) => [id, { tx: n, lv: n, ev: n }]))), rows = sql(`SELECT count(*) AS n FROM transactions WHERE description LIKE '${tag} %'`)[0].n
    out.push({ ...r, dbRows: rows, uniqueIds: ids.size, bad })
    say(`W1 동시 ${c} ${rep}회: 시도 ${r.attempted} 정상 ${r.outcomes.ok} DB ${rows} RPS ${r.rps} p50 ${r.latency.p50} p95 ${r.latency.p95} p99 ${r.latency.p99} 최대 ${r.latency.max}ms CPU ${JSON.stringify(r.resources.cpuCores)} 정합성 ${bad.length ? '불일치' : '일치'}`)
    if (r.stopped || !r.consistent || rows !== r.outcomes.ok || ids.size !== rows || bad.length) await stop(`W1 ${r.stopped ?? '정합성 불일치'}`, out, mon)
    await sleep(3000)
  }
  save('results/w1.json', { out, statements: statementDiff(sqlBefore, statements()) }); await mon.stop(); process.exit(0)
}
if (phase === 'backlog') {
  const pids = guard('app', true), mon = monitor(pids, { events: true }), first = sql('SELECT max(id) AS id FROM outbox_events')[0].id, before = statements(), a = open(), t0 = Date.now(), line = []
  while (Date.now() - t0 < 120000) { line.push({ t: Date.now(), ...open() }); await sleep(5000) }
  const t1 = Date.now(), b = open(), done = sql(`SELECT event_type AS type, count(*) AS n, round(avg(extract(epoch FROM published_at - created_at))) AS "avgAgeSec" FROM outbox_events WHERE status = 'PUBLISHED' AND published_at BETWEEN to_timestamp(${t0 / 1000}) AND to_timestamp(${t1 / 1000}) GROUP BY 1`)
  const n = done.reduce((s, x) => s + x.n, 0)
  save('results/backlog.json', { startOpen: a, endOpen: b, seconds: (t1 - t0) / 1000, done, perSecond: round(n / ((t1 - t0) / 1000), 2), line, firstMaxEvent: first, resources: mon.window(t0, t1), statements: statementDiff(before, statements()) })
  say(`대기 ${a.open} → ${b.open}건, ${Math.round((t1 - t0) / 1000)}초 동안 처리 ${n}건(${round(n / ((t1 - t0) / 1000), 2)}건/초), DEAD ${b.dead}, 최대 재시도 ${b.retry}`); await mon.stop(); process.exit(0)
}
console.error('알 수 없는 단계'); process.exit(2)
