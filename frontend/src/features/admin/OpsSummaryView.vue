<script setup lang="ts">
// 운영 현황(GET /admin/ops/summary): 집계만 보여 준다. 문제를 먼저 알 수 있게 서비스 상태와 최종 실패를 위에 둔다.
import { computed } from 'vue'
import BaseButton from '@/components/base/BaseButton.vue'
import { fetchOpsSummary } from '@/api/endpoints/admin'
import CardFailure from '@/features/home/CardFailure.vue'
import { ADMIN_TEXT as T } from './texts'
import { useResource } from './useResource'

const { data, status, failure, load } = useResource(fetchOpsSummary)
void load()

const num = (n: number) => n.toLocaleString('ko-KR')
const tables = computed(() => {
  const d = data.value
  if (!d) return []
  const o = d.outboxStatusCounts
  const i = d.importStatusCounts
  return [
    {
      name: T.opsOutbox,
      rows: [
        [T.pending, o.PENDING],
        [T.running, o.PROCESSING],
        [T.done, o.PUBLISHED],
        [T.dead, o.DEAD],
      ] as const,
    },
    {
      name: T.opsImports,
      rows: [
        [T.pending, i.PENDING],
        [T.running, i.PROCESSING],
        [T.done, i.COMPLETED],
        [T.failed, i.FAILED],
      ] as const,
    },
  ]
})
</script>

<template>
  <div class="page">
    <CardFailure v-if="status === 'error'" :title="T.opsFailed" :source="failure" @retry="load" />
    <p v-else-if="!data" class="state" role="status">{{ T.loading }}</p>
    <template v-else>
      <div class="top">
        <dl class="summary">
          <div>
            <dt>{{ T.opsStatus }}</dt>
            <dd :class="{ warn: data.serviceMode !== 'OFF' }">{{ T.opsMode[data.serviceMode] }}</dd>
          </div>
          <div>
            <dt>{{ T.opsDead }}</dt>
            <dd class="num" :class="{ danger: data.deadCount > 0 }">{{ num(data.deadCount) }}건</dd>
          </div>
          <div>
            <dt>{{ T.opsUsers }}</dt>
            <dd class="num">{{ num(data.userCount) }}명</dd>
          </div>
        </dl>
        <BaseButton variant="secondary" :loading="status === 'loading'" @click="load">{{ T.refresh }}</BaseButton>
      </div>
      <div class="tables">
        <table v-for="t in tables" :key="t.name" class="counts">
          <caption>
            {{ t.name }}
          </caption>
          <thead class="visually-hidden">
            <tr>
              <th scope="col">{{ T.opsState }}</th>
              <th scope="col">{{ T.opsCount }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="[name, n] in t.rows" :key="name">
              <th scope="row">{{ name }}</th>
              <td class="num">{{ num(n) }}건</td>
            </tr>
          </tbody>
        </table>
      </div>
    </template>
  </div>
</template>

<style scoped src="./admin.css"></style>
<style scoped>
.top {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
}

.summary {
  display: flex;
  flex-wrap: wrap;
  gap: 16px 56px;
  margin: 0;
}

.summary dt {
  color: var(--c-muted);
}

.summary dd {
  margin: 2px 0 0;
  color: var(--c-ink);
  font-size: var(--fs-xl);
  font-weight: var(--fw-bold);
}

.summary .warn {
  color: var(--c-warn);
}

.summary .danger {
  color: var(--c-danger);
}

.tables {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 20px 40px;
  margin-top: 8px;
}

.counts {
  width: 100%;
  border-collapse: collapse;
}

.counts caption {
  padding-bottom: 10px;
  color: var(--c-ink);
  font-size: var(--fs-lg);
  font-weight: var(--fw-bold);
  text-align: left;
}

.counts tbody th,
.counts td {
  padding: 12px 4px;
  border-top: 1px solid var(--c-line);
  font-weight: var(--fw-regular);
  text-align: left;
}

.counts td {
  color: var(--c-ink);
  text-align: right;
}

@media (max-width: 760px) {
  .summary {
    display: grid;
    gap: 14px;
  }

  .tables {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
