// 화면 사이에 한 번만 전달하는 안내(메모리 전용, 주소·저장소에 남기지 않는다). 읽으면 지워진다.
// - session-expired: 사용 중 401로 세션이 끝나 로그인 화면으로 온 경우
// - signed-up: 회원가입(201)이 끝나 메인 홈페이지로 온 경우
// - password-changed·logged-out-all: 서버가 모든 토큰을 무효로 해 로그인 화면으로 온 경우(P7-9)
// - withdrawn: 회원 탈퇴(204)가 끝나 메인 홈페이지로 온 경우(P7-9)
export type FlowNotice =
  | { kind: 'session-expired' }
  | { kind: 'signed-up' }
  | { kind: 'password-changed' }
  | { kind: 'logged-out-all' }
  | { kind: 'withdrawn' }

let pending: FlowNotice | null = null

export function setFlowNotice(notice: FlowNotice): void {
  pending = notice
}

/** only를 주면 그 종류일 때만 꺼내고, 다른 화면에 남긴 안내는 그대로 둔다. */
export function takeFlowNotice(only?: FlowNotice['kind']): FlowNotice | null {
  if (only && pending?.kind !== only) return null
  const n = pending
  pending = null
  return n
}
