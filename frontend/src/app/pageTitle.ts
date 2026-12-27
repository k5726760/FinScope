// 화면이 받은 자료에 따라 제목이 달라질 때만 쓴다(예: 취소된 점검 일정). 값이 null이면 라우트의 제목을 그대로 쓴다.
import { onScopeDispose, readonly, ref, watch } from 'vue'

const override = ref<string | null>(null)
export const pageTitle = readonly(override)

export function usePageTitle(title: () => string | null): void {
  watch(
    title,
    (next) => {
      override.value = next
      if (next) document.title = `${next} | FinScope`
    },
    { immediate: true },
  )
  // 화면을 떠날 때 브라우저 제목은 라우터가 이미 새 화면의 제목으로 바꿨다.
  onScopeDispose(() => {
    override.value = null
  })
}
