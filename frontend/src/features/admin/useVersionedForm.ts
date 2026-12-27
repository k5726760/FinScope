// 관리자 입력 화면 공통: 버전이 있는 자료를 읽고 고친다.
// - 저장은 버튼을 누를 때 한 번만 보낸다. 409(다른 관리자가 먼저 수정)나 결과를 알 수 없는 실패면 입력을 그대로 두고 최신 내용만 한 번 다시 읽는다.
// - 저장하지 않은 입력이 있으면 화면을 나가기 전에 확인한다. 로그아웃하면 비운다.
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, type Ref } from 'vue'
import { onBeforeRouteLeave } from 'vue-router'
import type { Versioned } from '@/api/endpoints/admin'
import { isApiError } from '@/api/errors'
import { onSessionEnd } from '@/app/session'
import { blockedUntil } from '@/composables/useCursorList'
import type { AuthFeedback } from '@/features/auth/feedback'
import { useAuthSubmit } from '@/features/auth/useAuthSubmit'
import { isUndetermined } from '@/features/mypage/outcome'
import type { SaveNotice } from '@/features/mypage/useProfileSave'
import { useAuthStore } from '@/stores/auth'
import { clearFlash } from './flash'
import { ADMIN_TEXT as T } from './texts'

const SYSTEM_PATHS = new Set(['/login', '/verify-required', '/maintenance'])

interface Options<T, F> {
  /** 서버 errors[].field 중 입력란에 붙일 이름 */
  fields: readonly string[]
  empty: () => F
  toForm: (item: T) => F
  /** 입력란 이름 → 문구. 문제가 없으면 빈 객체 */
  validate: (form: F) => Record<string, string>
  /** 없으면 새로 만드는 화면 */
  fetch: ((signal: AbortSignal) => Promise<Versioned<T>>) | null
}

export function useVersionedForm<T, F extends object>(o: Options<T, F>) {
  const auth = useAuthStore()
  const submit = useAuthSubmit(o.fields)
  const status = ref<'loading' | 'ready' | 'missing' | 'error'>(o.fetch ? 'loading' : 'ready')
  const error = shallowRef<unknown>(null)
  const item = shallowRef<T | null>(null) as Ref<T | null>
  const form = ref(o.empty()) as Ref<F>
  const base = ref(o.empty()) as Ref<F>
  const notice = ref<SaveNotice | null>(null)
  const saved = ref('')
  const refreshing = ref(false)
  const root = ref<HTMLElement | null>(null)
  let etag: string | null = null
  let until = 0
  let controller = new AbortController()

  const same = (a: F, b: F) => JSON.stringify(a) === JSON.stringify(b)
  const dirty = computed(() => !same(form.value, base.value))
  const busy = computed(() => submit.submitting.value || refreshing.value)
  const blocked = computed(() => submit.blocked.value || refreshing.value)

  function hold(next: Versioned<T>): void {
    item.value = next.item
    etag = next.etag
    base.value = o.toForm(next.item)
  }

  /** 서버 응답을 화면의 기준으로 삼는다(입력도 응답 값으로 바꾼다). */
  function apply(next: Versioned<T>): void {
    hold(next)
    form.value = o.toForm(next.item)
    notice.value = null
    submit.clearMessages()
  }

  async function load(): Promise<void> {
    if (!o.fetch) return
    controller.abort()
    const mine = (controller = new AbortController())
    status.value = 'loading'
    try {
      const next = await o.fetch(mine.signal)
      if (mine !== controller) return
      apply(next)
      status.value = 'ready'
    } catch (e) {
      if (mine !== controller || (isApiError(e) && e.isIgnorable)) return
      if (isApiError(e) && e.status === 404) {
        status.value = 'missing'
        return
      }
      until = blockedUntil(e)
      error.value = e
      status.value = 'error'
    }
  }

  /** 입력은 그대로 두고 최신 내용과 ETag만 다시 읽는다. 바꾼 입력이 없었으면 화면을 최신 내용으로 맞춘다. */
  async function recheck(title: string = T.latestLoaded, always = false): Promise<void> {
    if (!o.fetch) return
    const mine = controller
    const keep = always || dirty.value
    refreshing.value = true
    try {
      const next = await o.fetch(mine.signal)
      if (mine !== controller) return
      if (!keep) {
        apply(next)
        return
      }
      hold(next)
      const equal = !dirty.value
      notice.value = { title, detail: equal ? T.latestSame : T.latestKept, latest: !equal }
    } catch (e) {
      if (mine !== controller || (isApiError(e) && e.isIgnorable)) return
      notice.value = { title, detail: T.latestFailed, latest: false }
    } finally {
      refreshing.value = false
    }
  }

  function useLatest(): void {
    form.value = { ...base.value }
    notice.value = null
    submit.clearMessages()
  }

  async function focusError(): Promise<void> {
    await nextTick()
    root.value?.querySelector<HTMLElement>('[aria-invalid="true"]')?.focus()
  }

  /** 입력을 확인한다. 문제가 있으면 입력란에 표시하고 false. */
  function check(): boolean {
    saved.value = ''
    clearFlash()
    submit.clearMessages()
    const errors = o.validate(form.value)
    if (Object.keys(errors).length === 0) return true
    submit.fields.value = errors
    void focusError()
    return false
  }

  /** 성공하면 응답을 돌려준다. 실패·무시면 null. */
  async function save(send: (etag: string) => Promise<Versioned<T>>): Promise<Versioned<T> | null> {
    if (blocked.value || !check()) return null
    notice.value = null
    let result: Versioned<T> | null = null
    let failed: AuthFeedback | null = null
    const trigger = document.activeElement
    await submit.run(
      async () => {
        const next = await send(etag ?? '')
        apply(next)
        result = next
      },
      (fb) => {
        failed = fb
      },
    )
    const fb = failed as AuthFeedback | null
    if (fb && auth.isAuthenticated) {
      const title = submit.formError.value
      if (fb.code === 'CONCURRENT_MODIFICATION' || isUndetermined(fb)) {
        submit.clearMessages()
        if (o.fetch) await recheck(fb.code === 'CONCURRENT_MODIFICATION' && title ? title : T.unknownSave, true)
        else notice.value = { title: T.unknownCreate, detail: '', latest: false }
      } else if (Object.keys(fb.fields).length > 0) await focusError()
    }
    await nextTick()
    // 저장 중 비활성된 버튼은 포커스를 잃는다.
    if (document.activeElement === document.body && trigger instanceof HTMLElement && trigger.isConnected) trigger.focus({ preventScroll: true })
    return result
  }

  function onBeforeUnload(e: BeforeUnloadEvent): void {
    if (!dirty.value && !busy.value) return
    e.preventDefault()
    e.returnValue = ''
  }

  onBeforeRouteLeave((to) => {
    if ((!dirty.value && !busy.value) || !auth.isAuthenticated || SYSTEM_PATHS.has(to.path)) return true
    return window.confirm(T.leaveConfirm)
  })

  const failure = {
    get error() {
      return error.value
    },
    blockedSeconds: () => Math.max(0, Math.ceil((until - Date.now()) / 1000)),
  }

  const offSession = onSessionEnd(() => {
    controller.abort()
    controller = new AbortController()
    item.value = null
    etag = null
    form.value = o.empty()
    base.value = o.empty()
    notice.value = null
    saved.value = ''
    refreshing.value = false
    status.value = 'loading'
  })
  onMounted(() => {
    window.addEventListener('beforeunload', onBeforeUnload)
    void load()
  })
  onBeforeUnmount(() => {
    offSession()
    controller.abort()
    window.removeEventListener('beforeunload', onBeforeUnload)
  })

  /** 확인 창에서 보내는 요청(게시·삭제·취소·점검 시작과 종료)이 쓰는 If-Match. */
  const currentEtag = () => etag ?? ''

  return { ...submit, status, failure, item, form, dirty, busy, blocked, notice, saved, root, load, apply, recheck, useLatest, check, save, currentEtag }
}
