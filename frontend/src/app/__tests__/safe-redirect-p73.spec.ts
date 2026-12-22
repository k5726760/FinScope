import { describe, expect, it } from 'vitest'
import { safeRedirect } from '../guards'

describe('safeRedirect 보강 (P7-3)', () => {
  it('공백·탭·줄바꿈·제어 문자가 섞인 경로는 거부한다(브라우저가 지워 //가 되는 경우 방지)', () => {
    for (const bad of ['/\t/evil.test', '/\n/evil.test', '/ /evil.test', '/\u0000x', '/\u007fx', ' /home']) {
      expect(safeRedirect(bad)).toBe('/home')
    }
  })
  it('정상 내부 경로·쿼리는 그대로', () => {
    expect(safeRedirect('/notices/3?x=1')).toBe('/notices/3?x=1')
    expect(safeRedirect(undefined, '/verify-required')).toBe('/verify-required')
  })
})
