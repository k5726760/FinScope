// 명시적 로그아웃(P7_FINAL_UI_SPEC §8.1.0a 12): 메인 홈페이지로 이동하고 세션을 정리한다. 계정 메뉴와 더보기가 함께 쓴다.
// 이동을 먼저 하는 이유: 세션을 먼저 끝내면 저장하지 않은 입력을 확인하는 화면(내 재무정보 등)의 이탈 확인이 생략된다.
import { nextTick } from 'vue'
import { NavigationFailureType, isNavigationFailure, type Router } from 'vue-router'
import { useAuthStore } from '@/stores/auth'

let running = false

/** 로그아웃 이동 중인지. 라우터 가드가 이 이동에서 서버 조회를 기다리지 않게 한다. */
export function isLoggingOut(): boolean {
  return running
}

/** 화면이 바뀌어 포커스가 사라졌을 때만 본문으로 옮긴다. 사용자가 옮긴 포커스는 그대로 둔다. */
export async function focusMainIfLost(): Promise<void> {
  await nextTick()
  const active = document.activeElement
  if (active === null || active === document.body) document.getElementById('main')?.focus({ preventScroll: true })
}

/**
 * 로그아웃한다. 사용자가 이탈 확인에서 머무르기를 고르면 세션을 유지하고 false를 돌려준다.
 * 이동 자체가 실패해도(화면 파일을 못 불러온 경우 등) 세션은 끝내고 주소를 새로 연다.
 */
export async function logout(router: Router, openHome: () => void = () => window.location.replace('/')): Promise<boolean> {
  if (running) return false
  running = true
  try {
    const failure = await router.replace('/')
    if (isNavigationFailure(failure, NavigationFailureType.aborted)) return false
  } catch {
    // 아래에서 세션을 끝내고 주소를 새로 연다.
  } finally {
    running = false
  }
  const auth = useAuthStore()
  // 이동 중에 세션이 만료됐으면 만료 처리(로그인 화면 이동)가 이미 시작됐다.
  if (!auth.isAuthenticated) return true
  auth.endSession()
  if (router.currentRoute.value.path !== '/') openHome()
  else await focusMainIfLost()
  return true
}
