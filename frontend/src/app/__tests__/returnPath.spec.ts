import { describe, expect, it } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { expiredReturnPath } from '../returnPath'
import { routes } from '../routes'

const stub = { template: '<div />' }
async function at(path: string) {
  const router = createRouter({ history: createMemoryHistory(), routes: routes.map((r) => ({ path: r.path, meta: r.meta, component: stub })) })
  await router.push(path)
  return expiredReturnPath(router, '/transactions')
}

describe('expiredReturnPath: 사용 중 세션 만료', () => {
  it('보고 있던 화면의 주소를 쿼리까지 그대로 넘긴다(주소창 값이 아니라 라우터 현재 위치)', async () => {
    expect(await at('/finance')).toBe('/finance')
    expect(await at('/spending?period=LAST_MONTH')).toBe('/spending?period=LAST_MONTH')
    expect(await at('/notices/3')).toBe('/notices/3')
  })
  it('메인 홈페이지는 넘기지 않는다', async () => {
    expect(await at('/')).toBeNull()
    expect(await at('/#service')).toBeNull()
  })
  it('# 뒤(메일 링크 토큰이 올 수 있는 자리)는 넘기지 않고 경로와 쿼리는 그대로 둔다', async () => {
    expect(await at('/finance#token=synthetic')).toBe('/finance')
    expect(await at('/transactions?category=FOOD&from=2026-11-01#token=synthetic')).toBe('/transactions?category=FOOD&from=2026-11-01')
    expect(await at('/finance#main')).toBe('/finance')
  })
  it('로그인 화면이 갖고 있던 돌아올 주소도 # 뒤를 빼고, 외부 주소는 계속 기본 화면으로 바꾼다', async () => {
    expect(await at(`/login?redirect=${encodeURIComponent('/spending?period=LAST_MONTH#token=synthetic')}`)).toBe('/spending?period=LAST_MONTH')
    for (const bad of ['//evil.test/#x', 'https://evil.test/#x', '/\\evil.test#x', '#token=synthetic']) expect(await at(`/login?redirect=${encodeURIComponent(bad)}`)).toBe('/home')
  })
})
