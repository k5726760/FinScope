// 인증 화면 제출 상태: 중복 제출 방지, 입력란·폼 오류, Retry-After 대기. 응답이 성공일 때만 onSuccess가 성공 처리를 한다.
import { computed, ref, watch } from 'vue'
import { useRetryAfter } from '@/composables/useRetryAfter'
import { splitNotice, toAuthFeedback, type AuthFeedback } from './feedback'

export interface WaitNotice {
  title: string
  detail: string | null
  initialSeconds: number | null
}

export function useAuthSubmit(knownFields: readonly string[], codeToField: Record<string, string> = {}) {
  const submitting = ref(false)
  const fields = ref<Record<string, string>>({})
  const formError = ref<string | null>(null)
  const maintenance = ref(false)
  const wait = ref<WaitNotice | null>(null)
  const limit = useRetryAfter()

  // 서버가 정한 대기 시간이 끝나면 안내를 거둔다(대기 시간이 없던 안내는 다음 제출 때 거둔다).
  watch(limit.active, (on, was) => {
    if (was && !on) wait.value = null
  })

  const blocked = computed(() => submitting.value || limit.active.value)

  function clearMessages(): void {
    fields.value = {}
    formError.value = null
    maintenance.value = false
    if (!limit.active.value) wait.value = null
  }

  function apply(fb: AuthFeedback): void {
    fields.value = fb.fields
    formError.value = fb.form
    maintenance.value = fb.maintenance
    if (fb.wait) {
      const { title, detail } = splitNotice(fb.wait.message)
      wait.value = { title, detail, initialSeconds: fb.wait.seconds }
      limit.start(fb.wait.seconds)
    }
  }

  /**
   * 한 번에 하나만 실행한다(진행 중이거나 대기 중이면 무시). 예외는 화면 표시로 바꾸고, 취소·이전 세션 응답은 무시한다.
   * 반환값: 성공 true, 실패·무시 false. 실패한 경우의 표시 결과는 onError로도 받을 수 있다.
   */
  async function run(task: () => Promise<void>, onError?: (fb: AuthFeedback) => void): Promise<boolean> {
    if (blocked.value) return false
    submitting.value = true
    clearMessages()
    try {
      await task()
      return true
    } catch (e) {
      const fb = toAuthFeedback(e, knownFields, codeToField)
      if (!fb.ignore) {
        apply(fb)
        onError?.(fb)
      }
      return false
    } finally {
      submitting.value = false
    }
  }

  return { submitting, fields, formError, maintenance, wait, limit, blocked, clearMessages, run }
}
