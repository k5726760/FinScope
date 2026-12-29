// 앱(실행 JAR) 또는 Python 분석 서버를 전용 환경으로 켠다. 터미널 탭에서 실행하고 Ctrl+C로 정상 종료한다.
// 환경 변수는 물려받지 않고 새로 만든다(bootRunManual과 같은 허용 목록). 비밀값은 전용 폴더에서만 읽고 출력하지 않는다.
import { spawn, spawnSync } from 'node:child_process'
import { existsSync, mkdirSync, openSync, readFileSync, readdirSync, writeFileSync } from 'node:fs'
import { randomBytes } from 'node:crypto'
import { homedir } from 'node:os'
import { join } from 'node:path'

const [mode, variant, relay] = process.argv.slice(2)
if (!['app', 'py'].includes(mode) || !['before', 'd1', 'd1d2'].includes(variant) || (relay && relay !== 'relay')) { console.error('사용법: p8d-server.mjs app|py before|d1|d1d2 [relay]'); process.exit(2) }
const ROOT = 'D:/soloProject', BASE = 'D:/soloProject-verify/p8d-perf', envFile = `${BASE}/secrets/app.env`
const readEnv = f => Object.fromEntries(readFileSync(f, 'utf8').split(/\r?\n/).filter(Boolean).map(l => [l.slice(0, l.indexOf('=')), l.slice(l.indexOf('=') + 1)]))
const fail = m => { console.error(`중단: ${m}`); process.exit(1) }
if (!existsSync(envFile)) writeFileSync(envFile, `APP_JWT_SECRET=${randomBytes(48).toString('base64url')}\nANALYTICS_INTERNAL_TOKEN=${randomBytes(32).toString('base64url')}\n`, { flag: 'wx' })
const secret = readEnv(envFile), env = {}
for (const k of ['SystemRoot', 'windir', 'SystemDrive', 'PATH', 'PATHEXT', 'ComSpec', 'TEMP', 'TMP', 'USERPROFILE', 'USERNAME', 'COMPUTERNAME', 'LOCALAPPDATA', 'APPDATA', 'HOMEDRIVE', 'HOMEPATH', 'PROCESSOR_ARCHITECTURE', 'NUMBER_OF_PROCESSORS', 'OS', 'JAVA_HOME']) if (process.env[k]) env[k] = process.env[k]
env.ANALYTICS_INTERNAL_TOKEN = secret.ANALYTICS_INTERNAL_TOKEN

let cmd, args, cwd
if (mode === 'app') {
  const jar = `D:\\soloProject-verify\\p8d-perf\\builds\\${variant === 'd1d2' ? 'backend-d2' : 'backend-before'}.jar`, m = readEnv(`${BASE}/secrets/manual.env`)
  cwd = `${BASE}/run`
  mkdirSync(cwd, { recursive: true })
  if (readdirSync(cwd).length) fail('실행 폴더가 비어 있지 않습니다(설정 파일이 끼어들 수 있음)')
  const over = ['.spring-boot-devtools.properties', '.spring-boot-devtools.yml', '.spring-boot-devtools.yaml', '.config/spring-boot'].filter(f => existsSync(join(homedir(), f)))
  if (over.length) fail(`전역 덮어쓰기 설정이 있습니다: ${over}`)
  if (m.MANUAL_DB_URL !== 'jdbc:postgresql://127.0.0.1:5432/soloproject_manual' || m.MANUAL_DB_USERNAME !== 'soloproject_manual') fail('전용 환경 파일의 DB 대상이 다릅니다')
  const g = spawnSync('pwsh', ['-NoProfile', '-File', `${ROOT}/scripts/perf/p8d-guard.ps1`, '-Stage', 'db', '-AllowPending'], { encoding: 'utf8' })
  console.log(g.stdout)
  if (g.status !== 0) fail('기동 전 보호 검사 실패')
  env.APP_JWT_SECRET = secret.APP_JWT_SECRET
  env.ANALYTICS_BASE_URL = 'http://127.0.0.1:8000'
  env.SPRING_DATASOURCE_PASSWORD = m.MANUAL_DB_PASSWORD   // 명령줄에 드러나지 않게 환경 변수로만
  cmd = 'C:/Program Files/Eclipse Adoptium/jdk-21.0.13.10002-hotspot/bin/java.exe'
  args = ['-jar', jar, `--spring.datasource.url=${m.MANUAL_DB_URL}`, `--spring.datasource.username=${m.MANUAL_DB_USERNAME}`, '--spring.profiles.active=local', '--server.address=127.0.0.1',
    '--spring.flyway.clean-disabled=true', `--app.import.storage-dir=${m.MANUAL_IMPORT_STORAGE_DIR}`, `--app.profile-image.storage-dir=${m.MANUAL_PROFILE_IMAGE_STORAGE_DIR}`,
    '--app.db-guard.mode=MANUAL', '--app.profile-image.cleanup.enabled=false', `--app.outbox.relay.enabled=${relay ? 'true' : 'false'}`]
} else {
  cwd = `D:\\soloProject-verify\\p8d-perf\\builds\\${variant === 'before' ? 'analytics-before' : 'analytics-d1'}`
  env.PYTHONDONTWRITEBYTECODE = '1'
  cmd = `${ROOT}/analytics/.venv/Scripts/python.exe`
  args = ['-m', 'uvicorn', 'app.main:app', '--app-dir', cwd, '--host', '127.0.0.1', '--port', '8000']
}
const t = new Date(Date.now() + 9 * 3600e3).toISOString().replace(/[-:]/g, '').slice(0, 15), log = `${BASE}/logs/${mode}-${variant}${relay ? '-relay' : ''}-${t}.log`, fd = openSync(log, 'wx')
const child = spawn(cmd, args, { cwd, env, stdio: ['ignore', fd, fd] })
process.on('SIGINT', () => console.log('Ctrl+C 받음. 서버가 정상 종료할 때까지 기다립니다.'))
child.on('error', e => fail(e.message))
child.on('exit', (code, signal) => { console.log(`${mode} 종료 코드=${code} 신호=${signal ?? '없음'}`); process.exit(code ?? 1) })
console.log(`${mode} ${variant} 시작 PID=${child.pid} 로그=${log} Relay=${mode === 'app' ? (relay ? '켬' : '끔') : '-'} 물려받은 OS 변수 ${Object.keys(env).length}개`)
