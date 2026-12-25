// 등록한 프로필 사진(메모리의 임시 주소). 상단 계정 메뉴와 마이페이지가 함께 써서 요청은 한 번이다. 사진이 없는 계정은 요청하지 않는다.
// 임시 주소는 바뀔 때·삭제·로그아웃·계정 전환·세션 만료에서 모두 해제한다.
import { defineStore } from 'pinia'
import { computed, ref, watch } from 'vue'
import { onSessionEnd } from '@/app/session'
import { fetchProfileImage } from '@/api/endpoints/account'
import { isApiError } from '@/api/errors'
import { useAuthStore } from './auth'

export type ProfileImageStatus = 'none' | 'loading' | 'ready' | 'failed'

export const useProfileImageStore = defineStore('profileImage', () => {
  const auth = useAuthStore()
  const url = ref<string | null>(null)
  const status = ref<ProfileImageStatus>('none')
  /** 이 화면에서 사진을 바꾼 횟수. 변경 시각이 초 단위라 1초 안에 두 번 바꾸면 시각만으로는 구별되지 않는다. */
  const revision = ref(0)
  let seq = 0
  let controller: AbortController | null = null
  let paused = false

  const key = computed(() => {
    const me = auth.me
    return auth.isAuthenticated && me?.hasProfileImage ? `${me.userId}|${me.profileImageUpdatedAt ?? ''}|${revision.value}` : null
  })

  function release(): void {
    if (url.value !== null) URL.revokeObjectURL(url.value)
    url.value = null
  }

  function stop(): void {
    seq += 1
    controller?.abort()
    controller = null
  }

  async function load(): Promise<void> {
    stop()
    if (key.value === null) {
      release()
      status.value = 'none'
      return
    }
    status.value = 'loading'
    if (paused) return
    const mine = seq
    controller = new AbortController()
    try {
      const blob = await fetchProfileImage(controller.signal)
      if (mine !== seq) return
      release()
      if (blob) url.value = URL.createObjectURL(blob)
      status.value = blob ? 'ready' : 'none'
      // 다른 곳에서 사진을 지웠다. 내 정보도 맞춘다.
      if (!blob) await auth.loadMe().catch(() => null)
    } catch (e) {
      if (mine !== seq || (isApiError(e) && e.isIgnorable)) return
      release()
      status.value = 'failed'
    }
  }

  watch(key, load, { immediate: true })

  /** 조회에 실패했을 때만 다시 받는다. */
  async function retry(): Promise<void> {
    if (status.value === 'failed') await load()
  }

  /** 사진을 등록·변경했을 수 있다. 다음에 내 정보를 반영할 때 시각이 같아도 새로 받는다. */
  function markChanged(): void {
    revision.value += 1
  }

  /** 토큰을 무효로 만드는 요청을 보내는 동안 사진 조회를 멈춘다(사진 조회의 401이 그 응답보다 먼저 세션을 끝내지 않게). */
  function pause(): void {
    paused = true
    if (status.value === 'loading') stop()
  }

  function resume(): void {
    paused = false
    if (status.value === 'loading') void load()
  }

  onSessionEnd(() => {
    stop()
    paused = false
    release()
    status.value = 'none'
  })

  return { url, status, retry, markChanged, pause, resume }
})
