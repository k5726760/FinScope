// 측정 스크립트 공용: 보호 검사, 전용 DB 조회, 계정과 토큰, 자원 수집.
import { spawn, spawnSync } from 'node:child_process'
import { readFileSync, writeFileSync, existsSync } from 'node:fs'
import { randomBytes } from 'node:crypto'
import http from 'node:http'
import { send, sleep, round } from './p8c-lib.mjs'

export const BASE = 'http://127.0.0.1:8080', EV = 'D:/soloProject/test-evidence/p8d-20261229', PERF = 'D:/soloProject-verify/p8d-perf'
export const kst = (d = new Date()) => new Date(d.getTime() + 9 * 3600e3).toISOString().slice(11, 19)
export const say = m => console.log(`[${kst()}] ${m}`)
export const save = (name, data) => writeFileSync(`${EV}/${name}`, JSON.stringify(data, null, 1), { flag: 'wx' })
const PG = ['-X', '-w', '-At', '-v', 'ON_ERROR_STOP=1', '-h', '127.0.0.1', '-p', '5432', '-U', 'soloproject_manual', '-d', 'soloproject_manual']
const pgEnv = { ...process.env, PGPASSFILE: `${PERF}/secrets/pgpass.conf`, PGCLIENTENCODING: 'UTF8', PGAPPNAME: 'p8d-tool' }
const PSQL = 'C:/Program Files/PostgreSQL/16/bin/psql.exe'

/** SQL 결과를 JSON으로 받는다. 비밀번호는 전용 파일에서 psql이 읽는다. */
export function sql(q) {
  const r = spawnSync(PSQL, PG, { input: `SELECT coalesce(json_agg(q), '[]') FROM (${q}) q;\n`, encoding: 'utf8', env: pgEnv, maxBuffer: 1 << 28 })
  if (r.status !== 0) throw new Error(`SQL 실패: ${r.stderr.slice(0, 300)}`)
  return JSON.parse(r.stdout)
}
export function exec(q) {
  const r = spawnSync(PSQL, PG, { input: q, encoding: 'utf8', env: pgEnv })
  if (r.status !== 0) throw new Error(`SQL 실패: ${r.stderr.slice(0, 300)}`)
  return r.stdout.trim()
}
export const VARIANT = process.env.P8D_VARIANT
if (!['before', 'd1', 'd1d2'].includes(VARIANT)) throw new Error('P8D_VARIANT가 필요합니다')
export function guard(stage, allowPending = false) {
  const r = spawnSync('pwsh', ['-NoProfile', '-File', 'D:/soloProject/scripts/perf/p8d-guard.ps1', '-Stage', stage, '-Variant', VARIANT, ...(allowPending ? ['-AllowPending'] : [])], { encoding: 'utf8' })
  console.log(r.stdout.trim())
  if (r.status !== 0) { console.error('보호 검사 실패. 아무 요청도 보내지 않았습니다.'); process.exit(1) }
  const m = r.stdout.match(/PIDS app=(\d+) python=(\d+)/)
  return { text: r.stdout, app: m && Number(m[1]), python: m && Number(m[2]) }
}
/** 측정 계정 30개: S, M, L과 일반 27개. size는 거래 수 구분 */
export const ACCOUNTS = [['s', 1], ['m', 2], ['l', 3], ...Array.from({ length: 27 }, (_, i) => [`o${String(i + 1).padStart(3, '0')}`, i + 4])]
  .map(([name, id]) => ({ name, id, email: `${name}@p8.perf.test`, size: name[0].toUpperCase() }))

const loadPassword = () => readFileSync(`${PERF}/secrets/load.env`, 'utf8').trim().split('=')[1]
const post = (path, body) => { const agent = new http.Agent(); return send(agent, new URL(BASE), { method: 'POST', path, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }, 30000) }

/** 실제 가입 API로 합성 계정 하나를 만들고 그 해시를 측정 계정 30개에 복사한다(전용 DB 안에서만). */
export async function prepareAccounts() {
  if (existsSync(`${PERF}/secrets/load.env`)) throw new Error('계정 준비를 이미 했습니다')
  const pw = randomBytes(8).toString('hex') + 'Aa1!'
  writeFileSync(`${PERF}/secrets/load.env`, `LOAD_PASSWORD=${pw}\n`, { flag: 'wx' })
  const r = await post('/api/v1/auth/signup', { email: 'login-source@p8.perf.test', password: pw })
  if (r.status !== 201) throw new Error(`가입 실패: ${r.kind} ${r.status}`)
  const ids = ACCOUNTS.map(a => a.id), names = ACCOUNTS.map(a => `'${a.email}'`)
  const out = exec(`BEGIN; UPDATE users SET password_hash = (SELECT password_hash FROM users WHERE email = 'login-source@p8.perf.test') WHERE id IN (${ids}) AND email IN (${names}) AND password_hash = 'not-a-login';
DO $$ BEGIN IF (SELECT count(*) FROM users WHERE id IN (${ids}) AND password_hash = (SELECT password_hash FROM users WHERE email = 'login-source@p8.perf.test')) <> 30 THEN RAISE EXCEPTION '30명이 아님'; END IF; END $$; COMMIT;`)
  return { signupStatus: r.status, out }
}
/** 요청 제한(IP당 1분 10회)을 지키며 로그인한다. 토큰은 메모리에만 둔다. */
export async function login(accounts) {
  const pw = loadPassword(), t0 = Date.now()
  for (let i = 0; i < accounts.length; i++) {
    if (i && i % 10 === 0) await sleep(61000)
    const r = await post('/api/v1/auth/login', { email: accounts[i].email, password: pw })
    if (r.status !== 200) throw new Error(`로그인 실패: ${accounts[i].name} ${r.kind} ${r.status}`)
    const token = JSON.parse(r.body).accessToken, claims = JSON.parse(Buffer.from(token.split('.')[1], 'base64url'))
    if (String(claims.sub) !== String(accounts[i].id)) throw new Error('토큰의 회원 번호가 다릅니다')
    accounts[i].exp = claims.exp * 1000
    accounts[i].auth = { Authorization: `Bearer ${token}` }
  }
  say(`로그인 ${accounts.length}개 완료, ${Math.round((Date.now() - t0) / 1000)}초(측정에서 제외)`)
}
export function requireTokens(accounts, aheadMs) {
  if (accounts.some(a => a.exp < Date.now() + aheadMs)) throw new Error('토큰 유효 시간이 모자랍니다. 측정을 시작하지 않습니다.')
}

/** 프로세스 CPU·메모리와 DB 연결 상태를 2초마다 남긴다. 자식 프로세스 2개를 계속 쓰므로 매번 새로 띄우지 않는다. */
export function monitor(pids, { events = false } = {}) {
  const samples = [], pend = { ps: [], db: [] }
  const ps = spawn('pwsh', ['-NoProfile', '-Command', `while ($null -ne [Console]::In.ReadLine()) { $o = foreach ($p in @(Get-Process -Id ${pids.app},${pids.python} -ErrorAction SilentlyContinue) + @(Get-Process postgres -ErrorAction SilentlyContinue)) { "$($p.Id):$($p.ProcessName):$([math]::Round($p.TotalProcessorTime.TotalSeconds,3)):$($p.WorkingSet64)" }; [Console]::Out.WriteLine($o -join ';'); [Console]::Out.Flush() }`], { stdio: ['pipe', 'pipe', 'ignore'] })
  const db = spawn(PSQL, PG, { stdio: ['pipe', 'pipe', 'ignore'], env: { ...pgEnv, PGAPPNAME: 'p8d-mon' } })
  const lines = (stream, key) => { let buf = ''; stream.on('data', d => { buf += d; let i; while ((i = buf.indexOf('\n')) >= 0) { const s = pend[key].shift(); if (s) s[key] = buf.slice(0, i).trim(); buf = buf.slice(i + 1) } }) }
  lines(ps.stdout, 'ps'); lines(db.stdout, 'db')
  ps.stdin.on('error', () => {}); db.stdin.on('error', () => {})
  const q = `SELECT count(*), count(*) FILTER (WHERE state = 'active'), count(*) FILTER (WHERE state LIKE 'idle in%'), count(*) FILTER (WHERE wait_event_type = 'Lock'), count(*) FILTER (WHERE state = 'active' AND wait_event_type IN ('IO','LWLock')), ${events ? "(SELECT count(*) FROM outbox_events WHERE status IN ('PENDING','PROCESSING'))" : '0'} FROM pg_stat_activity WHERE datname = current_database() AND application_name NOT LIKE 'p8d-%' AND backend_type = 'client backend';\n`
  const tick = () => { const s = { t: Date.now() }; samples.push(s); pend.ps.push(s); pend.db.push(s); ps.stdin.write('x\n'); db.stdin.write(q) }
  tick(); const timer = setInterval(tick, 2000)
  return {
    samples,
    window(a, b) {
      const s = samples.filter(x => x.t >= a - 100 && x.t <= b + 100 && x.ps && x.db)
      if (s.length < 2) return { samples: s.length }
      const parse = x => new Map(x.ps.split(';').filter(Boolean).map(v => { const [id, name, cpu, ws] = v.split(':'); return [id, { kind: id === String(pids.app) ? 'java' : id === String(pids.python) ? 'python' : name, cpu: Number(cpu), ws: Number(ws) }] }))
      const cpu = {}, mem = {}
      let prev = parse(s[0])
      for (const x of s) {
        const cur = parse(x), m = {}
        for (const [id, p] of cur) { m[p.kind] = (m[p.kind] ?? 0) + p.ws; if (x !== s[0]) cpu[p.kind] = (cpu[p.kind] ?? 0) + Math.max(0, p.cpu - (prev.get(id)?.cpu ?? 0)) }
        for (const k in m) mem[k] = Math.max(mem[k] ?? 0, m[k])
        prev = cur
      }
      const sec = (s.at(-1).t - s[0].t) / 1000, d = s.map(x => x.db.split('|').map(Number)), col = i => d.map(r => r[i]), avg = v => round(v.reduce((a, c) => a + c, 0) / v.length, 1)
      for (const k in cpu) cpu[k] = round(cpu[k] / sec, 2)
      for (const k in mem) mem[k] = round(mem[k] / 1048576, 0)
      return { samples: s.length, cpuCores: cpu, memMaxMb: mem, db: { connMax: Math.max(...col(0)), activeAvg: avg(col(1)), activeMax: Math.max(...col(1)), idleInTxMax: Math.max(...col(2)), lockWaitMax: Math.max(...col(3)), ioLwAvg: avg(col(4)), eventsFirst: d[0][5], eventsLast: d.at(-1)[5] } }
    },
    async stop() { clearInterval(timer); ps.stdin.end(); db.stdin.end(); await Promise.all([ps, db].map(c => c.exitCode !== null ? null : new Promise(r => c.on('exit', r)))) },
  }
}
/** 앱이 실제로 실행한 SQL의 누적 통계(같은 DB 계정의 것만 보인다). 도구가 보낸 문장은 뒤에서 이름으로 뺀다. */
export const statements = () => sql(`SELECT queryid::text AS id, query, calls, round(total_exec_time::numeric, 3) AS ms, rows, shared_blks_hit AS hit, shared_blks_read AS read FROM pg_stat_statements WHERE dbid = (SELECT oid FROM pg_database WHERE datname = current_database())`)
export function statementDiff(a, b) {
  const m = new Map(a.map(x => [x.id, x]))
  return b.map(x => { const p = m.get(x.id) ?? { calls: 0, ms: 0, rows: 0, hit: 0, read: 0 }; return { id: x.id, calls: x.calls - p.calls, ms: round(x.ms - p.ms, 1), meanMs: null, rows: x.rows - p.rows, hit: x.hit - p.hit, read: x.read - p.read, query: x.query } })
    .filter(x => x.calls > 0 && !/pg_stat_|json_agg/.test(x.query)).map(x => ({ ...x, meanMs: round(x.ms / x.calls, 4) })).sort((x, y) => y.ms - x.ms)
}
