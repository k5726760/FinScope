<script setup lang="ts">
// 홈 카드 틀: 제목, 상세 이동 링크, 본문. 상태가 바뀌어 누른 버튼이 사라지면 포커스를 제목으로 옮긴다.
import { ref } from 'vue'
import { RouterLink } from 'vue-router'
import { useKeepFocus } from './useKeepFocus'

const props = withDefaults(
  defineProps<{
    id: string
    title: string
    /** 카드 상태. 바뀔 때만 포커스를 확인한다 */
    state?: string
    busy?: boolean
    to?: string | null
    linkText?: string
  }>(),
  { state: '', busy: false, to: null, linkText: '' },
)

const root = ref<HTMLElement | null>(null)
const heading = ref<HTMLElement | null>(null)
useKeepFocus(root, () => heading.value, () => props.state)
</script>

<template>
  <section ref="root" class="card home-card" :aria-labelledby="id" :aria-busy="busy ? 'true' : undefined">
    <div class="home-card__head">
      <h2 :id="id" ref="heading" class="home-card__title" tabindex="-1">{{ title }}</h2>
      <RouterLink v-if="to" :to="to" class="home-card__link">
        <span class="visually-hidden">{{ title }}&nbsp;</span>{{ linkText }}<span aria-hidden="true">&nbsp;›</span>
      </RouterLink>
    </div>
    <slot />
  </section>
</template>

<style scoped>
.home-card {
  display: flex;
  flex-direction: column;
  padding: 22px;
}

.home-card__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  min-height: 28px;
  margin-bottom: 14px;
}

.home-card__title {
  font-size: 21px;
  font-weight: var(--fw-bold);
  letter-spacing: -0.4px;
}

.home-card__title:focus:not(:focus-visible) {
  outline: none;
}

/* 줄 높이는 그대로 두고 누를 수 있는 영역만 44px로 넓힌다. */
.home-card__link {
  scroll-margin: 84px 0 100px;
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-min);
  margin: -8px 0;
  border-radius: 6px;
  font-size: var(--fs-sm);
  font-weight: 550;
  text-decoration: none;
  white-space: nowrap;
}

.home-card__link:hover {
  text-decoration: underline;
  text-underline-offset: 3px;
}

@media (max-width: 760px) {
  .home-card {
    padding: 17px 16px;
    border-radius: 10px;
  }

  .home-card__title {
    font-size: 18px;
  }
}
</style>
