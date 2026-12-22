// 메인 홈페이지 자동 전환 장면(확정 순서: 홈 → 거래 내역 → 소비 분석 → 잔액 전망 → 소득 변화 분석).
// 이미지는 public/landing/ 원본 복사본(SOURCE.md). 이미지 속 수치는 디자인용 가상 데이터다.
export interface LandingScene {
  label: string
  src: string
}

export const SCENE_WIDTH = 1586
export const SCENE_HEIGHT = 992

export const LANDING_SCENES: readonly LandingScene[] = [
  { label: '홈', src: '/landing/scene-1-home.png' },
  { label: '거래 내역', src: '/landing/scene-2-transactions.png' },
  { label: '소비 분석', src: '/landing/scene-3-spending.png' },
  { label: '잔액 전망', src: '/landing/scene-4-balance.png' },
  { label: '소득 변화 분석', src: '/landing/scene-5-income.png' },
]
