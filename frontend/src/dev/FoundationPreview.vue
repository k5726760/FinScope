<script setup lang="ts">
// 개발 전용 확인 화면(라우트는 import.meta.env.DEV일 때만 등록). 공통 컴포넌트 정렬과
// Mock 계정 전환 시 이전 요청 취소·응답 폐기를 브라우저에서 확인한다. 실제 백엔드 연동 확인이 아니다.
import { ref } from 'vue'
import BaseButton from '@/components/base/BaseButton.vue'
import MoneyText from '@/components/base/MoneyText.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import TextField from '@/components/base/TextField.vue'
import UserAvatar from '@/components/base/UserAvatar.vue'
import { currentEpoch } from '@/app/session'
import { useAuthStore } from '@/stores/auth'
import { isApiError } from '@/api/errors'

const auth = useAuthStore()
const mockOn = document.documentElement.dataset.devMock === 'on'
const name = ref('')
const amount = ref('')
const log = ref<string[]>([])

function note(line: string): void {
  log.value = [`[세대 ${currentEpoch()}] ${line}`, ...log.value].slice(0, 12)
}

async function loadMe(): Promise<void> {
  const requestedEpoch = currentEpoch()
  note('내 정보 요청 시작')
  try {
    const me = await auth.loadMe()
    note(me ? `응답 반영: ${me.nickname ?? '(닉네임 없음)'} (요청 세대 ${requestedEpoch})` : `응답 버림 또는 없음 (요청 세대 ${requestedEpoch})`)
  } catch (e) {
    note(`오류: ${isApiError(e) ? e.kind + ' ' + (e.code ?? '') : '알 수 없음'}`)
  }
}

function signIn(token: string): void {
  auth.startSession(token)
  note(`세션 시작: ${token}`)
}

async function switchDuringRequest(next: string): Promise<void> {
  const pending = loadMe()
  await new Promise((r) => setTimeout(r, 50))
  signIn(next)
  await pending
  await loadMe()
}
</script>

<template>
  <div class="preview">
    <section class="card preview__section" aria-labelledby="pv-components">
      <h2 id="pv-components">공통 컴포넌트</h2>
      <div class="preview__row">
        <BaseButton>기본 버튼</BaseButton>
        <BaseButton variant="secondary">보조 버튼</BaseButton>
        <BaseButton variant="danger">위험 버튼</BaseButton>
        <BaseButton variant="link">링크 버튼</BaseButton>
        <BaseButton disabled>비활성</BaseButton>
      </div>
      <div class="preview__fields">
        <TextField v-model="name" label="닉네임" help="2~12자로 입력해 주세요." />
        <TextField v-model="amount" label="금액" inputmode="numeric" error="금액을 입력해 주세요." required />
      </div>
      <div class="preview__row">
        <MoneyText :amount="1234567" />
        <MoneyText :amount="2500000" tone="income" show-plus />
        <MoneyText :amount="-12000" tone="signed" />
        <MoneyText :amount="14500" tone="excess" show-plus />
        <MoneyText :amount="null" fallback="계산할 수 없음" />
        <UserAvatar :size="40" alt="기본 프로필" />
      </div>
      <StatusMessage title="예산을 계산할 수 없습니다." detail="분석에 필요한 거래 정보가 부족합니다." />
    </section>

    <section class="card preview__section" aria-labelledby="pv-session">
      <h2 id="pv-session">세션·요청 격리 (Mock)</h2>
      <p v-if="!mockOn" class="preview__note">Mock이 꺼져 있습니다. VITE_USE_MOCK=true로 개발 서버를 실행해야 이 영역을 확인할 수 있습니다.</p>
      <template v-else>
        <p class="preview__note">현재 사용자: <strong data-testid="current-user">{{ auth.me?.nickname ?? (auth.isAuthenticated ? '(조회 전)' : '로그아웃') }}</strong> · 역할 {{ auth.me?.role ?? '-' }}</p>
        <div class="preview__row">
          <BaseButton variant="secondary" @click="signIn('mock.user-a.dev')">사용자 A로 시작</BaseButton>
          <BaseButton variant="secondary" @click="signIn('mock.admin.dev')">관리자로 시작</BaseButton>
          <BaseButton variant="secondary" @click="loadMe">내 정보 조회</BaseButton>
          <BaseButton @click="switchDuringRequest('mock.user-b.dev')">조회 중 사용자 B로 전환</BaseButton>
          <BaseButton variant="secondary" @click="auth.endSession(); note('세션 종료')">로그아웃</BaseButton>
        </div>
        <ol class="preview__log" aria-label="요청 기록">
          <li v-for="(line, i) in log" :key="i">{{ line }}</li>
        </ol>
      </template>
    </section>
  </div>
</template>

<style scoped>
.preview {
  display: grid;
  gap: 18px;
}

.preview__section {
  display: grid;
  gap: 16px;
}

.preview__section h2 {
  font-size: 21px;
}

.preview__row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
}

.preview__fields {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 16px;
}

.preview__note {
  color: var(--c-muted);
  font-size: var(--fs-sm);
}

.preview__log {
  margin: 0;
  padding-left: 20px;
  color: var(--c-body);
  font-size: var(--fs-sm);
}
</style>
