<script setup lang="ts">
import { computed } from 'vue'
import { RouterView, useRoute } from 'vue-router'
import AppShell from '@/components/layout/AppShell.vue'
import PublicLayout from '@/components/layout/PublicLayout.vue'

const route = useRoute()
const layout = computed(() => route.meta.layout ?? 'app')
</script>

<template>
  <AppShell v-if="layout === 'app'"><RouterView /></AppShell>
  <PublicLayout v-else-if="layout === 'public'"><RouterView /></PublicLayout>
  <main v-else id="main" class="bare"><RouterView /></main>
</template>

<style scoped>
.bare {
  max-width: 720px;
  margin: 0 auto;
  padding: 48px 16px;
}
</style>
