// 상단 알림 버튼의 점: 읽지 않은 알림이 있는지만 안다(개수 API가 없어 숫자를 보여 주지 않는다).
// 주기적으로 조회하지 않는다. 로그인 뒤 첫 화면(ensure)과 알림을 읽거나 알림 화면을 나갈 때(check)만 조회하고, 실패하면 점을 숨긴다.
import { defineStore } from 'pinia'
import { ref } from 'vue'
import { hasUnreadAlert } from '@/api/endpoints/alerts'
import { onSessionEnd } from '@/app/session'
import { useAuthStore } from './auth'
import { useServiceStatusStore } from './serviceStatus'

export const useUnreadAlertsStore = defineStore('unreadAlerts', () => {
  const unread = ref(false)
  let asked = false
  let seq = 0

  function reset(): void {
    seq += 1
    asked = false
    unread.value = false
  }

  /** 이메일 인증을 확인하지 못했거나 미인증이면, 또는 서비스 점검 중이면 요청하지 않는다. */
  async function check(): Promise<void> {
    const mode = useServiceStatusStore().status?.mode
    if (useAuthStore().emailVerified !== true || mode === 'ON' || mode === 'UNKNOWN') return
    asked = true
    const mine = ++seq
    let next = false
    try {
      next = await hasUnreadAlert()
    } catch {
      // 점은 보조 표시라 실패를 따로 알리지 않는다.
    }
    if (mine === seq) unread.value = next
  }

  async function ensure(): Promise<void> {
    if (!asked) await check()
  }

  onSessionEnd(reset)
  return { unread, check, ensure }
})
