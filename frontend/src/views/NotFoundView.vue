<script setup lang="ts">
import { RouterLink } from 'vue-router'
</script>

<template>
  <section class="not-found">
    <h1>페이지를 찾을 수 없습니다.</h1>
    <p>주소가 바뀌었거나 없는 페이지입니다.</p>
    <RouterLink to="/">처음 화면으로</RouterLink>
  </section>
</template>

<style scoped>
.not-found {
  display: grid;
  gap: 12px;
  justify-items: start;
}

.not-found p {
  color: var(--c-muted);
}

.not-found a {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-min);
}
</style>
