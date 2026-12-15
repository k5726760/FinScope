// npm 오프라인 설치 사전 검사·안전 설치 (X13-B, 2026-12-14 사용자 승인). Node 기본 모듈만 쓴다(새 npm 의존성 없음).
// 실행 위치: frontend 폴더(package-lock.json이 있는 곳).
//   node ../scripts/check-npm-offline-cache.mjs            → 검사만. 필수 패키지가 npm 캐시에 하나라도 없으면 종료 코드 1
//   node ../scripts/check-npm-offline-cache.mjs --install  → 검사 통과 시에만: 기존 node_modules를 보존 폴더로 옮김 →
//        npm ci --offline --no-audit --no-fund → 성공하면 package-lock.json 불변 확인 후 보존 폴더 삭제,
//        실패하면 새 node_modules를 지우고 보존 폴더를 되돌림(종료 코드 1). 되돌리지 못하면 보존 폴더를 남기고 종료 코드 3.
// 외부 다운로드로 바꾸지 않는다(--offline 고정). package-lock.json을 고치지 않는다.
import { createHash } from 'node:crypto'
import { existsSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs'
import { homedir } from 'node:os'
import { join } from 'node:path'
import { spawnSync } from 'node:child_process'

const BACKUP = 'node_modules.verify-offline-backup.local' // frontend/.gitignore의 *.local로 Git 제외
const NPM_CI = 'npm ci --offline --no-audit --no-fund'
const log = (m) => console.log(`npm-offline: ${m}`)
const fail = (m, code = 1) => {
  console.error(`npm-offline: FAILED: ${m}`)
  process.exit(code)
}

const args = process.argv.slice(2)
if (args.some((a) => a !== '--install')) fail(`unknown argument(s): ${args.join(' ')} (usage: [--install])`, 2)
const install = args.includes('--install')

if (!existsSync('package-lock.json')) fail('package-lock.json not found in the current directory')
const lockBytes = readFileSync('package-lock.json')
const lockHash = createHash('sha256').update(lockBytes).digest('hex')
const lock = JSON.parse(lockBytes.toString('utf8'))
if (!lock.packages) fail('package-lock.json has no "packages" section (lockfileVersion >= 2 required)')

function npmCacheDir() {
  const fromEnv = process.env.npm_config_cache
  if (fromEnv) return fromEnv
  const r = spawnSync(process.platform === 'win32' ? 'npm.cmd config get cache' : 'npm config get cache', {
    shell: true,
    encoding: 'utf8',
  })
  const out = (r.stdout || '').trim()
  if (r.status === 0 && out) return out
  return process.platform === 'win32'
    ? join(process.env.LOCALAPPDATA || join(homedir(), 'AppData', 'Local'), 'npm-cache')
    : join(homedir(), '.npm')
}

// os·cpu 조건 ("!x" 부정 포함): 목록이 없으면 모든 플랫폼
function matches(list, value) {
  if (!Array.isArray(list) || list.length === 0) return true
  const neg = list.filter((x) => x.startsWith('!')).map((x) => x.slice(1))
  const pos = list.filter((x) => !x.startsWith('!'))
  if (neg.includes(value)) return false
  return pos.length === 0 || pos.includes(value)
}

const content = join(npmCacheDir(), '_cacache', 'content-v2')
function cached(integrity) {
  return integrity.split(/\s+/).some((entry) => {
    const dash = entry.indexOf('-')
    if (dash < 0) return false
    const algo = entry.slice(0, dash)
    const hex = Buffer.from(entry.slice(dash + 1), 'base64').toString('hex')
    return hex.length > 4 && existsSync(join(content, algo, hex.slice(0, 2), hex.slice(2, 4), hex.slice(4)))
  })
}

let required = 0
let requiredCached = 0
let optional = 0
const requiredMissing = []
const optionalMissing = []
const noIntegrity = []
for (const [path, meta] of Object.entries(lock.packages)) {
  if (!path || meta.link || meta.inBundle) continue
  if (!matches(meta.os, process.platform) || !matches(meta.cpu, process.arch)) continue
  const isOptional = meta.optional === true
  if (isOptional) optional++
  else required++
  if (!meta.integrity) {
    if (!isOptional) noIntegrity.push(path)
    continue
  }
  if (cached(meta.integrity)) {
    if (!isOptional) requiredCached++
  } else if (isOptional) {
    optionalMissing.push(`${path}@${meta.version}`)
  } else {
    requiredMissing.push(`${path}@${meta.version}`)
  }
}

log(`platform=${process.platform}/${process.arch} cache=${content}`)
log(`required ${requiredCached}/${required} cached, optional entries ${optional} (missing ${optionalMissing.length})`)
for (const m of optionalMissing) log(`  optional not cached (npm skips failed optional packages): ${m}`)
if (noIntegrity.length) fail(`required entries without integrity: ${noIntegrity.join(', ')}`)
if (requiredMissing.length) {
  for (const m of requiredMissing) console.error(`npm-offline:   required not cached: ${m}`)
  fail(`${requiredMissing.length} required package(s) are not in the npm cache; node_modules was not touched`)
}
log('cache check OK')
if (!install) process.exit(0)

// ---- 안전 설치 ----
if (existsSync(BACKUP)) fail(`${BACKUP} already exists (a previous run did not finish); resolve it manually`)
const hadModules = existsSync('node_modules')
if (hadModules) {
  renameSync('node_modules', BACKUP)
  log(`existing node_modules preserved as ${BACKUP}`)
}

function restore(reason) {
  try {
    if (existsSync('node_modules')) rmSync('node_modules', { recursive: true, force: true })
    if (hadModules) renameSync(BACKUP, 'node_modules')
  } catch (e) {
    fail(`${reason}; restoring node_modules FAILED (${e.code || e.name}). The previous install is kept in ${BACKUP}`, 3)
  }
  fail(`${reason}; previous node_modules restored`)
}

log(`running: ${NPM_CI}`)
const ci =
  process.platform === 'win32'
    ? spawnSync(NPM_CI.replace(/^npm /, 'npm.cmd '), { shell: true, stdio: 'inherit' })
    : spawnSync('npm', NPM_CI.split(' ').slice(1), { stdio: 'inherit' })
if (ci.status !== 0) restore(`${NPM_CI} exited with ${ci.status ?? ci.signal ?? ci.error?.code}`)

const after = createHash('sha256').update(readFileSync('package-lock.json')).digest('hex')
if (after !== lockHash) {
  writeFileSync('package-lock.json', lockBytes) // 원래 바이트로 되돌린다
  restore('package-lock.json changed during npm ci (original bytes written back)')
}

if (hadModules) rmSync(BACKUP, { recursive: true, force: true })
log(`npm ci --offline OK, package-lock.json sha256 unchanged (${lockHash.slice(0, 16)}…)`)
