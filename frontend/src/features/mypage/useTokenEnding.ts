// 비밀번호 변경·모든 기기 로그아웃·회원 탈퇴 공통: 요청은 한 번만 보내고, 204면 세션을 끝내고, 결과를 알 수 없으면 알 수 없다고만 한다.
// 이전 세션의 늦은 응답은 http 계층이 stale로 버리므로(run이 무시) 새로 로그인한 계정의 세션을 끝내지 않는다.
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import type { AuthFeedback } from '@/features/auth/feedback'
import type { FlowNotice } from '@/features/auth/flowNotice'
import { useAuthSubmit } from '@/features/auth/useAuthSubmit'
import { useProfileImageStore } from '@/stores/profileImage'
import { isUndetermined } from './outcome'
import { endSessionAt } from './sessionEnd'

export function useTokenEnding(knownFields: readonly string[], done: { path: '/login' | '/'; notice: FlowNotice }) {
  const router = useRouter()
  const image = useProfileImageStore()
  const form = useAuthSubmit(knownFields, { CURRENT_PASSWORD_MISMATCH: 'currentPassword' })
  const unknown = ref(false)

  /** clear: 비밀번호 등 입력을 비운다. 성공했거나 결과를 알 수 없게 된 순간 부른다. 반환값: 서버가 분명히 거부했으면 그 내용. */
  async function send(task: () => Promise<void>, clear: () => void): Promise<AuthFeedback | null> {
    if (form.blocked.value || unknown.value) return null
    let failed: AuthFeedback | null = null
    image.pause()
    const ok = await form.run(task, (fb) => {
      failed = fb
    })
    if (ok) {
      clear()
      await endSessionAt(router, done.path, done.notice)
      return null
    }
    const fb = failed as AuthFeedback | null
    if (!fb) return null
    if (isUndetermined(fb)) {
      clear()
      form.clearMessages()
      unknown.value = true
      return null
    }
    image.resume()
    return fb
  }

  function leaveUnknown(): Promise<void> {
    return endSessionAt(router, '/login', null)
  }

  return { ...form, unknown, send, leaveUnknown }
}
