<script setup lang="ts">
import { computed } from 'vue'
import { RouterView, useRoute } from 'vue-router'
import AppShell from '@/components/layout/AppShell.vue'
import PublicLayout from '@/components/layout/PublicLayout.vue'
import { useAuthStore } from '@/stores/auth'

const route = useRoute()
const auth = useAuthStore()
const layout = computed(() => {
  const kind = route.meta.layout ?? 'app'
  return kind === 'auto' ? (auth.isAuthenticated ? 'app' : 'public') : kind
})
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
