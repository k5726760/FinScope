<script setup lang="ts">
// P7-1 자리 화면. 각 화면은 해당 단계(P7-2~P7-10)에서 이 자리를 실제 화면으로 바꾼다.
import { computed } from 'vue'
import { useRoute } from 'vue-router'

const route = useRoute()
const title = computed(() => (typeof route.meta.title === 'string' ? route.meta.title : 'FinScope'))
</script>

<template>
  <section class="card pending" :aria-labelledby="'pending-title'">
    <h2 id="pending-title" class="pending__title">{{ title }}</h2>
    <p class="pending__text">이 화면은 다음 구현 단계에서 제공됩니다.</p>
  </section>
</template>

<style scoped>
.pending {
  display: grid;
  gap: 8px;
}

.pending__title {
  font-size: 21px;
}

.pending__text {
  color: var(--c-muted);
}
</style>
