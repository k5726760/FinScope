// P8-D 측정(p8d-perf 전용). 사용법: P8D_VARIANT=before|d1|d1d2 node p8d-write.mjs prepare | pipeline | responses
// pipeline: 같은 시작 상태에서 1천 행 3명, 1만 행 3명을 한 건씩 올려 분석 갱신이 끝날 때까지 잰다. CSV는 회원 이름으로 고정되어 변형마다 같다.
import http from 'node:http'
import { randomUUID } from 'node:crypto'
import { classify, round, send, sleep } from './p8c-lib.mjs'
import { ACCOUNTS, BASE, VARIANT, guard, login, monitor, prepareAccounts, save, say, sql, statementDiff, statements } from './p8d-env.mjs'

const phase = process.argv[2], url = new URL(BASE)
const stop = async (msg, data, mon) => { say(`중단: ${msg}`); if (data) save(`results/halt-${phase}-${VARIANT}-${Date.now()}.json`, data); if (mon) await mon.stop(); process.exit(3) }
const rng = s => () => { s = s + 0x6D2B79F5 | 0; let t = Math.imul(s ^ s >>> 15, 1 | s); t = t + Math.imul(t ^ t >>> 7, 61 | t) ^ t; return ((t ^ t >>> 14) >>> 0) / 4294967296 }
/** P8-C W4와 같은 합성 CSV(가맹점 60개, 업종 2개, 매달 고정비 2건, 2026-12-28까지) */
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
  const b = `----p8d${randomUUID()}`
  const body = Buffer.concat([Buffer.from(`--${b}\r\nContent-Disposition: form-data; name="sourceType"\r\n\r\nDOMESTIC_CARD\r\n--${b}\r\nContent-Disposition: form-data; name="file"; filename="${name}.csv"\r\nContent-Type: text/csv\r\n\r\n`), file, Buffer.from(`\r\n--${b}--\r\n`)])
  const spec = { method: 'POST', path: '/api/v1/me/imports', headers: { ...a.auth, 'Content-Type': `multipart/form-data; boundary=${b}`, 'Idempotency-Key': randomUUID() }, body, expect: [202], check: j => ({ ok: Number.isInteger(j.importId) && j.status === 'PENDING' && j.duplicateOf === null, reason: 'BODY' }) }
  const r = await send(new http.Agent(), url, spec, 30000), c = classify(spec, r)
  return { acceptMs: round(r.ms, 1), status: r.status ?? 0, ...c, importId: c.outcome === 'ok' ? JSON.parse(r.body).importId : null }
}
const get = async (a, path, check) => { const spec = { path, headers: a.auth, check }, r = await send(new http.Agent(), url, spec, 30000), c = classify(spec, r); return { ...c, status: r.status, ms: r.ms, json: c.outcome === 'ok' ? JSON.parse(r.body) : null } }

if (phase === 'prepare') { guard('app'); say(JSON.stringify(await prepareAccounts())); process.exit(0) }

if (phase === 'pipeline') {
  const pids = guard('app'), pick = [[10, 1000], [11, 1000], [12, 1000], [13, 10000], [14, 10000], [15, 10000]].map(([n, rows]) => [ACCOUNTS.find(a => a.name === `o0${n}`), rows]), out = []
  await login(pick.map(p => p[0])); const mon = monitor(pids, { events: true })
  for (const [a, rows] of pick) {
    const file = csv(rows, `디${a.name}`, rows === 1000 ? '2026-01-01' : '2025-01-01'), [{ m: maxEvent }] = sql('SELECT max(id) AS m FROM outbox_events'), sql0 = statements(), t0 = Date.now(), u = await upload(a, file, `p8d-${a.name}`)
    if (u.outcome !== 'ok') await stop('업로드 접수 실패', u, mon)
    for (;;) {
      const [o] = sql(`SELECT (SELECT status FROM import_batches WHERE id = ${u.importId}) AS st, count(*) AS ev, count(*) FILTER (WHERE status IN ('PENDING','PROCESSING')) AS open, count(*) FILTER (WHERE status = 'DEAD') AS dead FROM outbox_events WHERE user_id = ${a.id} AND id > ${maxEvent}`)
      if (o.dead || o.st === 'FAILED') await stop('적재 실패 또는 DEAD', o, mon)
      if (o.st === 'COMPLETED' && o.ev === 3 && o.open === 0) break
      if (Date.now() - t0 > 5 * 60000) await stop('5분 초과', o, mon)
      await sleep(500)
    }
    const t1 = Date.now(), evs = sql(`SELECT id, event_type AS type, status, retry_count AS retry, created_at AS "createdAt", published_at AS "publishedAt" FROM outbox_events WHERE user_id = ${a.id} AND id > ${maxEvent} ORDER BY id`)
    const [b] = sql(`SELECT created_at AS "createdAt", started_at AS "startedAt", inserted_count AS inserted, skipped_duplicate_count AS skipped, failed_count AS failed FROM import_batches WHERE id = ${u.importId}`)
    const [v] = sql(`SELECT u.ledger_version = s.ledger_version AND u.analysis_version = s.analysis_version AND p.version = s.profile_version AS latest FROM users u JOIN financial_profiles p ON p.user_id = u.id LEFT JOIN monthly_pattern_snapshots s ON s.user_id = u.id AND s.target_month = date '2026-12-01' WHERE u.id = ${a.id}`)
    const g = await get(a, '/api/v1/me/runway', j => ({ ok: j.monthlyBalances?.length === 60 && j.forecast.source === 'ANALYTICS' && j.forecast.analysisIntegrity === 'OK', reason: 'RUNWAY' }))
    const done = Date.parse(evs.at(-1).publishedAt) - Date.parse(b.createdAt)
    out.push({ user: a.name, rows, importId: u.importId, acceptMs: u.acceptMs, batch: b, events: evs, analysisDoneMs: done, latest: v.latest, runway: g.outcome, resources: mon.window(t0, t1), statements: statementDiff(sql0, statements()).slice(0, 12) })
    say(`${VARIANT} ${a.name} ${rows}행: 접수 ${u.acceptMs}ms, 분석 갱신까지 ${done}ms, 이벤트 ${evs.length}건 재시도 ${Math.max(...evs.map(e => e.retry))}, 최신 스냅샷 ${v.latest}, 잔액 전망 ${g.outcome}`)
    if (b.inserted !== rows || b.skipped || b.failed || !v.latest || g.outcome !== 'ok' || evs.some(e => e.status !== 'PUBLISHED')) await stop('정합성 불일치', out, mon)
  }
  save(`results/pipeline-${VARIANT}.json`, out); await mon.stop(); process.exit(0)
}
if (phase === 'responses') {
  // 관측 일수를 쓰는 응답 전체를 변형끼리 비교하려고 저장한다(계산 시각만 뺀다). 회원 30명 × 기간 4종 + 예측 + 잔액 전망
  guard('app'); await login(ACCOUNTS); const out = {}
  const strip = o => JSON.parse(JSON.stringify(o, (k, v) => k === 'computedAt' || k === 'generatedAt' ? undefined : v))
  for (const a of ACCOUNTS) for (const p of ['spending/summary?period=THIS_MONTH', 'spending/summary?period=LAST_MONTH', 'spending/summary?period=LAST_3_MONTHS', 'spending/summary?period=LAST_6_MONTHS', 'forecast', 'runway']) {
    const g = await get(a, `/api/v1/me/${p}`, () => ({ ok: true })); if (g.outcome !== 'ok') await stop(`${a.name} ${p} ${g.outcome} ${g.status}`, null)
    out[`${a.name} ${p}`] = strip(g.json)
  }
  save(`results/responses-${VARIANT}.json`, out); say(`응답 ${Object.keys(out).length}건 저장`); process.exit(0)
}
console.error('알 수 없는 단계'); process.exit(2)
