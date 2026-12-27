// 커서 목록 공통: 첫 조회·더 보기·새로 읽기. 늦은 응답은 버리고, 겹쳐 온 항목은 번호로 지운다. 로그아웃하면 비운다.
import { onScopeDispose, ref, shallowRef } from 'vue'
import { isApiError } from '@/api/errors'
import type { CursorPage } from '@/api/types'
import { onSessionEnd } from '@/app/session'

/** 서버가 정한 대기 시간이 끝나는 시각. */
export function blockedUntil(e: unknown, now = Date.now()): number {
  return isApiError(e) && e.retryAfterSeconds ? now + e.retryAfterSeconds * 1000 : 0
}

const ignorable = (e: unknown) => isApiError(e) && e.isIgnorable

export function useCursorList<T extends { id: number }>(fetchPage: (cursor: string | null, signal: AbortSignal) => Promise<CursorPage<T>>, onError: (e: unknown) => void = () => {}) {
  const items = shallowRef<T[]>([])
  const status = ref<'loading' | 'ready' | 'error'>('loading')
  const error = shallowRef<unknown>(null)
  const hasNext = ref(false)
  const more = ref<'idle' | 'loading' | 'error'>('idle')
  /** 목록을 둔 채 새로 읽다가 실패했다. */
  const staleList = ref(false)
  let cursor: string | null = null
  let until = 0
  let seq = 0
  let controller = new AbortController()

  function begin(): number {
    controller.abort()
    controller = new AbortController()
    more.value = 'idle'
    return ++seq
  }

  function clear(): void {
    begin()
    items.value = []
    error.value = null
    hasNext.value = false
    staleList.value = false
    cursor = null
    status.value = 'loading'
  }

  /** 처음부터 읽는다. keep이면 새 목록이 올 때까지 지금 목록을 둔다. */
  async function load(keep = false): Promise<void> {
    if (keep && status.value === 'ready') begin()
    else clear()
    const mine = seq
    try {
      const page = await fetchPage(null, controller.signal)
      if (mine !== seq) return
      items.value = page.items
      cursor = page.nextCursor
      hasNext.value = page.hasNext
      staleList.value = false
      status.value = 'ready'
    } catch (e) {
      if (mine !== seq || ignorable(e)) return
      if (status.value === 'ready') staleList.value = true
      else {
        until = blockedUntil(e)
        error.value = e
        status.value = 'error'
      }
      onError(e)
    }
  }

  async function loadMore(): Promise<void> {
    if (!hasNext.value || more.value === 'loading' || status.value !== 'ready') return
    const mine = seq
    more.value = 'loading'
    try {
      const page = await fetchPage(cursor, controller.signal)
      if (mine !== seq) return
      const seen = new Set(items.value.map((i) => i.id))
      items.value = [...items.value, ...page.items.filter((i) => !seen.has(i.id))]
      cursor = page.nextCursor
      hasNext.value = page.hasNext
      more.value = 'idle'
    } catch (e) {
      if (mine !== seq || ignorable(e)) return
      more.value = 'error'
      onError(e)
    }
  }

  function patch(id: number, change: Partial<T>): void {
    items.value = items.value.map((i) => (i.id === id ? { ...i, ...change } : i))
  }

  /** 실패 안내(CardFailure)가 쓰는 모양. */
  const failure = {
    get error() {
      return error.value
    },
    blockedSeconds: () => Math.max(0, Math.ceil((until - Date.now()) / 1000)),
  }

  const offSession = onSessionEnd(clear)
  onScopeDispose(() => {
    offSession()
    begin()
  })
  return { items, status, failure, hasNext, more, staleList, load, loadMore, patch }
}
