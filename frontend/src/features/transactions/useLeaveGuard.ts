// 거래 등록·수정 대화상자의 이탈 보호(P7-11C2). 대화상자 안의 [닫기]·Esc·배경 클릭은 대화상자가 직접 확인하고,
// 여기서는 화면 자체를 떠나는 길을 맡는다: 뒤로·앞으로 가기와 화면 이동(라우터), 새로고침·탭 닫기(브라우저 기본 확인 창).
// 입력값은 어디에도 저장하지 않는다. 머무르기를 고르면 입력과 화면을 그대로 둔다.
import { onBeforeUnmount, onMounted } from 'vue'
import { onBeforeRouteLeave } from 'vue-router'
import { TX_EDIT_TEXT as E } from './texts'

/** 세션 만료·이메일 인증·점검으로 옮기는 이동은 막지 않는다. */
const SYSTEM_PATHS = new Set(['/login', '/verify-required', '/maintenance'])

export function useLeaveGuard(unsaved: () => boolean): void {
  function onBeforeUnload(e: BeforeUnloadEvent): void {
    if (!unsaved()) return
    e.preventDefault()
    e.returnValue = ''
  }

  onBeforeRouteLeave((to) => {
    if (!unsaved() || SYSTEM_PATHS.has(to.path)) return true
    return window.confirm(E.leaveConfirm)
  })

  onMounted(() => window.addEventListener('beforeunload', onBeforeUnload))
  onBeforeUnmount(() => window.removeEventListener('beforeunload', onBeforeUnload))
}
