// 인증 상태. 토큰은 메모리(Pinia) + sessionStorage 복사(API §2.2). 토큰·이메일을 로그에 남기지 않는다.
// 세션 시작·종료와 사용자 데이터 격리를 담당한다. 로그인 API 호출은 화면(features/auth)이 하고, 성공 응답의 토큰만 여기로 넘긴다.
import { defineStore } from 'pinia'
import { computed, ref, shallowRef } from 'vue'
import { advanceEpoch } from '@/app/session'
import { fetchMe } from '@/api/endpoints/account'
import { ApiError, isApiError } from '@/api/errors'
import type { MeResponse } from '@/api/types'

export const SESSION_STORAGE_KEY = 'finscope.session.v1'

/** JWT 모양(점으로 나뉜 세 부분)인지. 로그인 성공 응답도 이 모양일 때만 세션을 시작한다. */
export function isTokenShape(v: unknown): v is string {
  return typeof v === 'string' && /^[\w-]+\.[\w-]+\.[\w-]+$/.test(v)
}

function readStoredToken(): string | null {
  try {
    const v = window.sessionStorage.getItem(SESSION_STORAGE_KEY)
    return isTokenShape(v) ? v : null
  } catch {
    return null
  }
}

function writeStoredToken(token: string | null): void {
  try {
    if (token) window.sessionStorage.setItem(SESSION_STORAGE_KEY, token)
    else window.sessionStorage.removeItem(SESSION_STORAGE_KEY)
  } catch {
    // 저장소를 쓸 수 없으면 메모리에만 둔다(새로고침하면 다시 로그인).
  }
}

export const useAuthStore = defineStore('auth', () => {
  const token = ref<string | null>(readStoredToken())
  const me = ref<MeResponse | null>(null)
  const meEtag = ref<string | null>(null)
  /** 내 정보 조회의 429 대기. 화면을 옮겨도 서버가 정한 시간 안에는 다시 요청하지 않는다. */
  const meLimit = shallowRef<{ error: ApiError; until: number } | null>(null)

  /** 이 세션에서 회원정보 수정 응답을 반영한 횟수. 그보다 먼저 시작한 조회 결과는 버린다(늦은 조회가 새 값·ETag를 덮지 않게). */
  let meRevision = 0
  /** 조회 순번과 화면에 반영한 마지막 순번. 먼저 시작한 조회가 늦게 끝나면 버린다. */
  let meSeq = 0
  let meApplied = 0

  const isAuthenticated = computed(() => token.value !== null)
  const isAdmin = computed(() => me.value?.role === 'ROLE_ADMIN')
  /** 내 정보를 아직 못 읽었으면 null(모름). */
  const emailVerified = computed<boolean | null>(() => (me.value ? me.value.emailVerified : null))

  /** 새 토큰으로 세션 시작. 이전 세션의 요청·상태를 먼저 모두 정리한다. */
  function startSession(newToken: string): void {
    advanceEpoch()
    token.value = newToken
    meRevision = 0
    me.value = null
    meEtag.value = null
    meLimit.value = null
    writeStoredToken(newToken)
  }

  /** 세션 종료(로그아웃·401·계정 전환 전). */
  function endSession(): void {
    advanceEpoch()
    token.value = null
    meRevision = 0
    me.value = null
    meEtag.value = null
    meLimit.value = null
    writeStoredToken(null)
  }

  /**
   * 로그인 성공 응답의 토큰으로 세션을 시작하고 내 정보를 읽는다. 내 정보 조회가 5xx·네트워크로 실패해도
   * 토큰은 버리지 않는다(API §2.1, 라우터 가드가 다시 읽는다). 토큰 모양이 아니면 세션을 시작하지 않는다.
   */
  async function signIn(newToken: string): Promise<boolean> {
    if (!isTokenShape(newToken)) return false
    startSession(newToken)
    try {
      await loadMe()
    } catch {
      // 가드에서 다시 시도한다.
    }
    return true
  }

  /** 서버가 403 EMAIL_NOT_VERIFIED를 준 경우: 화면 판단도 미인증으로 맞춘다(서버 판정이 기준). */
  function markEmailUnverified(): void {
    if (me.value && me.value.emailVerified) me.value = { ...me.value, emailVerified: false }
  }

  /** 회원정보 수정(닉네임·사진) 성공 응답의 내 정보와 ETag를 반영한다. */
  function applyMe(next: MeResponse, etag: string): void {
    if (!token.value) return
    meRevision += 1
    me.value = next
    meEtag.value = etag
  }

  /** 429 대기 중이면 남은 시간을 담은 같은 오류, 아니면 null. */
  function meLimited(): ApiError | null {
    if (!meLimit.value) return null
    const { error, until } = meLimit.value
    const left = Math.ceil((until - Date.now()) / 1000)
    if (left <= 0) return null
    return new ApiError({ ...error, retryAfterSeconds: left })
  }

  /** 내 정보 조회. 429 대기 중이면 요청하지 않고 그 오류를 올린다. 401이면 http 계층이 endSession을 부르고 여기서는 null을 돌려준다. */
  async function loadMe(fresh = false): Promise<MeResponse | null> {
    if (!token.value) return null
    const limited = meLimited()
    if (limited) throw limited
    const revision = meRevision
    const seq = ++meSeq
    try {
      // 수정한 뒤(또는 fresh)에는 먼저 보낸 조회를 나눠 쓰지 않는다.
      const { me: data, etag } = await fetchMe(fresh || revision > 0)
      if (revision !== meRevision || seq < meApplied) return me.value
      meApplied = seq
      me.value = data
      meEtag.value = etag
      meLimit.value = null
      return data
    } catch (e) {
      if (isApiError(e) && (e.isIgnorable || e.status === 401)) return null
      if (isApiError(e) && e.status === 429 && e.retryAfterSeconds) meLimit.value = { error: e, until: Date.now() + e.retryAfterSeconds * 1000 }
      throw e
    }
  }

  return { token, me, meEtag, isAuthenticated, isAdmin, emailVerified, startSession, endSession, signIn, markEmailUnverified, applyMe, meLimited, loadMe }
})
