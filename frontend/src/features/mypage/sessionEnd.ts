// 서버가 이미 토큰을 무효로 한 뒤(비밀번호 변경·모든 기기 로그아웃·회원 탈퇴) 세션을 끝내고 이동한다.
// 일반 로그아웃과 달리 세션을 먼저 끝낸다. 이동을 먼저 하면 무효가 된 토큰으로 조회해 "로그인이 필요합니다."가 먼저 뜰 수 있다.
import type { Router } from 'vue-router'
import { focusMainIfLost } from '@/app/logout'
import { setFlowNotice, type FlowNotice } from '@/features/auth/flowNotice'
import { useAuthStore } from '@/stores/auth'

export async function endSessionAt(
  router: Router,
  path: '/login' | '/',
  notice: FlowNotice | null,
  open: (path: string) => void = (p) => window.location.replace(p),
): Promise<void> {
  useAuthStore().endSession()
  if (notice) setFlowNotice(notice)
  try {
    await router.replace(path)
  } catch {
    // 화면 파일을 못 불러온 경우 등: 아래에서 주소를 새로 연다.
  }
  if (router.currentRoute.value.path !== path) open(path)
  else await focusMainIfLost()
}
