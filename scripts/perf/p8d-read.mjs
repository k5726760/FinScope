// P8-D D2 측정(p8d-perf 전용). 사용법: P8D_VARIANT=d1|d1d2 node p8d-read.mjs
// 소비 요약(최근 6개월)을 P8-C와 같은 요청 비율로 동시 10, 100에서 30초씩 3회 잰 뒤, 비교용 응답 전체를 저장한다.
import { createHash } from 'node:crypto'
import { runLoad, sleep } from './p8c-lib.mjs'
import { ACCOUNTS, BASE, EV, VARIANT, guard, login, monitor, requireTokens, save, say, sql, statementDiff, statements } from './p8d-env.mjs'

const LEVELS = [10, 100], REPS = 3, SECONDS = 30, WARM = 30, pids = guard('app')
const by = k => ACCOUNTS.filter(a => a.size === k), PATTERN = ['O', 'S', 'O', 'M', 'O', 'L', 'O', 'S', 'O', 'M'], others = by('O')
const pick = n => { const k = PATTERN[n % 10]; return k === 'O' ? others[(Math.floor(n / 10) * 5 + Math.floor(n % 10 / 2)) % others.length] : by(k)[0] }
const hash = o => createHash('md5').update(JSON.stringify(o)).digest('hex')
// 기대 합계는 API가 아니라 DB에서 따로 읽는다.
for (const x of sql(`SELECT user_id, sum(amount_krw) FILTER (WHERE tx_type = 'EXPENSE') AS spent, sum(amount_krw) FILTER (WHERE tx_type = 'INCOME') AS income FROM transactions t WHERE user_id IN (${ACCOUNTS.map(a => a.id)}) AND deleted_at IS NULL AND NOT is_excluded AND entry_kind = 'NORMAL' AND transacted_on BETWEEN date '2026-07-01' AND date '2026-12-29' GROUP BY 1`)) Object.assign(ACCOUNTS.find(a => a.id === x.user_id), { spent: Number(x.spent), income: Number(x.income ?? 0) })
const check = a => j => { const h = hash({ ...j, computedAt: 0 }); a.h ??= h; return j.monthlyTrend?.length === 6 && j.analysisPending === false && Number.isInteger(j.observedDays) && j.totalSpent === a.spent && j.incomeTotal === a.income && a.h === h ? { ok: true } : { ok: false, reason: 'SUMMARY' } }
const next = (w, n) => { const a = pick(n); return { path: '/api/v1/me/spending/summary?period=LAST_6_MONTHS', headers: a.auth, group: a.size, check: check(a) } }
await login(ACCOUNTS); requireTokens(ACCOUNTS, 10 * 60000)
const mon = monitor(pids), stop = async (m, d) => { say(`중단: ${m}`); save(`results/halt-read-${VARIANT}-${Date.now()}.json`, d); await mon.stop(); process.exit(3) }
const run = async (label, o) => {
  const r = await runLoad({ base: BASE, next, label, ...o }); await sleep(300)
  r.resources = mon.window(r.wall0, r.wall1)
  if (r.stopped || !r.consistent || r.outcomes.ok !== r.attempted) await stop('오류 또는 집계 불일치', r)
  return r
}
const results = [{ ...(await run('준비', { concurrency: 10, durationMs: WARM * 1000 })), warmup: true }]; await sleep(5000)
const sqlStats = {}
for (const c of LEVELS) {
  const s0 = statements()
  for (let i = 1; i <= REPS; i++) {
    const r = await run(`${i}회`, { concurrency: c, durationMs: SECONDS * 1000, rawFile: `${EV}/raw/summary-${VARIANT}-c${c}-r${i}.csv.gz` })
    results.push(r); say(`${VARIANT} 동시 ${c} ${i}회: 시도 ${r.attempted} 정상 ${r.outcomes.ok} RPS ${r.rps} 평균 ${r.latency.mean ?? r.latency.avg} p50 ${r.latency.p50} p95 ${r.latency.p95} p99 ${r.latency.p99} CPU ${JSON.stringify(r.resources.cpuCores)} 시스템 ${r.systemCpuPct}% DB ${r.resources.db?.connMax}/${r.resources.db?.activeAvg}`); await sleep(5000)
  }
  sqlStats[c] = statementDiff(s0, statements())
}
await mon.stop(); save(`results/summary-${VARIANT}.json`, { variant: VARIANT, levels: LEVELS, seconds: SECONDS, reps: REPS, results, statements: sqlStats })
const { default: http } = await import('node:http'), { send } = await import('./p8c-lib.mjs'), out = {}
const strip = o => JSON.parse(JSON.stringify(o, (k, v) => k === 'computedAt' || k === 'generatedAt' ? undefined : v))
for (const a of ACCOUNTS) for (const p of ['THIS_MONTH', 'LAST_MONTH', 'LAST_3_MONTHS', 'LAST_6_MONTHS'].map(x => `spending/summary?period=${x}`).concat('forecast', 'runway')) {
  const r = await send(new http.Agent(), new URL(BASE), { method: 'GET', path: `/api/v1/me/${p}`, headers: a.auth }, 30000)
  if (r.status !== 200) { say(`중단: ${a.name} ${p} ${r.status}`); process.exit(3) }
  out[`${a.name} ${p}`] = strip(JSON.parse(r.body))
}
save(`results/responses-${VARIANT}.json`, out); guard('app'); say(`응답 ${Object.keys(out).length}건 저장, 끝`)
