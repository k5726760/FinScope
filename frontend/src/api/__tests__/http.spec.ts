import { AxiosError, AxiosHeaders, CanceledError, type AxiosAdapter, type InternalAxiosRequestConfig } from 'axios'
import { afterEach, beforeEach, describe, expect, it, vi, type Mock } from 'vitest'
import { advanceEpoch } from '@/app/session'
import { configureHttp, getShared, http, request } from '../http'
import { ApiError } from '../errors'

type Handler = (config: InternalAxiosRequestConfig) => Promise<{ status: number; data: unknown; headers?: Record<string, string> }>

const seen: InternalAxiosRequestConfig[] = []
let handler: Handler

const adapter: AxiosAdapter = async (config) => {
  seen.push(config)
  const r = await handler(config)
  const res = { data: r.data, status: r.status, statusText: '', headers: new AxiosHeaders(r.headers ?? {}), config, request: {} }
  if (r.status >= 400) throw new AxiosError('x', undefined, config, {}, res)
  return res
}

function deferredUntilAbort(config: InternalAxiosRequestConfig, ms: number) {
  return new Promise<{ status: number; data: unknown }>((resolve, reject) => {
    const t = setTimeout(() => resolve({ status: 200, data: { ok: true } }), ms)
    ;(config.signal as AbortSignal | undefined)?.addEventListener('abort', () => {
      clearTimeout(t)
      reject(new CanceledError())
    })
  })
}

let original: typeof http.defaults.adapter
let token: string | null
let unauthorized: Mock<() => void>

beforeEach(() => {
  original = http.defaults.adapter
  http.defaults.adapter = adapter
  seen.length = 0
  token = 'a.b.c'
  unauthorized = vi.fn<() => void>()
  configureHttp({ getToken: () => token, onUnauthorized: unauthorized })
  handler = async () => ({ status: 200, data: {} })
  advanceEpoch()
})

afterEach(() => {
  http.defaults.adapter = original
})

describe('공통 HTTP 클라이언트', () => {
  it('상대 경로 /api/v1 아래로 보내고 인증 헤더를 붙인다', async () => {
    await request('GET', '/me')
    expect(seen[0]?.baseURL).toBe('/api/v1')
    expect(seen[0]?.url).toBe('/me')
    expect(String(seen[0]?.headers.Authorization)).toBe('Bearer a.b.c')
    expect(seen[0]?.withCredentials).toBe(false)
  })

  it('토큰이 없으면 인증 헤더를 붙이지 않는다', async () => {
    token = null
    await request('GET', '/service-status')
    expect(seen[0]?.headers.Authorization).toBeUndefined()
  })

  it('절대 URL 요청은 보내지 않는다', async () => {
    for (const url of ['http://evil.test/x', 'https://evil.test', '//evil.test/x', 'javascript:alert(1)']) {
      await expect(request('GET', url)).rejects.toMatchObject({ code: 'ABSOLUTE_URL_FORBIDDEN' })
    }
    expect(seen).toHaveLength(0)
  })

  it('세대가 바뀌면 진행 중 요청을 취소하고 결과를 stale로 버린다', async () => {
    handler = (c) => deferredUntilAbort(c, 1000)
    const p = request('GET', '/me')
    advanceEpoch()
    await expect(p).rejects.toMatchObject({ kind: 'stale' })
  })

  it('취소되지 않고 늦게 도착한 이전 세대 응답도 버린다', async () => {
    let release: () => void = () => {}
    handler = () => new Promise((r) => (release = () => r({ status: 200, data: { userId: 1 } })))
    // 이 핸들러는 abort 신호를 무시하고 나중에 응답한다(취소가 전달되지 않는 경우).
    const p = request('GET', '/me')
    advanceEpoch()
    release()
    await expect(p).rejects.toBeInstanceOf(ApiError)
    await expect(p).rejects.toMatchObject({ kind: 'stale' })
  })

  it('401은 같은 세대에서 한 번만 세션 종료를 부른다', async () => {
    handler = async () => ({ status: 401, data: { code: 'UNAUTHORIZED', message: '로그인이 필요합니다.' } })
    await expect(request('GET', '/me')).rejects.toMatchObject({ status: 401 })
    await expect(request('GET', '/me/alerts')).rejects.toMatchObject({ status: 401 })
    expect(unauthorized).toHaveBeenCalledTimes(1)
  })

  it('토큰 없이 받은 401(로그인 실패 등)은 세션 종료를 부르지 않는다', async () => {
    token = null
    handler = async () => ({ status: 401, data: { code: 'INVALID_CREDENTIALS' } })
    await expect(request('POST', '/auth/login', { data: {} })).rejects.toMatchObject({ status: 401 })
    expect(unauthorized).not.toHaveBeenCalled()
  })

  it('500은 세션을 끝내지 않는다(인증 조회 DB 오류에도 토큰 유지, API §2.1)', async () => {
    handler = async () => ({ status: 500, data: { code: 'INTERNAL_ERROR' } })
    await expect(request('GET', '/me')).rejects.toMatchObject({ status: 500 })
    expect(unauthorized).not.toHaveBeenCalled()
  })

  it('같은 GET은 진행 중 요청 하나를 공유하고, 쿼리가 다르면 따로 보낸다', async () => {
    handler = async () => ({ status: 200, data: { n: seen.length } })
    const [a, b, c] = await Promise.all([
      getShared('/me/spending/summary', { period: 'THIS_MONTH' }),
      getShared('/me/spending/summary', { period: 'THIS_MONTH' }),
      getShared('/me/spending/summary', { period: 'LAST_MONTH' }),
    ])
    expect(seen).toHaveLength(2)
    expect(a).toBe(b)
    expect(c).not.toBe(a)
  })

  it('응답 헤더(ETag 등)를 소문자 키로 돌려준다', async () => {
    handler = async () => ({ status: 200, data: {}, headers: { ETag: '"3"' } })
    const res = await request('GET', '/me')
    expect(res.headers.etag).toBe('"3"')
  })

  it('업로드 진행률 콜백을 그대로 전달한다', async () => {
    const onUploadProgress = vi.fn<() => void>()
    await request('POST', '/me/imports', { data: new FormData(), onUploadProgress })
    expect(seen[0]?.onUploadProgress).toBe(onUploadProgress)
  })
})
