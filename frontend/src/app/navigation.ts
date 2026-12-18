// 메뉴 구성(P7_FINAL_UI_SPEC §3, 최종 디자인). 라벨·순서를 바꾸려면 명세서를 먼저 바꾼다.
import type { IconName } from '@/components/base/icons'

export interface NavItem {
  to: string
  label: string
  icon: IconName
  adminOnly?: boolean
}

/** PC·태블릿 사이드바: 로고 아래 공지사항, 주 메뉴, 맨 아래 설정. */
export const SIDE_NOTICE: NavItem = { to: '/notices', label: '공지사항', icon: 'notice' }
export const SIDE_MAIN: NavItem[] = [
  { to: '/home', label: '홈', icon: 'home' },
  { to: '/transactions', label: '거래 내역', icon: 'list' },
  { to: '/spending', label: '소비 분석', icon: 'searchchart' },
  { to: '/balance', label: '잔액 전망', icon: 'trend' },
  { to: '/income-simulation', label: '소득 변화 분석', icon: 'ledger' },
  { to: '/finance', label: '내 재무정보', icon: 'wallet' },
]
export const SIDE_SETTINGS: NavItem = { to: '/mypage', label: '마이페이지', icon: 'settings' }

/** 모바일 하단 내비게이션 5개. */
export const BOTTOM_NAV: NavItem[] = [
  { to: '/home', label: '홈', icon: 'home' },
  { to: '/transactions', label: '거래 내역', icon: 'list' },
  { to: '/spending', label: '소비 분석', icon: 'searchchart' },
  { to: '/balance', label: '잔액 전망', icon: 'trend' },
  { to: '/more', label: '더보기', icon: 'more' },
]

/** 모바일 더보기 목록. 관리자 항목은 ROLE_ADMIN일 때만 렌더링한다. */
export const MORE_ITEMS: NavItem[] = [
  { to: '/income-simulation', label: '소득 변화 분석', icon: 'ledger' },
  { to: '/finance', label: '내 재무정보', icon: 'wallet' },
  { to: '/notices', label: '공지사항', icon: 'notice' },
  { to: '/alerts', label: '알림', icon: 'bell' },
  { to: '/mypage', label: '마이페이지', icon: 'settings' },
  { to: '/admin', label: '관리자', icon: 'user', adminOnly: true },
]

/** 하단 내비게이션에서 '더보기'를 선택 상태로 보여 줄 경로. */
export function bottomNavKey(path: string): string {
  const direct = BOTTOM_NAV.find((i) => i.to !== '/more' && (path === i.to || path.startsWith(i.to + '/')))
  return direct ? direct.to : '/more'
}
