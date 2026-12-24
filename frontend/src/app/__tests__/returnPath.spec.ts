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
})
