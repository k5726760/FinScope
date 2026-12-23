// 업로드 이력(API §4.3, 커서 20건씩). 조회만 하며 파일을 다시 보내지 않는다.
// - 한 번에 요청 하나. 새로고침은 첫 쪽부터 다시 받고, 실패하면 이미 받은 목록을 그대로 둔다. 커서 사이에 겹친 항목은 id로 거른다.
// - 429·503은 서버 Retry-After까지 요청하지 않는다. 대기가 끝나도 자동으로 다시 요청하지 않는다.
// - 새 업로드가 접수되면(expect) 첫 쪽을 한 번 다시 받는다. 받는 중이면 끝난 뒤 한 번만 더 받고, 대기 시간 중에는 보내지 않는다.
//   접수한 업로드가 목록에 나타날 때까지는 빈 이력이라고 하지 않는다(unseen). 목록에 임의로 넣지 않는다.
// - 처리 상태 확인(useImportPolling)이 받은 최신 값은 apply로 같은 목록에 반영한다(목록을 따로 폴링하지 않는다).
// - 세션 전환·화면 이탈 때 요청을 취소하고 비우며, 늦은 응답은 순번으로 버린다.
import { computed, onScopeDispose, ref, shallowRef } from 'vue'
import { fetchImportPage } from '@/api/endpoints/imports'
import type { ImportSummary } from '@/api/types'
import { onSessionEnd } from '@/app/session'
import { useRetryAfter } from '@/composables/useRetryAfter'
import { toPollFailure } from './feedback'
import { IMPORT_TEXT as T } from './texts'
import { isFinished } from './useImportPolling'

type Stage = 'first' | 'more'

export interface HistoryFailure {
  stage: Stage
  message: string
  maintenance: boolean
  traceId: string | null
}

export function useImportHistory() {
  const items = shallowRef<ImportSummary[]>([])
  /** 첫 쪽을 한 번이라도 받았는지(빈 이력과 아직 모름을 구분한다) */
  const loaded = ref(false)
  const loading = ref<Stage | null>(null)
  const hasNext = ref(false)
  const failure = ref<HistoryFailure | null>(null)
  const wait = ref<{ stage: Stage; title: string; initialSeconds: number | null } | null>(null)
  const limit = useRetryAfter()
  /** 방금 접수한 업로드 */
  const expected = ref<number | null>(null)
  /** 접수했지만 받은 목록에서 아직 보지 못함 */
  const unseen = computed(() => expected.value !== null && !items.value.some((x) => x.importId === expected.value))

  let again = false
  let cursor: string | null = null
  let seq = 0
  let controller: AbortController | null = null
  /** 상태 확인이 알려 준 최신 값. 늦게 온 목록 응답이 예전 상태로 되돌리지 않게 한다. */
  let latest: ImportSummary | null = null

  function reset(): void {
    seq += 1
    controller?.abort()
    controller = null
    cursor = null
    latest = null
    again = false
    expected.value = null
    items.value = []
    loaded.value = false
    loading.value = null
    hasNext.value = false
    failure.value = null
    wait.value = null
    limit.clear()
  }

  function merge(list: ImportSummary[], s: ImportSummary): ImportSummary[] {
    const i = list.findIndex((x) => x.importId === s.importId)
    if (i >= 0) return isFinished(list[i]!) && !isFinished(s) ? list : list.map((x, j) => (j === i ? s : x))
    // 목록보다 새 업로드만 맨 앞에 넣는다. 더 오래된 것은 아직 받지 않은 쪽에 있다.
    return list.every((x) => x.importId < s.importId) ? [s, ...list] : list
  }

  function apply(s: ImportSummary): void {
    latest = s
    if (loaded.value) items.value = merge(items.value, s)
  }

  async function run(stage: Stage): Promise<boolean> {
    if (loading.value !== null || limit.active.value) return false
    const my = ++seq
    const ctl = new AbortController()
    controller = ctl
    loading.value = stage
    failure.value = null
    wait.value = null
    try {
      const page = await fetchImportPage(stage === 'more' ? cursor : null, ctl.signal)
      if (my !== seq) return false
      const known = stage === 'more' ? items.value : []
      const seen = new Set(known.map((x) => x.importId))
      let next = [...known, ...page.items.filter((x) => !seen.has(x.importId) && seen.add(x.importId))]
      if (latest) next = merge(next, latest)
      items.value = next
      cursor = page.nextCursor
      hasNext.value = page.hasNext
      loaded.value = true
      return true
    } catch (e) {
      if (my !== seq) return false
      const f = toPollFailure(e)
      if (f.kind === 'wait') {
        limit.start(f.seconds)
        wait.value = { stage, title: f.message, initialSeconds: f.seconds }
      } else if (f.kind !== 'ignore') {
        failure.value = {
          stage,
          message: f.kind === 'notFound' ? T.serverError : f.message,
          maintenance: f.kind === 'maintenance',
          traceId: f.kind === 'transient' || f.kind === 'fatal' ? f.traceId : null,
        }
      }
      return false
    } finally {
      if (my === seq) {
        loading.value = null
        controller = null
        const follow = again && failure.value === null && wait.value === null
        again = false
        if (follow) void run('first')
      }
    }
  }

  const refresh = (): Promise<boolean> => run('first')
  const more = async (): Promise<boolean> => (hasNext.value ? run('more') : false)

  /** 새 업로드가 접수됐다. 진행 중인 조회는 접수 전 목록일 수 있으므로 끝난 뒤 한 번 더 받는다. */
  function expect(id: number): void {
    expected.value = id
    if (loading.value !== null) again = true
    else void run('first')
  }

  const offSession = onSessionEnd(reset)
  onScopeDispose(() => {
    offSession()
    reset()
  })

  return { items, loaded, loading, hasNext, failure, wait, remaining: limit.remaining, limited: limit.active, unseen, refresh, more, apply, expect }
}
