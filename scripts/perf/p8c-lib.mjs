// P8-C 부하 도구 본체. Node 내장 기능만 쓴다. 요청을 다시 보내지 않고, 모든 시도를 한 줄씩 남긴다.
import http from 'node:http'
import os from 'node:os'
import { gzipSync } from 'node:zlib'
import { writeFileSync } from 'node:fs'
import { monitorEventLoopDelay } from 'node:perf_hooks'

export const sleep = ms => new Promise(r => setTimeout(r, ms))
export const round = (v, d = 1) => v == null || Number.isNaN(v) ? null : Math.round(v * 10 ** d) / 10 ** d

/** 순위 방식 백분위: 정렬한 값의 ceil(p*n)번째 */
export function percentile(sorted, p) {
  return sorted.length ? sorted[Math.max(0, Math.ceil(p * sorted.length) - 1)] : null
}

export function latencyStats(values) {
  const s = [...values].sort((a, b) => a - b)
  return {
    n: s.length, mean: round(s.reduce((a, b) => a + b, 0) / s.length, 2), p50: round(percentile(s, 0.5), 2),
    p95: round(percentile(s, 0.95), 2), p99: round(percentile(s, 0.99), 2), max: round(s.at(-1) ?? null, 2),
    p99Reference: s.length < 1000,   // 표본 1,000건 미만의 p99는 참고값
  }
}

/** 요청 하나를 한 번만 보낸다. 결과는 http(응답을 끝까지 받음) / timeout / network 중 하나다. */
export function send(agent, base, spec, timeoutMs) {
  return new Promise(resolve => {
    const t0 = performance.now()
    let done = false, timer = null
    const finish = o => {
      if (done) return
      done = true
      clearTimeout(timer)
      resolve({ start: t0, ms: performance.now() - t0, ...o })
    }
    const headers = { ...spec.headers }
    if (spec.body != null) headers['Content-Length'] = Buffer.byteLength(spec.body)
    const req = http.request({ host: base.hostname, port: base.port, agent, method: spec.method ?? 'GET', path: spec.path, headers }, res => {
      const chunks = []
      res.on('data', c => chunks.push(c))
      res.on('end', () => finish(res.complete ? { kind: 'http', status: res.statusCode, headers: res.headers, body: Buffer.concat(chunks) } : { kind: 'network', error: 'INCOMPLETE' }))
      res.on('error', e => finish({ kind: 'network', error: e.code ?? e.name }))
      res.on('close', () => finish({ kind: 'network', error: 'CLOSED' }))
    })
    req.on('error', e => finish({ kind: 'network', error: e.code ?? e.name }))
    timer = setTimeout(() => { finish({ kind: 'timeout' }); req.destroy() }, timeoutMs)
    req.end(spec.body ?? undefined)
  })
}

/**
 * 응답 하나를 분류한다.
 * ok: 기대한 상태 코드 + 본문 계약 일치 / contract: 상태는 맞지만 본문이 다름 / status: 예상 밖 상태 코드 / timeout / network / tool: 도구 오류
 */
export function classify(spec, r) {
  if (r.kind !== 'http') return { outcome: r.kind, reason: r.error ?? null }
  if (!(spec.expect ?? [200]).includes(r.status)) {
    let code = null
    try { code = JSON.parse(r.body.toString('utf8')).code ?? null } catch { /* 본문이 JSON이 아니면 코드 없음 */ }
    return { outcome: 'status', reason: code }
  }
  let json
  try { json = JSON.parse(r.body.toString('utf8')) } catch { return { outcome: 'contract', reason: 'NOT_JSON' } }
  try {
    const c = spec.check(json, r)
    return c.ok ? { outcome: 'ok', tag: c.tag ?? null } : { outcome: 'contract', reason: c.reason, tag: c.tag ?? null }
  } catch (e) {
    return { outcome: 'tool', reason: `${e.name}: ${e.message}` }
  }
}

const cpuTotals = () => os.cpus().reduce((a, c) => { const t = c.times, busy = t.user + t.sys + t.irq; return [a[0] + busy, a[1] + busy + t.idle + t.nice] }, [0, 0])

/**
 * 동시 요청 concurrency개를 durationMs 동안 유지한다. 작업자는 앞 응답을 받자마자 다음 요청을 보낸다.
 * 시간이 끝나면 새 요청을 시작하지 않고 진행 중인 요청의 응답은 끝까지 받는다(모두 집계).
 * next(workerId, n)이 요청 명세를 만든다. stopOnUnexpected면 예상 밖 결과가 나온 즉시 새 요청을 멈춘다.
 */
export async function runLoad({ base, concurrency, durationMs, next, timeoutMs = 30000, stopOnUnexpected = true, rawFile = null, label = '' }) {
  const agent = new http.Agent({ keepAlive: true, maxSockets: concurrency })
  const url = new URL(base), records = []
  let attempted = 0, stopped = null
  const loop = monitorEventLoopDelay({ resolution: 10 }), cpu0 = process.cpuUsage(), sys0 = cpuTotals()
  loop.enable()
  const wall0 = Date.now(), t0 = performance.now(), end = t0 + durationMs
  const worker = async w => {
    while (!stopped && performance.now() < end) {
      const n = attempted++
      let spec, rec
      try {
        spec = next(w, n)
        const r = await send(agent, url, spec, timeoutMs), c = classify(spec, r)
        rec = { start: r.start - t0, ms: r.ms, status: r.status ?? 0, bytes: r.body?.length ?? 0, group: spec.group ?? '', tag: c.tag ?? '', outcome: c.outcome, reason: c.reason ?? '' }
        spec.done?.(rec, r)
      } catch (e) {
        rec = { start: performance.now() - t0, ms: 0, status: 0, bytes: 0, group: spec?.group ?? '', tag: '', outcome: 'tool', reason: `${e.name}: ${e.message}` }
      }
      records.push(rec)
      if (rec.outcome === 'tool' || (stopOnUnexpected && rec.outcome !== 'ok')) stopped ??= `${rec.outcome} ${rec.status} ${rec.reason}`
    }
  }
  await Promise.all(Array.from({ length: concurrency }, (_, w) => worker(w)))
  const elapsedMs = performance.now() - t0
  loop.disable()
  const cpu = process.cpuUsage(cpu0), sys1 = cpuTotals()
  agent.destroy()
  if (rawFile) {
    writeFileSync(rawFile, gzipSync('start_ms,latency_ms,status,bytes,group,tag,outcome,reason\n' + records.map(r =>
      [r.start.toFixed(2), r.ms.toFixed(3), r.status, r.bytes, r.group, r.tag, r.outcome, String(r.reason).replace(/[,\r\n]/g, ' ')].join(',')).join('\n') + '\n'), { flag: 'wx' })
  }
  const out = summarize(records, durationMs, attempted)
  return Object.assign(out, {
    label, concurrency, startedAt: new Date(wall0).toISOString(), wall0, wall1: wall0 + elapsedMs, elapsedMs: round(elapsedMs), stopped,
    tool: { cpuCores: round((cpu.user + cpu.system) / 1000 / elapsedMs, 2), loopDelayP99Ms: round(loop.percentile(99) / 1e6, 1), rssMb: round(process.memoryUsage().rss / 1048576, 0) },
    systemCpuPct: round(100 * (sys1[0] - sys0[0]) / (sys1[1] - sys0[1]), 0),
  })
}

export function summarize(records, durationMs, attempted) {
  const count = f => records.reduce((m, r) => { const k = f(r); if (k !== '') m[k] = (m[k] ?? 0) + 1; return m }, {})
  const by = { ok: 0, contract: 0, status: 0, timeout: 0, network: 0, tool: 0, ...count(r => r.outcome) }
  const http = records.filter(r => ['ok', 'contract', 'status'].includes(r.outcome)), sum = Object.values(by).reduce((a, b) => a + b, 0)
  const groups = {}
  for (const g of new Set(http.map(r => r.group))) if (g) groups[g] = latencyStats(http.filter(r => r.group === g).map(r => r.ms))
  const tags = {}
  for (const g of new Set(http.map(r => r.tag))) if (g) tags[g] = latencyStats(http.filter(r => r.tag === g).map(r => r.ms))
  return {
    attempted, completed: http.length, outcomes: by, consistent: sum === attempted && records.length === attempted,
    statuses: count(r => r.status ? String(r.status) : ''), reasons: count(r => r.outcome === 'ok' ? '' : `${r.outcome}/${r.status}/${r.reason}`),
    latency: latencyStats(http.map(r => r.ms)), rps: round(http.filter(r => r.start + r.ms <= durationMs).length / (durationMs / 1000), 1),
    unexpectedPct: attempted ? round(100 * (attempted - by.ok) / attempted, 3) : 0, okLate: http.filter(r => r.start + r.ms > durationMs).length,
    avgBytes: http.length ? Math.round(http.reduce((a, r) => a + r.bytes, 0) / http.length) : 0, tags, groups,
  }
}
