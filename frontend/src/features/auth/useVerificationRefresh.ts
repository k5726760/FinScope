// 이메일 인증 상태 확인(P7-11B·C2). 다른 탭·창·기기에서 인증을 마쳤을 때 내 정보를 다시 읽는다.
// 시점은 셋뿐이다: 탭이 다시 보일 때, 창이 다시 포커스를 받을 때(두 창을 나란히 두면 탭은 계속 보이므로 포커스로만 알 수 있다),
// 사용자가 [이메일 인증하기]를 눌렀을 때(openGuide). 주기적으로 묻지 않고, 이미 인증된 회원은 조회하지 않으며, 메일을 보내지 않는다.
// 메뉴 이동 때의 확인은 라우터 가드(app/router.ts)가 한다.
import { onBeforeUnmount, onMounted } from 'vue'
import { useRouter, type RouteLocationRaw } from 'vue-router'
import { currentEpoch } from '@/app/session'
import { useAuthStore } from '@/stores/auth'
import { useAuthSubmit } from './useAuthSubmit'

interface Options {
  /** true면 이번에는 조회하지 않는다(대화상자가 열려 있는 등). */
  paused?: () => boolean
  /** 서버가 인증 완료라고 답한 뒤 한 번 부른다. hadFocus: 조회를 시작할 때 화면 안의 요소에 포커스가 있었는지. */
  onVerified?: (hadFocus: boolean) => void | Promise<void>
}

export function useVerificationRefresh({ paused, onVerified }: Options = {}) {
  const auth = useAuthStore()
  const router = useRouter()
  /** [이메일 인증하기]로 확인하는 중인지와 그 실패 안내. 창 복귀 때의 확인은 조용히 하고 실패해도 알리지 않는다. */
  const guide = useAuthSubmit([])
  const verified = () => auth.emailVerified === true
  let pending: Promise<unknown> | null = null
  let mounted = false

  /** 진행 중인 조회가 있으면 함께 기다린다(창으로 돌아오면서 바로 버튼을 누르면 두 확인이 겹친다). */
  function read(): Promise<unknown> {
    pending ??= auth.loadMe().finally(() => (pending = null))
    return pending
  }

  async function recheck(): Promise<void> {
    if (pending || document.visibilityState !== 'visible' || !auth.isAuthenticated || verified() || paused?.()) return
    const epoch = currentEpoch()
    const hadFocus = document.activeElement !== document.body
    try {
      await read()
    } catch {
      return // 확인하지 못했다. 지금 화면을 그대로 두고, 429 대기 중 재요청은 스토어가 막는다.
    }
    // 그사이 로그아웃·계정 전환이 있었거나 화면을 떠났으면 결과로 화면을 움직이지 않는다. 버튼 확인과 겹쳤으면 그쪽이 이어서 한다.
    if (mounted && epoch === currentEpoch() && verified() && !guide.submitting.value) await onVerified?.(hadFocus)
  }

  /** 서버에서 다시 확인하고, 아직 미인증일 때만 인증 안내로 간다. 확인하지 못하면 이동하지 않고 이유를 보여 준다. */
  async function openGuide(to: RouteLocationRaw): Promise<void> {
    const epoch = currentEpoch()
    const ok = await guide.run(async () => {
      await read()
    })
    if (!ok || !mounted || epoch !== currentEpoch()) return
    if (verified()) await onVerified?.(true)
    else if (auth.emailVerified === false && !paused?.()) await router.push(to)
  }

  onMounted(() => {
    mounted = true
    document.addEventListener('visibilitychange', recheck)
    window.addEventListener('focus', recheck)
  })
  onBeforeUnmount(() => {
    mounted = false
    document.removeEventListener('visibilitychange', recheck)
    window.removeEventListener('focus', recheck)
  })

  return { guide, openGuide }
}
