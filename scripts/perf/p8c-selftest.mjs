// 부하 도구 자체 시험. 응답 시간과 결과를 아는 가짜 서버(127.0.0.1, 빈 포트)만 쓴다. 하나라도 틀리면 종료 코드 1.
import http from 'node:http'
import { readFileSync, mkdtempSync } from 'node:fs'
import { gunzipSync } from 'node:zlib'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { runLoad, latencyStats, sleep } from './p8c-lib.mjs'

let bad = 0
const check = (name, ok, detail = '') => { if (!ok) bad++; console.log(`${ok ? 'OK' : 'NG'} ${name}${detail === '' ? '' : ' : ' + detail}`) }
const seen = new Map(), hits = {}
let inflight = 0, maxInflight = 0, sockets = 0
const SOURCES = ['ANALYTICS', 'ANALYTICS', 'SNAPSHOT', 'SIMPLE_AVERAGE']
const server = http.createServer((req, res) => {
  const u = new URL(req.url, 'http://x'), p = u.pathname, n = Number(u.searchParams.get('n')), key = p + n
  seen.set(key, (seen.get(key) ?? 0) + 1); hits[p] = (hits[p] ?? 0) + 1
  inflight++; maxInflight = Math.max(maxInflight, inflight)
  res.on('close', () => inflight--)
  const json = (status, body) => { res.writeHead(status, { 'Content-Type': 'application/json' }); res.end(JSON.stringify(body)) }
  const delay = p === '/slow' ? 1500 : p === '/mix' && n % 10 === 9 ? 300 : p === '/fast' ? 0 : 60
  setTimeout(() => {
    if (p === '/reset' && n % 5 === 4) return req.socket.destroy()
    if (p === '/cut' && n % 5 === 4) { res.writeHead(200, { 'Content-Length': 1000 }); res.write('{"value":'); return setTimeout(() => req.socket.destroy(), 20) }
    if (p === '/status' && n % 4 === 3) return json(500, { code: 'INTERNAL_ERROR' })
    if (p === '/wrong' && n % 4 === 3) return json(200, { value: 'x' })
    if (p === '/text' && n % 4 === 3) { res.writeHead(200); return res.end('<html>') }
    json(200, { value: n, source: SOURCES[n % 4] })
  }, delay)
})
server.on('connection', s => { sockets++; s.on('close', () => sockets--) })
await new Promise(r => server.listen(0, '127.0.0.1', r))
const base = `http://127.0.0.1:${server.address().port}`
const spec = path => (w, n) => ({ path: `${path}?n=${n}`, group: `g${n % 2}`, check: j => ({ ok: j.value === n, reason: 'VALUE', tag: j.source }) })
const load = (path, o = {}) => runLoad({ base, concurrency: 5, durationMs: 1000, next: spec(path), stopOnUnexpected: false, ...o })
const reset = () => { maxInflight = 0 }

// 1. 백분위 계산: 정답을 아는 1~1000
const known = latencyStats(Array.from({ length: 1000 }, (_, i) => 1000 - i))
check('백분위 계산', known.p50 === 500 && known.p95 === 950 && known.p99 === 990 && known.max === 1000 && known.mean === 500.5, JSON.stringify(known))
check('표본이 적으면 p99 참고값 표시', !known.p99Reference && latencyStats([1, 2]).p99Reference)

// 2. 준비 구간과 측정 구간 분리, 요청 수, 동시 요청 제한, 응답 시간 범위
reset()
const warm = await load('/mix', { durationMs: 700, concurrency: 10 }), warmHits = hits['/mix']
const mix = await load('/mix', { durationMs: 4000, concurrency: 10 })
check('준비 구간과 측정 구간 분리', warm.attempted === warmHits && mix.attempted === hits['/mix'] - warmHits, `준비 ${warm.attempted}, 측정 ${mix.attempted}, 서버 합계 ${hits['/mix']}`)
check('동시 요청 수가 정확히 10', maxInflight === 10, maxInflight)
check('p50은 60ms 응답, p95와 p99는 300ms 응답', mix.latency.p50 >= 55 && mix.latency.p50 < 100 && mix.latency.p95 >= 295 && mix.latency.p95 < 350 && mix.latency.p99 < 400, JSON.stringify(mix.latency))
const ideal = 10 / ((60 * 0.9 + 300 * 0.1) / 1000)
check('RPS가 이론값의 80~102%', mix.rps > ideal * 0.8 && mix.rps < ideal * 1.02, `${mix.rps} / 이론 ${ideal.toFixed(1)}`)
check('모두 정상으로 집계', mix.outcomes.ok === mix.attempted && mix.consistent && mix.statuses[200] === mix.attempted)

// 3. 응답 출처별 집계
const src = await load('/tags', { durationMs: 1500 }), expect = SOURCES.reduce((m, s, i) => { for (let n = i; n < src.attempted; n += 4) m[s] = (m[s] ?? 0) + 1; return m }, {})
check('출처별 건수', Object.entries(expect).every(([k, v]) => src.tags[k]?.n === v), JSON.stringify(expect))

// 4. 예상 밖 상태, 본문 불일치, JSON 아님, 연결 끊김, 응답 중간 끊김, 연결 거부, 시간 초과
const quarter = a => Math.floor(a / 4), fifth = a => Math.floor(a / 5)
const st = await load('/status'); check('예상 밖 상태 코드', st.outcomes.status === quarter(st.attempted) && st.statuses[500] === st.outcomes.status && st.reasons['status/500/INTERNAL_ERROR'] === st.outcomes.status && st.consistent, JSON.stringify(st.outcomes))
const wr = await load('/wrong'); check('200이지만 본문이 다르면 실패', wr.outcomes.contract === quarter(wr.attempted) && wr.consistent, JSON.stringify(wr.outcomes))
const tx = await load('/text'); check('200이지만 JSON이 아니면 실패', tx.outcomes.contract === quarter(tx.attempted) && tx.consistent, JSON.stringify(tx.reasons))
const rs = await load('/reset'); check('연결 끊김은 네트워크 실패', rs.outcomes.network === fifth(rs.attempted) && rs.completed === rs.attempted - rs.outcomes.network && rs.consistent, JSON.stringify(rs.reasons))
const ct = await load('/cut'); check('응답 중간 끊김은 네트워크 실패', ct.outcomes.network === fifth(ct.attempted) && ct.consistent, JSON.stringify(ct.reasons))
const dead = await runLoad({ base: 'http://127.0.0.1:1', concurrency: 1, durationMs: 200, next: spec('/x'), stopOnUnexpected: true })
check('연결 거부는 네트워크 실패이고 바로 멈춤', dead.outcomes.network === 1 && dead.attempted === 1 && !!dead.stopped, dead.stopped)
const slow = await load('/slow', { timeoutMs: 300, durationMs: 1000 })
check('시간 초과', slow.outcomes.timeout === slow.attempted && slow.attempted > 0 && slow.completed === 0 && slow.consistent, `${slow.outcomes.timeout}건`)

// 5. 종료할 때 진행 중 요청 정리
const tail = await load('/slow', { durationMs: 200 })
check('끝날 때 진행 중이던 요청도 끝까지 받아 집계', tail.attempted === 5 && tail.outcomes.ok === 5 && tail.rps === 0 && tail.okLate === 5, JSON.stringify({ attempted: tail.attempted, ok: tail.outcomes.ok, 측정시간안: tail.rps }))
await sleep(1700)
check('남은 요청과 연결 없음', inflight === 0 && sockets === 0, `요청 ${inflight}, 연결 ${sockets}`)

// 6. 도구 오류와 서버 실패 구분, 즉시 중단
const tool = await load('/tool', { next: (w, n) => ({ path: `/tool?n=${n}`, check: () => { throw new TypeError('시험용') } }) })
check('도구 오류는 따로 집계하고 멈춤', tool.outcomes.tool === tool.attempted && tool.attempted <= 5 && tool.outcomes.status === 0 && !!tool.stopped, tool.stopped)
const halt = await load('/status', { concurrency: 2, durationMs: 5000, stopOnUnexpected: true })
check('예상 밖 응답이 나오면 새 요청을 멈춤', halt.outcomes.status === 1 && halt.attempted <= 6 && halt.elapsedMs < 1000, `${halt.attempted}건, ${halt.elapsedMs}ms`)

// 7. 원본 기록과 요약 일치, 도구 처리 능력
const raw = join(mkdtempSync(join(tmpdir(), 'p8c-')), 'raw.csv.gz'), cap = await load('/fast', { concurrency: 100, durationMs: 3000, rawFile: raw })
check('원본 줄 수 = 시도 수', gunzipSync(readFileSync(raw)).toString().trim().split('\n').length - 1 === cap.attempted, cap.attempted)
check('동시 100에서 집계 일치', cap.outcomes.ok === cap.attempted && cap.consistent)
console.log(`참고 도구 처리 능력(가짜 서버와 같은 프로세스): ${cap.rps} RPS, p50 ${cap.latency.p50}ms, CPU ${cap.tool.cpuCores}코어, 이벤트 루프 지연 p99 ${cap.tool.loopDelayP99Ms}ms`)

// 8. 자동 재전송 없음: /status는 여러 번 돌려 번호가 겹치므로 한 번만 돌린 경로로 본다
const single = ['/tags', '/wrong', '/text', '/reset', '/cut', '/fast']
check('같은 요청을 다시 보내지 않음', [...seen].filter(([k]) => single.some(p => k.startsWith(p))).every(([, v]) => v === 1))
await new Promise(r => server.close(r))
console.log(bad ? `판정: 실패 ${bad}` : '판정: 자체 시험 통과')
process.exit(bad ? 1 : 0)
