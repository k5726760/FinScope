// 인증 상태. 토큰은 메모리(Pinia) + sessionStorage 복사(API §2.2). 토큰·이메일을 로그에 남기지 않는다.
// 로그인 화면·API 호출은 P7-3에서 붙인다. 여기서는 세션 시작·종료와 사용자 데이터 격리만 담당한다.
import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { advanceEpoch } from '@/app/session'
import { fetchMe } from '@/api/endpoints/account'
import { isApiError } from '@/api/errors'
import type { MeResponse } from '@/api/types'

export const SESSION_STORAGE_KEY = 'finscope.session.v1'

function readStoredToken(): string | null {
  try {
    const v = window.sessionStorage.getItem(SESSION_STORAGE_KEY)
    return v && /^[\w-]+\.[\w-]+\.[\w-]+$/.test(v) ? v : null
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

  const isAuthenticated = computed(() => token.value !== null)
  const isAdmin = computed(() => me.value?.role === 'ROLE_ADMIN')
  /** 내 정보를 아직 못 읽었으면 null(모름). */
  const emailVerified = computed<boolean | null>(() => (me.value ? me.value.emailVerified : null))

  /** 새 토큰으로 세션 시작. 이전 세션의 요청·상태를 먼저 모두 정리한다. */
  function startSession(newToken: string): void {
    advanceEpoch()
    token.value = newToken
    me.value = null
    meEtag.value = null
    writeStoredToken(newToken)
  }

  /** 세션 종료(로그아웃·401·계정 전환 전). */
  function endSession(): void {
    advanceEpoch()
    token.value = null
    me.value = null
    meEtag.value = null
    writeStoredToken(null)
  }

  /** 내 정보 조회. 401이면 http 계층이 endSession을 부르고 여기서는 null을 돌려준다. */
  async function loadMe(): Promise<MeResponse | null> {
    if (!token.value) return null
    try {
      const { me: data, etag } = await fetchMe()
      me.value = data
      meEtag.value = etag
      return data
    } catch (e) {
      if (isApiError(e) && (e.isIgnorable || e.status === 401)) return null
      throw e
    }
  }

  return { token, me, meEtag, isAuthenticated, isAdmin, emailVerified, startSession, endSession, loadMe }
})
