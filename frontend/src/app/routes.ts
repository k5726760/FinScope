// 라우트 정의(P7_FINAL_UI_SPEC §5.1). 이메일 링크 경로(/email-verification, /password-reset)는 백엔드 AccountTokenPurpose와 같아야 한다.
import type { RouteRecordRaw } from 'vue-router'
import type { RouteAccess } from './guards'

declare module 'vue-router' {
  interface RouteMeta {
    title?: string
    access?: RouteAccess
    /** auto: 로그인 상태면 앱 셸, 아니면 공개 레이아웃(공지·404처럼 두 상태에서 모두 여는 화면) */
    layout?: 'app' | 'public' | 'bare' | 'auto'
  }
}

const Pending = () => import('@/views/PendingView.vue')

export const routes: RouteRecordRaw[] = [
  { path: '/', component: () => import('@/features/landing/LandingView.vue'), meta: { title: 'FinScope', access: 'public', layout: 'public' } },
  { path: '/login', component: () => import('@/features/auth/LoginView.vue'), meta: { title: '로그인', access: 'guest', layout: 'public' } },
  { path: '/signup', component: () => import('@/features/auth/SignupView.vue'), meta: { title: '회원가입', access: 'guest', layout: 'public' } },
  { path: '/email-verification', component: () => import('@/features/auth/EmailVerificationView.vue'), meta: { title: '이메일 인증', access: 'public', layout: 'public' } },
  { path: '/password-reset', component: () => import('@/features/auth/PasswordResetView.vue'), meta: { title: '비밀번호 재설정', access: 'public', layout: 'public' } },
  { path: '/maintenance', component: () => import('@/views/MaintenanceView.vue'), meta: { title: '서비스 점검 안내', access: 'public', layout: 'public' } },
  { path: '/notices', component: () => import('@/features/notices/NoticeListView.vue'), meta: { title: '공지사항', access: 'public', layout: 'auto' } },
  {
    path: '/notices/maintenance/:id',
    component: () => import('@/features/notices/MaintenanceNoticeDetailView.vue'),
    meta: { title: '공지사항', access: 'public', layout: 'auto' },
  },
  { path: '/notices/:id', component: () => import('@/features/notices/NoticeDetailView.vue'), meta: { title: '공지사항', access: 'public', layout: 'auto' } },
  { path: '/verify-required', component: () => import('@/features/auth/VerifyRequiredView.vue'), meta: { title: '이메일 인증 안내', access: 'user', layout: 'app' } },
  // 미인증도 들어온다(§8.1.0). 금융 화면을 만들지는 HomeView가 정한다.
  { path: '/home', component: () => import('@/features/home/HomeView.vue'), meta: { title: '홈', access: 'user', layout: 'app' } },
  { path: '/transactions', component: () => import('@/features/transactions/TransactionsView.vue'), meta: { title: '거래 내역', access: 'verified', layout: 'app' } },
  { path: '/transactions/import', component: () => import('@/features/imports/ImportView.vue'), meta: { title: 'CSV 업로드', access: 'verified', layout: 'app' } },
  { path: '/spending', component: () => import('@/features/spending/SpendingView.vue'), meta: { title: '소비 분석', access: 'verified', layout: 'app' } },
  { path: '/balance', component: () => import('@/features/balance/BalanceView.vue'), meta: { title: '잔액 전망', access: 'verified', layout: 'app' } },
  { path: '/income-simulation', component: () => import('@/features/income/IncomeView.vue'), meta: { title: '소득 변화 분석', access: 'verified', layout: 'app' } },
  { path: '/finance', component: () => import('@/features/finance/FinanceView.vue'), meta: { title: '내 재무정보', access: 'verified', layout: 'app' } },
  { path: '/alerts', component: Pending, meta: { title: '알림', access: 'verified', layout: 'app' } },
  { path: '/mypage', component: () => import('@/features/mypage/MyPageView.vue'), meta: { title: '마이페이지', access: 'user', layout: 'app' } },
  { path: '/more', component: () => import('@/views/MoreView.vue'), meta: { title: '더보기', access: 'user', layout: 'app' } },
  { path: '/admin', component: Pending, meta: { title: '관리자', access: 'admin', layout: 'app' } },
  ...(import.meta.env.DEV
    ? [
        {
          path: '/dev/foundation',
          component: () => import('@/dev/FoundationPreview.vue'),
          meta: { title: '공통 기반 확인(개발 전용)', access: 'public', layout: 'app' },
        } satisfies RouteRecordRaw,
      ]
    : []),
  { path: '/:pathMatch(.*)*', component: () => import('@/views/NotFoundView.vue'), meta: { title: '페이지 없음', access: 'public', layout: 'auto' } },
]
