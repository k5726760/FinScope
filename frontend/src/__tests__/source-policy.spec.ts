// 소스 정책 정적 검사: v-html 금지, 절대 http(s) URL 하드코딩 금지, Mock은 개발 조건 뒤에서만 불러옴.
import { readdirSync, readFileSync, statSync } from 'node:fs'
import { join, relative } from 'node:path'
import { describe, expect, it } from 'vitest'

const SRC = join(__dirname, '..')

function walk(dir: string): string[] {
  return readdirSync(dir).flatMap((name) => {
    const p = join(dir, name)
    if (statSync(p).isDirectory()) return name === '__tests__' ? [] : walk(p)
    return /\.(ts|vue)$/.test(name) ? [p] : []
  })
}

const files = walk(SRC).map((p) => ({ path: relative(SRC, p).replace(/\\/g, '/'), text: readFileSync(p, 'utf8') }))

describe('소스 정책', () => {
  it('v-html을 쓰지 않는다', () => {
    expect(files.filter((f) => f.text.includes('v-html')).map((f) => f.path)).toEqual([])
  })

  it('절대 http(s) 주소를 코드에 넣지 않는다(주석 제외)', () => {
    const offenders = files.filter((f) => {
      const code = f.text.replace(/\/\/.*$/gm, '').replace(/\/\*[\s\S]*?\*\//g, '').replace(/<!--[\s\S]*?-->/g, '')
      return /https?:\/\//.test(code)
    })
    expect(offenders.map((f) => f.path)).toEqual([])
  })

  it('Mock 모듈은 main.ts의 개발 조건 분기에서만 동적으로 불러온다', () => {
    const importers = files.filter((f) => !f.path.startsWith('mocks/') && /['"](\.\/|@\/)mocks\//.test(f.text))
    expect(importers.map((f) => f.path)).toEqual(['main.ts'])
    const main = files.find((f) => f.path === 'main.ts')!.text
    expect(main).toMatch(/if \(import\.meta\.env\.DEV && import\.meta\.env\.VITE_USE_MOCK === 'true'\) \{\s*const \{ installDevMocks \} = await import\('\.\/mocks\/install'\)/)
  })

  it('개발 확인 화면은 DEV 조건 라우트에서만 불러온다', () => {
    const importers = files.filter((f) => !f.path.startsWith('dev/') && f.text.includes('@/dev/'))
    expect(importers.map((f) => f.path)).toEqual(['app/routes.ts'])
    expect(files.find((f) => f.path === 'app/routes.ts')!.text).toMatch(/\.\.\.\(import\.meta\.env\.DEV\s*\?\s*\[/)
  })

  it('sessionStorage에는 인증 스토어만 접근하고 localStorage는 쓰지 않는다', () => {
    expect(files.filter((f) => f.text.includes('localStorage')).map((f) => f.path)).toEqual([])
    expect(files.filter((f) => f.text.includes('sessionStorage')).map((f) => f.path)).toEqual(['stores/auth.ts'])
  })
})
