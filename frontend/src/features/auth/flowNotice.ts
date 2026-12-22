// 화면 사이에 한 번만 전달하는 안내(메모리 전용, 주소·저장소에 남기지 않는다). 읽으면 지워진다.
// - session-expired: 사용 중 401로 세션이 끝나 로그인 화면으로 온 경우
// - signup-login-required: 회원가입은 됐지만 자동 로그인이 실패한 경우(이메일만 넘긴다, 비밀번호는 넘기지 않는다)
export type FlowNotice = { kind: 'session-expired' } | { kind: 'signup-login-required'; email: string }

let pending: FlowNotice | null = null

export function setFlowNotice(notice: FlowNotice): void {
  pending = notice
}

export function takeFlowNotice(): FlowNotice | null {
  const n = pending
  pending = null
  return n
}
