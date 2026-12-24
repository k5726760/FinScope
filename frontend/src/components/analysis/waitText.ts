// 분석 대기 문구([명세] P7_FINAL_UI_SPEC §7.1 확정).
import type { WaitPhase } from '@/composables/useAnalysisWaitCoordinator'

export const WAIT_TEXT = {
  analyzing: '거래 내역을 분석하고 있습니다.',
  slow: '분석에 시간이 걸리고 있습니다.',
  auto: '분석이 완료되면 결과가 자동으로 표시됩니다.',
  manual: '분석 결과를 다시 확인해 주세요.',
  recheck: '다시 확인하기',
} as const

export function waitMessage(phase: WaitPhase): { title: string; detail: string } {
  return { title: phase === 'long' ? WAIT_TEXT.slow : WAIT_TEXT.analyzing, detail: phase === 'stopped' ? WAIT_TEXT.manual : WAIT_TEXT.auto }
}
