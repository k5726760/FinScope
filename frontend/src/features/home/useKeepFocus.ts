// 누른 버튼이 결과로 바뀌며 사라졌을 때 키보드 위치를 잃지 않게 한다(P7_FINAL_UI_SPEC §7.4).
import { nextTick, watch, type Ref, type WatchSource } from 'vue'

/**
 * state가 바뀌기 직전 포커스가 root 안에 있었고, 화면이 바뀐 뒤 갈 곳을 잃었을 때만 target으로 옮긴다.
 * 사용자가 다른 곳으로 옮긴 포커스는 가져오지 않는다.
 */
export function useKeepFocus(root: Ref<HTMLElement | null>, target: () => HTMLElement | null, state: WatchSource): void {
  watch(state, async () => {
    if (!root.value?.contains(document.activeElement)) return
    await nextTick()
    const active = document.activeElement
    if (active === null || active === document.body) target()?.focus({ preventScroll: true })
  })
}
