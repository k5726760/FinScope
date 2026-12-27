<script setup lang="ts">
// 관리자 권한(GET /admin/admins, 권한 회수). 권한 부여는 GrantAdmin이 대상 회원을 확인한 뒤에만 한다.
import { onScopeDispose, ref } from 'vue'
import { useRouter } from 'vue-router'
import BaseButton from '@/components/base/BaseButton.vue'
import { fetchAdmins, revokeAdmin } from '@/api/endpoints/admin'
import type { AdminMember } from '@/api/types'
import { focusMainIfLost } from '@/app/logout'
import { onSessionEnd } from '@/app/session'
import CardFailure from '@/features/home/CardFailure.vue'
import { endSessionAt } from '@/features/mypage/sessionEnd'
import { useAuthStore } from '@/stores/auth'
import { formatKstDate } from '@/utils/format'
import AdminTable from './AdminTable.vue'
import ConfirmDialog from './ConfirmDialog.vue'
import GrantAdmin from './GrantAdmin.vue'
import { ADMIN_TEXT as T } from './texts'
import { useResource } from './useResource'

const auth = useAuthStore()
const router = useRouter()
const { data: members, status, failure, load } = useResource(fetchAdmins)
void load()

const target = ref<AdminMember | null>(null)
const done = ref('')
let changed = false

const COLUMNS = [
  { key: 'email', label: T.email, main: true },
  { key: 'nickname', label: T.nickname, width: '19%' },
  { key: 'userId', label: T.userId, width: '13%' },
  { key: 'grantedAt', label: T.grantedAt, width: '15%' },
  { key: 'action', label: T.action, width: '140px' },
] as const

function open(m: AdminMember): void {
  done.value = ''
  target.value = m
}

async function send(): Promise<void> {
  if (target.value) changed = await revokeAdmin(target.value.userId)
}

async function onDone(): Promise<void> {
  const m = target.value
  target.value = null
  // 서버가 이 회원의 토큰을 모두 무효로 했다. 내 권한이면 지금 세션을 끝낸다.
  if (changed && m?.userId === auth.me?.userId) {
    await endSessionAt(router, '/login', null)
    return
  }
  done.value = changed ? T.revoked : T.notAdmin
  await load()
  await focusMainIfLost()
}

/** 결과를 목록에서도 확인할 수 있게 다시 읽는다. */
async function onGranted(granted: boolean): Promise<void> {
  done.value = granted ? T.granted : T.alreadyAdmin
  await load()
  await focusMainIfLost()
}

async function onClose(refresh: boolean): Promise<void> {
  target.value = null
  if (!refresh) return
  await load()
  await focusMainIfLost()
}

onScopeDispose(
  onSessionEnd(() => {
    target.value = null
    done.value = ''
  }),
)
</script>

<template>
  <div class="page">
    <CardFailure v-if="status === 'error'" :title="T.membersFailed" :source="failure" @retry="load" />
    <p v-else-if="!members" class="state" role="status">{{ T.loading }}</p>
    <template v-else>
      <p class="bar__text num">{{ T.membersCount(members.length) }}</p>
      <AdminTable :label="T.membersCount(members.length)" :columns="COLUMNS" :items="members" :item-key="(m) => m.userId">
        <template #email="{ item }"
          ><span class="strong">{{ item.email }}</span
          ><span v-if="item.userId === auth.me?.userId" class="mine">{{ T.me }}</span></template
        >
        <template #nickname="{ item }"><span :class="{ sub: item.nickname === null }">{{ item.nickname ?? T.noNickname }}</span></template>
        <template #userId="{ item }"><span class="num">{{ item.userId }}</span></template>
        <template #grantedAt="{ item }"><span class="num" :class="{ sub: item.grantedAt === null }">{{ formatKstDate(item.grantedAt) ?? T.noRecord }}</span></template>
        <template #action="{ item }"
          ><BaseButton variant="secondary" :disabled="members.length === 1" :aria-describedby="members.length === 1 ? 'last-admin' : undefined" :aria-label="`${item.email} ${T.revoke}`" @click="open(item)">{{
            T.revoke
          }}</BaseButton></template
        >
      </AdminTable>
      <p v-if="members.length === 1" id="last-admin" class="note">{{ T.lastAdmin }}</p>
    </template>
    <p class="done" role="status">{{ done }}</p>
    <GrantAdmin v-if="members || status === 'error'" @start="done = ''" @done="onGranted" @refresh="onClose(true)" />

    <ConfirmDialog v-if="target" :title="T.revokeTitle" :confirm-label="T.revoke" danger :task="send" @close="onClose" @done="onDone">
      <dl class="facts">
        <dt>{{ T.email }}</dt>
        <dd>{{ target.email }}</dd>
        <dt>{{ T.userId }}</dt>
        <dd class="num">{{ target.userId }}</dd>
      </dl>
      <p>{{ target.userId === auth.me?.userId ? T.revokeSelf : T.revokeDetail }}</p>
    </ConfirmDialog>
  </div>
</template>

<style scoped src="./admin.css"></style>
<style scoped>
.strong {
  font-weight: var(--fw-semibold);
}

.mine {
  margin-left: 8px;
  color: var(--c-brand);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
}
</style>
