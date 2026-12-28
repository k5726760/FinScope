<script setup lang="ts">
// 화면 파일을 불러오지 못했을 때의 안내. 지금 화면은 지우지 않고 그 위에 보여 준다.
// [다시 시도]는 같은 화면으로 한 번 더 이동할 뿐이다(로그인·권한·점검 확인을 그대로 거친다). 페이지를 새로 고치지 않는다.
import { nextTick, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import BaseButton from '@/components/base/BaseButton.vue'
import StatusMessage from '@/components/base/StatusMessage.vue'
import { failedRoute } from '@/app/loadFailure'
import { focusMainIfLost } from '@/app/logout'

const router = useRouter()
const root = ref<HTMLElement | null>(null)
const loading = ref(false)
const again = ref(false)

watch(
  failedRoute,
  async (to) => {
    if (!to) {
      again.value = false
      return
    }
    await nextTick()
    // 긴 화면을 내려 본 상태에서도 안내가 보이게 한다. 초점은 옮기지 않는다.
    root.value?.scrollIntoView?.({ block: 'nearest' })
  },
  { immediate: true },
)

async function retry(): Promise<void> {
  const to = failedRoute.value
  if (!to || loading.value) return
  loading.value = true
  try {
    await router.push(to.fullPath)
  } catch {
    again.value = true
  }
  loading.value = false
  await nextTick()
  if (failedRoute.value) {
    if (document.activeElement === document.body) root.value?.querySelector('button')?.focus({ preventScroll: true })
  } else await focusMainIfLost()
}
</script>

<template>
  <section v-if="failedRoute" ref="root" class="load-failed" aria-label="화면 불러오기 오류">
    <StatusMessage
      title="화면을 불러오지 못했습니다."
      :detail="again ? '문제가 계속되면 페이지를 새로고침해 주세요.' : '잠시 후 다시 시도해 주세요.'"
      tone="danger"
      live="assertive"
    />
    <BaseButton variant="secondary" :loading="loading" @click="retry">{{ loading ? '불러오는 중' : '다시 시도' }}</BaseButton>
  </section>
</template>

<style scoped>
.load-failed {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px 20px;
  box-sizing: border-box;
  max-width: 1146px;
  margin: 0 auto 20px;
  padding: 16px 20px;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-control);
  background: var(--c-warn-bg);
  word-break: keep-all;
  scroll-margin: 124px 0 100px;
}
</style>
