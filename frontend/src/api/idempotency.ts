// Idempotency-Key 규칙(P7_UI_DESIGN §7, 명세 §6.6): 제출 버튼을 누를 때 만들고, 응답을 받지 못한 같은 본문의 재시도에만 같은 키를 쓴다.
// 본문이 바뀌면 새 키. 키·본문을 로그에 남기지 않는다.

/** UUID v4. crypto.randomUUID가 없으면 crypto.getRandomValues로 만든다(Math.random은 쓰지 않는다). */
export function newIdempotencyKey(): string {
  const c = globalThis.crypto
  if (typeof c?.randomUUID === 'function') return c.randomUUID()
  const b = new Uint8Array(16)
  c.getRandomValues(b)
  b[6] = (b[6]! & 0x0f) | 0x40
  b[8] = (b[8]! & 0x3f) | 0x80
  const h = Array.from(b, (x) => x.toString(16).padStart(2, '0')).join('')
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`
}

export interface KeyedSubmission {
  key: string
  /** 같은 본문인지 비교하는 값(본문을 정해진 순서로 직렬화한 문자열) */
  fingerprint: string
}

/** 이전 제출과 본문이 같으면 같은 키, 다르거나 이전 제출이 없으면 새 키. */
export function keyForSubmission(previous: KeyedSubmission | null, fingerprint: string): KeyedSubmission {
  if (previous && previous.fingerprint === fingerprint) return previous
  return { key: newIdempotencyKey(), fingerprint }
}
