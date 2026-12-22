import { describe, expect, it } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { routes } from '../routes'

const router = createRouter({ history: createMemoryHistory(), routes })

function meta(path: string) {
  return router.resolve(path).meta
}

describe('공개 라우트', () => {
  it('메인·점검 안내는 공개 레이아웃, 공지·404는 로그인 상태에 따라 레이아웃을 고른다', () => {
    expect(meta('/')).toMatchObject({ access: 'public', layout: 'public' })
    expect(meta('/maintenance')).toMatchObject({ access: 'public', layout: 'public' })
    for (const p of ['/notices', '/notices/3', '/notices/maintenance/7', '/no-such-page']) {
      expect(meta(p)).toMatchObject({ access: 'public', layout: 'auto' })
    }
  })

  it('점검 안내 상세가 공지 상세보다 먼저 맞는다', () => {
    expect(router.resolve('/notices/maintenance/7').matched[0]?.path).toBe('/notices/maintenance/:id')
    expect(router.resolve('/notices/7').matched[0]?.path).toBe('/notices/:id')
  })

  it('로그인·회원가입 경로는 유지(P7-3에서 구현)', () => {
    expect(meta('/login')).toMatchObject({ access: 'guest' })
    expect(meta('/signup')).toMatchObject({ access: 'guest' })
  })
})
