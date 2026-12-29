// 조회 API 부하 측정. 사용법: p8c-read.mjs smoke | list,summary,profile | runway | deep
import { createHash } from 'node:crypto'
import { spawnSync } from 'node:child_process'
import { writeFileSync } from 'node:fs'
import { runLoad, round, sleep } from './p8c-lib.mjs'
import { ACCOUNTS, BASE, EV, guard, kst, login, monitor, requireTokens, save, say, sql, statementDiff, statements } from './p8c-env.mjs'

const arg = process.argv[2], LEVELS = [1, 10, 30, 50, 100], REPS = 3, SECONDS = 30, WARM = 30, stamp = kst().replaceAll(':', '')
const names = arg === 'smoke' ? ['list', 'summary', 'profile', 'runway'] : arg === 'deep' ? ['deep'] : arg.split(',')
if (names.some(n => !['list', 'summary', 'profile', 'runway', 'deep'].includes(n))) throw new Error('알 수 없는 API')
const pids = guard('app')

// 요청 10개마다 L 1, M 2, S 2, 일반 5. 일반 회원 27명은 돌아가며 쓴다.
const by = k => ACCOUNTS.filter(a => a.size === k), PATTERN = ['O', 'S', 'O', 'M', 'O', 'L', 'O', 'S', 'O', 'M'], others = by('O')
const pick = n => { const k = PATTERN[n % 10]; return k === 'O' ? others[(Math.floor(n / 10) * 5 + Math.floor(n % 10 / 2)) % others.length] : by(k)[0] }
const hash = o => createHash('md5').update(JSON.stringify(o)).digest('hex'), same = (a, b) => a.length === b.length && a.every((v, i) => v === b[i])
const TX_KEYS = 'id,transactedOn,description,amount,txType,entryKind,category,accountName,source,expenseType,classificationReason,isUserOverridden,isExcluded,exclusionReason,isAnomaly,anomalyScore,originalAmount,originalCurrency,editable,version'.split(',').sort()
const SUM_KEYS = 'period,from,to,today,totalSpent,fixedSpent,variableSpent,unclassifiedSpent,anomalySpent,anomalyCount,incomeTotal,netAmount,categories,monthlyTrend,observedDays,periodDays,analysisPending,analysisIntegrity,computedAt'.split(',').sort()
const need = (o, ks) => ks.every(k => k in o)

// 기대값은 API가 아니라 전용 DB에서 따로 읽는다.
const LIVE = `t.deleted_at IS NULL AND NOT t.is_excluded`
const ids = (a, offset, n) => sql(`SELECT id FROM transactions t WHERE user_id = ${a.id} AND ${LIVE} ORDER BY transacted_on DESC, id DESC OFFSET ${offset} LIMIT ${n}`).map(r => r.id)
const expected = {
  list() { for (const a of ACCOUNTS) { const v = ids(a, 0, 100); a.page1 = v.slice(0, 50); a.page2 = v.slice(50) } },
  summary() {
    const r = sql(`SELECT t.user_id, sum(amount_krw) FILTER (WHERE tx_type = 'EXPENSE') AS spent, sum(amount_krw) FILTER (WHERE tx_type = 'INCOME') AS income FROM transactions t WHERE user_id IN (${ACCOUNTS.map(a => a.id)}) AND ${LIVE} AND entry_kind = 'NORMAL' AND transacted_on BETWEEN date '2026-07-01' AND date '2026-12-28' GROUP BY 1`)
    for (const a of ACCOUNTS) { const x = r.find(v => v.user_id === a.id); a.spent = Number(x.spent); a.income = Number(x.income ?? 0) }
  },
  profile() {}, runway() {},
  deep() { const s = sql(`SELECT user_id, count(*) AS n FROM transactions t WHERE user_id IN (1,2,3) AND ${LIVE} GROUP BY 1`); for (const a of ACCOUNTS.slice(0, 3)) { const n = s.find(v => v.user_id === a.id).n, off = Math.floor(n * 0.93); const [c] = sql(`SELECT id, transacted_on::text AS d FROM transactions t WHERE user_id = ${a.id} AND ${LIVE} ORDER BY transacted_on DESC, id DESC OFFSET ${off - 1} LIMIT 1`); a.depth = off; a.deepCursor = Buffer.from(JSON.stringify({ k: [c.d, c.id] })).toString('base64url'); a.deepIds = ids(a, off, 50) } },
}
const listCheck = (a, want) => j => {
  if (!Array.isArray(j.items) || !same(j.items.map(i => i.id), want)) return { ok: false, reason: 'IDS' }
  if (!same(Object.keys(j.items[0]).sort(), TX_KEYS)) return { ok: false, reason: 'FIELDS' }
  return j.hasNext === true && typeof j.nextCursor === 'string' ? { ok: true } : { ok: false, reason: 'CURSOR' }
}
const constant = (a, slot, value) => { const h = hash(value); a[slot] ??= h; return a[slot] === h }
const next = {
  // 첫 페이지와 다음 페이지를 번갈아 보낸다. 다음 페이지 커서는 준비 단계에서 그 회원의 첫 페이지 응답으로 받은 값이다.
  list: (w, n) => { const a = pick(n >> 1), second = n % 2 === 1; return { path: `/api/v1/me/transactions${second ? `?cursor=${a.cursor}` : ''}`, headers: a.auth, group: `${a.size}-${second ? '다음' : '첫'}`, check: listCheck(a, second ? a.page2 : a.page1) } },
  summary: (w, n) => { const a = pick(n); return { path: '/api/v1/me/spending/summary?period=LAST_6_MONTHS', headers: a.auth, group: a.size, check: j => need(j, SUM_KEYS) && j.monthlyTrend.length === 6 && j.analysisPending === false && j.totalSpent === a.spent && j.incomeTotal === a.income && constant(a, 'sumHash', { ...j, computedAt: 0 }) ? { ok: true } : { ok: false, reason: 'SUMMARY' } } },
  profile: (w, n) => { const a = pick(n); return { path: '/api/v1/me/financial-profile', headers: a.auth, group: a.size, check: (j, r) => j.currentBalance === 5000000 && j.balanceAsOf === '2026-12-28' && j.payCycle === 'MONTHLY' && j.monthlyIncome === 3000000 && r.headers.etag === '"0"' && constant(a, 'proHash', j) ? { ok: true } : { ok: false, reason: 'PROFILE' } } },
  runway: (w, n) => {
    const a = pick(n)
    return { path: '/api/v1/me/runway', headers: a.auth, group: a.size, check: j => {
      const f = j.forecast, src = f?.source, tag = src === 'ANALYTICS' ? src : `${src}/${f?.fallbackReason}`
      const shape = need(j, ['status', 'netCashflow', 'minBalance', 'longTermMonthlyExpense', 'staleBalance']) && j.monthlyBalances?.length === 60 && j.startDate === '2026-12-29' && j.monthlyIncome === 3000000
      const quality = ['ANALYTICS', 'SNAPSHOT', 'SIMPLE_AVERAGE'].includes(src) && f.degraded === (src !== 'ANALYTICS') && (f.fallbackReason === null) === (src === 'ANALYTICS') && f.analysisIntegrity === 'OK'
      if (!shape || !quality) return { ok: false, reason: 'RUNWAY', tag }
      return constant(a, `run-${src}`, { ...j, forecast: { ...f, computedAt: 0, generatedAt: 0 } }) ? { ok: true, tag } : { ok: false, reason: 'VALUE_CHANGED', tag }
    } }
  },
  deep: size => (w, n) => { const a = by(size)[0]; return { path: `/api/v1/me/transactions?cursor=${a.deepCursor}`, headers: a.auth, group: `${size}-깊은 ${a.depth}건째`, check: listCheck(a, a.deepIds) } },
}
const line = r => `${r.label} 동시 ${r.concurrency}: 시도 ${r.attempted} 정상 ${r.outcomes.ok} RPS ${r.rps} p50 ${r.latency.p50} p95 ${r.latency.p95} p99 ${r.latency.p99} 최대 ${r.latency.max}ms${Object.keys(r.tags).length ? ' ' + JSON.stringify(Object.fromEntries(Object.entries(r.tags).map(([k, v]) => [k, v.n]))) : ''} CPU ${JSON.stringify(r.resources?.cpuCores ?? {})} 시스템 ${r.systemCpuPct}% DB ${r.resources?.db?.connMax ?? '-'}/${r.resources?.db?.activeMax ?? '-'}`
const halt = async (r, mon) => { save(`results/halt-${stamp}.json`, r); say(`중단: ${r.stopped} 집계 일치 ${r.consistent} ${JSON.stringify(r.reasons)}`); await mon.stop(); process.exit(3) }

const accounts = arg === 'deep' ? ACCOUNTS.slice(0, 3) : arg === 'smoke' ? [...ACCOUNTS.slice(0, 5)] : ACCOUNTS
if (arg === 'smoke') others.splice(2)
for (const n of names) expected[n]()
await login(accounts)
const mon = monitor(pids), run = async (name, o, label) => {
  const r = await runLoad({ base: BASE, next: next[name], label, ...o })
  await sleep(300)
  r.resources = mon.window(r.wall0, r.wall1)
  if (r.stopped || !r.consistent) await halt(r, mon)
  return r
}
if (names.includes('list')) for (const a of accounts) {   // 다음 페이지 커서를 실제 첫 페이지 응답에서 받는다
  await run('list', { concurrency: 1, durationMs: 5, next: () => ({ path: '/api/v1/me/transactions', headers: a.auth, check: j => { a.cursor = j.nextCursor; return listCheck(a, a.page1)(j) } }) }, '커서 준비')
}
if (arg === 'smoke') {
  for (const n of names) say(line(await run(n, { concurrency: 2, durationMs: 3000 }, n)))
  await mon.stop(); say('계약 확인 통과'); process.exit(0)
}
if (arg === 'deep') {
  const out = []
  for (const size of ['S', 'M', 'L']) for (const c of [1, 10]) {
    await run('deep', { concurrency: c, durationMs: 2000, next: next.deep(size) }, '준비')
    for (let i = 1; i <= REPS; i++) { const r = await run('deep', { concurrency: c, durationMs: 8000, next: next.deep(size), rawFile: `${EV}/raw/deep-${size}-c${c}-r${i}.csv.gz` }, `deep-${size} ${i}회`); out.push(r); say(line(r)) }
  }
  save(`results/deep-${stamp}.json`, out); await mon.stop(); process.exit(0)
}

/** 대체 응답이 나온 뒤에는 서킷(30초)이 닫힐 때까지 기다리고, 한 건씩 보내 실시간 분석이 3번 연속 되는지 확인한다(측정 제외). */
async function settleRunway() {
  await sleep(35000)
  let streak = 0
  for (let i = 0; i < 10 && streak < 3; i++) { const r = await run('runway', { concurrency: 1, durationMs: 5 }, '서킷 확인'); streak = r.tags.ANALYTICS ? streak + 1 : 0 }
  if (streak < 3) { say('중단: 실시간 분석이 회복되지 않음'); await mon.stop(); process.exit(3) }
}
for (const name of names) {
  requireTokens(accounts, (WARM + LEVELS.length * REPS * (SECONDS + (name === 'runway' ? 45 : 5))) * 1000)
  const results = [], before = statements()
  say(`${name} 준비 ${WARM}초`)
  results.push({ ...(await run(name, { concurrency: 10, durationMs: WARM * 1000 }, `${name} 준비`)), warmup: true })
  if (name === 'runway') await settleRunway(); else await sleep(5000)
  let skip = null
  for (const c of LEVELS) {
    if (skip) { say(`${name} 동시 ${c} 건너뜀: ${skip}`); continue }
    for (let i = 1; i <= REPS; i++) {
      const r = await run(name, { concurrency: c, durationMs: SECONDS * 1000, rawFile: `${EV}/raw/${name}-c${c}-r${i}.csv.gz` }, `${name} ${i}회`)
      results.push(r); say(line(r))
      if (r.latency.p95 > 10000) skip = `동시 ${c}에서 p95 10초 초과`
      const degraded = Object.keys(r.tags).some(t => t !== 'ANALYTICS')
      if (name === 'runway' && degraded) await settleRunway(); else await sleep(5000)
    }
  }
  const after = statements()
  save(`results/${name}.json`, { api: name, levels: LEVELS, seconds: SECONDS, reps: REPS, mixPct: { L: 10, M: 20, S: 20, O: 50 }, accounts: accounts.length, results, statements: statementDiff(before, after) })
  if (!skip) {   // 진단: 측정과 별도로 동시 100에서 스레드 덤프 한 번
    const load = run(name, { concurrency: 100, durationMs: 6000 }, `${name} 진단`)
    await sleep(3000)
    const d = spawnSync('C:/Program Files/Eclipse Adoptium/jdk-21.0.13.10002-hotspot/bin/jcmd.exe', [String(pids.app), 'Thread.print'], { encoding: 'utf8', maxBuffer: 1 << 26 })
    writeFileSync(`${EV}/raw/threads-${name}-c100.txt`, d.stdout, { flag: 'wx' })
    await load
    if (name === 'runway') await settleRunway(); else await sleep(5000)
  }
}
writeFileSync(`${EV}/raw/monitor-${stamp}.json`, JSON.stringify(mon.samples), { flag: 'wx' })
await mon.stop(); guard('app'); say('조회 측정 끝')
