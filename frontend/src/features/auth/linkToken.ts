// 메일 링크의 #token=…을 읽고 즉시 주소에서 지운다(P7_FINAL_UI_SPEC §8.1). 토큰은 호출한 화면의 메모리에만 둔다.
// 주소창(history)과 라우터의 현재 위치를 모두 정리한다. 라우터 위치에 남으면 401 처리의 돌아올 경로(redirect)로 다시 노출될 수 있다.
import type { Router } from 'vue-router'

/** 토큰 값. 링크에 token이 없으면 null, 있지만 비어 있으면 ''. */
export function takeHashToken(router?: Router): string | null {
  const { hash, pathname, search } = window.location
  if (!hash) return null
  const params = new URLSearchParams(hash.startsWith('#') ? hash.slice(1) : hash)
  const token = params.has('token') ? (params.get('token') ?? '') : null
  window.history.replaceState(window.history.state, '', pathname + search)
  if (router) {
    const current = router.currentRoute.value
    if (current.hash) void router.replace({ path: current.path, query: current.query, hash: '' })
  }
  return token
}

/**
 * %가 깨져 해석할 수 없는 #는 주소에서 지운다. 라우터가 읽으면 해석하지 못한 원문을 콘솔에 남긴다.
 * 서버가 만드는 토큰에는 %가 없으므로 정상 링크는 지워지지 않고, 지운 링크는 토큰 없는 링크로 안내한다.
 */
export function dropBrokenHash(): void {
  const { hash, pathname, search } = window.location
  try {
    decodeURIComponent(hash)
  } catch {
    window.history.replaceState(window.history.state, '', pathname + search)
  }
}

/** 메일 링크 화면(로그인 없이 쓰는 공개 화면). 이 화면으로 들어오는 중 401이 나면 세션만 끝내고 로그인으로 보내지 않는다. */
export const AUTH_LINK_PATHS: readonly string[] = ['/email-verification', '/password-reset']

export function isAuthLinkPath(pathname: string): boolean {
  return AUTH_LINK_PATHS.includes(pathname)
}
