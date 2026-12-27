// 화면 하나가 읽는 조회 하나: 불러오는 중·실패·값. 늦은 응답은 버리고, 로그아웃하면 비운다.
import { onScopeDispose, ref, shallowRef } from 'vue'
import { isApiError } from '@/api/errors'
import { onSessionEnd } from '@/app/session'
import { blockedUntil } from '@/composables/useCursorList'

export function useResource<T>(fetcher: (signal: AbortSignal) => Promise<T>) {
  const data = shallowRef<T | null>(null)
  const status = ref<'loading' | 'ready' | 'error'>('loading')
  const error = shallowRef<unknown>(null)
  let until = 0
  let controller: AbortController | null = null

  function clear(): void {
    controller?.abort()
    controller = null
    data.value = null
    error.value = null
    status.value = 'loading'
  }

  async function load(): Promise<void> {
    controller?.abort()
    const mine = new AbortController()
    controller = mine
    status.value = 'loading'
    try {
      const next = await fetcher(mine.signal)
      if (mine !== controller) return
      data.value = next
      status.value = 'ready'
    } catch (e) {
      if (mine !== controller || (isApiError(e) && e.isIgnorable)) return
      until = blockedUntil(e)
      error.value = e
      status.value = 'error'
    }
  }

  const failure = {
    get error() {
      return error.value
    },
    blockedSeconds: () => Math.max(0, Math.ceil((until - Date.now()) / 1000)),
  }

  const offSession = onSessionEnd(clear)
  onScopeDispose(() => {
    offSession()
    clear()
  })
  return { data, status, failure, load }
}
