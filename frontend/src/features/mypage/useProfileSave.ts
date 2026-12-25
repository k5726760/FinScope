// 닉네임·사진 저장 공통: If-Match, 409 충돌, 결과를 알 수 없는 실패. 어떤 경우에도 자동으로 다시 보내지 않는다.
// 충돌이나 결과 불명이면 입력을 그대로 두고 내 정보만 한 번 다시 읽는다. 다시 저장하는 것은 사용자가 버튼을 누를 때뿐이다.
import { computed, ref } from 'vue'
import { ApiContractError } from '@/api/contract'
import { ApiError } from '@/api/errors'
import type { MeUpdate } from '@/api/endpoints/account'
import type { AuthFeedback } from '@/features/auth/feedback'
import { useAuthSubmit } from '@/features/auth/useAuthSubmit'
import { useAuthStore } from '@/stores/auth'
import { isUndetermined } from './outcome'
import { MYPAGE_TEXT as T } from './texts'

export interface SaveNotice {
  title: string
  detail: string
  /** 최신 내 정보를 읽었는지. 읽지 못했으면 현재 값을 보여 주지 않는다. */
  latest: boolean
}

export function useProfileSave(knownFields: readonly string[], codeToField: Record<string, string> = {}) {
  const auth = useAuthStore()
  const form = useAuthSubmit(knownFields, codeToField)
  const refreshing = ref(false)
  const notice = ref<SaveNotice | null>(null)
  const busy = computed(() => form.submitting.value || refreshing.value)
  const blocked = computed(() => form.blocked.value || refreshing.value)

  async function currentEtag(): Promise<string> {
    const token = auth.token
    if (!auth.meEtag) await auth.loadMe()
    // 읽는 사이 세션이 바뀌었으면 보내지 않는다(다른 계정에 저장되지 않게).
    if (!token || auth.token !== token) throw new ApiError({ kind: 'stale' })
    if (!auth.meEtag) throw new ApiContractError('me etag')
    return auth.meEtag
  }

  async function refresh(title: string, detail: string): Promise<void> {
    refreshing.value = true
    let latest = true
    try {
      await auth.loadMe(true)
    } catch {
      latest = false
    }
    notice.value = { title, detail: latest ? detail : T.meFailed, latest }
    refreshing.value = false
  }

  /** 성공하면 응답의 내 정보·ETag를 반영하고 true. */
  async function save(send: (etag: string) => Promise<MeUpdate>, beforeApply?: () => void): Promise<boolean> {
    if (blocked.value) return false
    notice.value = null
    let failed: AuthFeedback | null = null
    const ok = await form.run(
      async () => {
        const next = await send(await currentEtag())
        beforeApply?.()
        auth.applyMe(next.me, next.etag)
      },
      (fb) => {
        failed = fb
      },
    )
    const fb = failed as AuthFeedback | null
    if (ok || !fb || !auth.isAuthenticated) return ok
    if (fb.code === 'CONCURRENT_MODIFICATION') {
      form.formError.value = null
      await refresh(T.conflictTitle, T.conflictDetail)
    } else if (isUndetermined(fb)) {
      form.formError.value = null
      beforeApply?.()
      await refresh(T.unknownTitle, T.unknownSaveDetail)
    }
    return false
  }

  return { ...form, notice, busy, blocked, save }
}
