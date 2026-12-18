// 세션 세대(epoch). 로그인·로그아웃·계정 전환마다 한 번 올린다.
// 세대가 바뀌면 진행 중인 요청을 모두 취소하고, 늦게 도착한 이전 세대 응답은 버리고,
// 사용자별 상태(스토어·타이머·Object URL 등)는 등록된 정리 함수로 비운다(P7_FINAL_UI_SPEC §8.1).

let epoch = 0
let controller = new AbortController()
const cleanups = new Set<() => void>()

export function currentEpoch(): number {
  return epoch
}

/** 현재 세대가 끝나면 abort되는 신호. 요청마다 붙인다. */
export function epochSignal(): AbortSignal {
  return controller.signal
}

/** 세대를 올린다. 이전 세대의 요청 취소 → 정리 함수 실행 순서. 정리 함수 하나가 실패해도 나머지는 실행한다. */
export function advanceEpoch(): number {
  epoch += 1
  controller.abort()
  controller = new AbortController()
  const errors: unknown[] = []
  for (const cleanup of Array.from(cleanups)) {
    try {
      cleanup()
    } catch (e) {
      errors.push(e)
    }
  }
  if (errors.length > 0) {
    // 정리 실패는 숨기지 않되, 사용자 데이터(내용)는 남기지 않는다.
    console.error(`세션 정리 함수 ${errors.length}개가 실패했습니다.`)
  }
  return epoch
}

/** 세대가 바뀔 때 실행할 정리 함수를 등록한다. 반환값으로 해제한다. */
export function onSessionEnd(cleanup: () => void): () => void {
  cleanups.add(cleanup)
  return () => cleanups.delete(cleanup)
}
