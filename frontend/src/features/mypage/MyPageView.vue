<script setup lang="ts">
// M01 마이페이지(명세 §8.2, 시안 07·08·26). 내 정보는 인증 스토어의 GET /me 값만 쓰고, 이메일은 바꿀 수 없다.
// 이메일 인증은 기존 인증 안내 화면(/verify-required)이 맡는다. 여기서는 이동만 한다.
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { onBeforeRouteLeave } from 'vue-router'
import brandSymbol from '@/assets/brand/brand-symbol.svg'
import BaseButton from '@/components/base/BaseButton.vue'
import UserAvatar from '@/components/base/UserAvatar.vue'
import { focusMainIfLost } from '@/app/logout'
import { onSessionEnd } from '@/app/session'
import MeCheckFailed from '@/features/auth/MeCheckFailed.vue'
import VerifyCheckFailed from '@/features/auth/VerifyCheckFailed.vue'
import VerifyLink from '@/features/auth/VerifyLink.vue'
import { useVerificationRefresh } from '@/features/auth/useVerificationRefresh'
import { useAuthStore } from '@/stores/auth'
import { useProfileImageStore } from '@/stores/profileImage'
import { formatKstDate } from '@/utils/format'
import LogoutAllDialog from './LogoutAllDialog.vue'
import NicknameDialog from './NicknameDialog.vue'
import PasswordDialog from './PasswordDialog.vue'
import PhotoDeleteDialog from './PhotoDeleteDialog.vue'
import PhotoDialog from './PhotoDialog.vue'
import PhotoViewDialog from './PhotoViewDialog.vue'
import WithdrawDialog from './WithdrawDialog.vue'
import { MYPAGE_TEXT as T } from './texts'

type DialogName = 'nickname' | 'photo' | 'photoDelete' | 'photoView' | 'password' | 'logoutAll' | 'withdraw'

const auth = useAuthStore()
const image = useProfileImageStore()
const opened = ref<DialogName | null>(null)
const busy = ref(false)
/** 저장 결과를 화면 낭독기에 알린다(화면에서는 바뀐 값이 바로 보인다). */
const announcement = ref('')
const root = ref<HTMLElement | null>(null)
const me = computed(() => (auth.isAuthenticated ? auth.me : null))
const joined = computed(() => formatKstDate(me.value?.createdAt))

function open(name: DialogName): void {
  announcement.value = ''
  opened.value = name
}

function close(): void {
  opened.value = null
  busy.value = false
}

async function onSaved(message: string): Promise<void> {
  close()
  await nextTick()
  announcement.value = message
  // 사진을 지우면 [사진 삭제] 버튼이 사라진다. 포커스가 사라졌으면 남아 있는 사진 버튼으로, 그것도 못 쓰면 본문으로 옮긴다.
  if (document.activeElement !== document.body) return
  root.value?.querySelector<HTMLButtonElement>('.photo__actions button:not(:disabled)')?.focus({ preventScroll: true })
  await focusMainIfLost()
}

// 다른 탭·창에서 인증을 마치고 돌아오거나 [이메일 인증하기]를 누르면 내 정보를 다시 읽는다. 대화상자가 열려 있으면 하지 않는다.
const GUIDE = { path: '/verify-required', query: { redirect: '/mypage' } }
const { guide, openGuide } = useVerificationRefresh({
  paused: () => me.value === null || opened.value !== null,
  onVerified: async (hadFocus) => {
    if (hadFocus) await focusMainIfLost()
  },
})

function onBeforeUnload(e: BeforeUnloadEvent): void {
  if (!busy.value) return
  e.preventDefault()
  e.returnValue = ''
}

const SYSTEM_PATHS = new Set(['/login', '/verify-required', '/maintenance'])
onBeforeRouteLeave((to) => {
  if (!busy.value || !auth.isAuthenticated || SYSTEM_PATHS.has(to.path)) return true
  return window.confirm(T.leaveConfirm)
})

const offSession = onSessionEnd(() => {
  close()
  announcement.value = ''
})
onMounted(() => {
  window.addEventListener('beforeunload', onBeforeUnload)
  void image.retry()
})
onBeforeUnmount(() => {
  offSession()
  window.removeEventListener('beforeunload', onBeforeUnload)
})
</script>

<template>
  <div v-if="auth.isAuthenticated" id="mypage" ref="root">
    <MeCheckFailed v-if="!me" />
    <div v-else class="mypage">
      <section class="group" aria-labelledby="mypage-profile">
        <h2 id="mypage-profile" class="group__title">{{ T.profile }}</h2>
        <dl class="rows">
          <div class="row row--photo">
            <dt>{{ T.photo }}</dt>
            <dd class="photo">
              <button v-if="image.url" type="button" class="photo__open" :aria-label="T.photoView" @click="open('photoView')">
                <UserAvatar :src="image.url" :size="104" />
              </button>
              <UserAvatar v-else class="photo__default" :size="104" :alt="T.defaultPhoto" />
              <div class="photo__side">
                <div class="photo__actions">
                  <BaseButton variant="secondary" :disabled="!me.emailVerified" :aria-describedby="me.emailVerified ? undefined : 'mypage-photo-note'" @click="open('photo')">
                    {{ me.hasProfileImage ? T.photoChange : T.photoRegister }}
                  </BaseButton>
                  <BaseButton v-if="me.hasProfileImage" variant="secondary" @click="open('photoDelete')">{{ T.photoDelete }}</BaseButton>
                </div>
                <p v-if="!me.emailVerified" id="mypage-photo-note" class="note">{{ T.photoNeedsVerify }}</p>
                <div v-if="image.status === 'failed'" class="photo__failed" role="status">
                  <span>{{ T.photoFailed }}</span>
                  <BaseButton variant="link" @click="image.retry()">{{ T.retry }}</BaseButton>
                </div>
              </div>
            </dd>
          </div>
          <div class="row">
            <dt>{{ T.nickname }}</dt>
            <dd class="line">
              <span class="value" :class="{ 'value--none': me.nickname === null }">{{ me.nickname ?? T.nicknameEmpty }}</span>
              <BaseButton variant="link" class="line__link" :aria-label="`${T.nickname} ${me.nickname === null ? T.register : T.change}`" @click="open('nickname')">
                {{ me.nickname === null ? T.register : T.change }}
              </BaseButton>
            </dd>
          </div>
          <div class="row">
            <dt>{{ T.email }}</dt>
            <dd class="line">
              <span class="value value--email">{{ me.email }}<img v-if="me.emailVerified" class="mark" :src="brandSymbol" :alt="T.emailVerified" width="20" height="20" /></span>
              <VerifyLink v-if="!me.emailVerified" :to="GUIDE" :label="T.emailVerify" :checking="guide.submitting.value" class="verify" @open="openGuide(GUIDE)" />
              <VerifyCheckFailed v-if="!me.emailVerified" :state="guide" class="line__failed" />
            </dd>
          </div>
          <div class="row">
            <dt>{{ T.joined }}</dt>
            <dd class="line"><span class="value num">{{ joined }}</span></dd>
          </div>
          <div class="row">
            <dt>{{ T.userId }}</dt>
            <dd class="line"><span class="value num">{{ me.userId }}</span></dd>
          </div>
        </dl>
      </section>

      <section class="group" aria-labelledby="mypage-account">
        <h2 id="mypage-account" class="group__title">{{ T.account }}</h2>
        <dl class="rows">
          <div class="row row--action">
            <dt>{{ T.passwordLabel }}</dt>
            <dd><BaseButton variant="link" class="action" @click="open('password')">{{ T.passwordChange }}</BaseButton></dd>
          </div>
          <div class="row row--action">
            <dt>{{ T.devices }}</dt>
            <dd><BaseButton variant="link" class="action" @click="open('logoutAll')">{{ T.logoutAll }}</BaseButton></dd>
          </div>
          <div class="row row--action">
            <dt>{{ T.accountRow }}</dt>
            <dd><BaseButton variant="link" class="action action--danger" @click="open('withdraw')">{{ T.withdraw }}</BaseButton></dd>
          </div>
        </dl>
      </section>

      <p class="visually-hidden" role="status">{{ announcement }}</p>

      <NicknameDialog v-if="opened === 'nickname'" @close="close" @saved="onSaved" @busy="busy = $event" />
      <PhotoDialog v-if="opened === 'photo'" @close="close" @saved="onSaved" @busy="busy = $event" />
      <PhotoDeleteDialog v-if="opened === 'photoDelete'" @close="close" @saved="onSaved" @busy="busy = $event" />
      <PhotoViewDialog v-if="opened === 'photoView' && image.url" :src="image.url" @close="close" />
      <PasswordDialog v-if="opened === 'password'" @close="close" @busy="busy = $event" />
      <LogoutAllDialog v-if="opened === 'logoutAll'" @close="close" @busy="busy = $event" />
      <WithdrawDialog v-if="opened === 'withdraw'" @close="close" @busy="busy = $event" />
    </div>
  </div>
</template>

<style scoped>
/* PC·태블릿: 카드 하나에 이름·값 두 열(시안 07·08). 모바일: 카드 두 개(반응형 시안). */
.mypage {
  max-width: 1026px;
  margin: 18px auto 0;
  padding: 24px 26px 32px;
  border: 1px solid var(--c-line);
  border-radius: var(--radius-card);
  background: var(--c-surface);
}

.group + .group {
  margin-top: 24px;
}

.group__title {
  font-size: 1.5rem;
  letter-spacing: -0.5px;
}

.rows {
  margin: 0;
}

.row {
  display: grid;
  grid-template-columns: minmax(120px, 26%) minmax(0, 1fr);
  align-items: center;
  min-height: 75px;
  padding: 10px 0;
  border-bottom: 1px solid var(--c-line);
}

.group:last-of-type .row:last-child {
  border-bottom: 0;
}

.row dt {
  color: var(--c-ink);
  font-size: 1.0625rem;
  font-weight: var(--fw-semibold);
}

.row dd {
  min-width: 0;
  margin: 0;
  font-size: 1.0625rem;
}

.row--photo {
  padding: 28px 0;
}

.photo {
  display: flex;
  align-items: center;
  gap: 28px;
}

.photo__open {
  flex: none;
  padding: 0;
  border: 0;
  border-radius: 50%;
  background: none;
  cursor: zoom-in;
}

.photo__default {
  flex: none;
}

.photo__side {
  display: grid;
  gap: 8px;
  min-width: 0;
}

.photo__actions {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
}

.photo__failed {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0 10px;
  font-size: var(--fs-sm);
}

.note {
  color: var(--c-muted);
  font-size: var(--fs-sm);
  word-break: keep-all;
}

.line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 28px;
}

/* 확인 실패 안내는 메일 주소 아래 줄 전체를 쓴다. */
.line__failed {
  flex: 1 0 100%;
}

.value {
  min-width: 0;
  overflow-wrap: anywhere;
}

.value--none {
  color: var(--c-muted);
}

.mark {
  display: inline-block;
  margin-left: 8px;
  vertical-align: -4px;
}

.line__link,
.action {
  min-width: var(--touch-min);
  font-size: 1rem;
}

.action {
  justify-content: flex-start;
  padding: 0;
}

.action--danger {
  color: var(--c-danger);
}

.verify {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-min);
  margin-left: auto;
  padding: 0 19px;
  border: 1px solid var(--c-input);
  border-radius: var(--radius-control);
  color: var(--c-body);
  font-size: 1rem;
  font-weight: var(--fw-semibold);
  text-decoration: none;
}

/* 키보드로 옮겨 올 때 상단 막대와 하단 메뉴에 가리지 않게 한다. */
.mypage :is(a, button) {
  scroll-margin: 84px 0 100px;
}

@media (max-width: 760px) {
  .mypage {
    display: grid;
    gap: 16px;
    margin-top: 0;
    padding: 0;
    border: 0;
  }

  .group {
    min-width: 0;
    padding: 20px 18px 8px;
    border: 1px solid var(--c-line);
    border-radius: var(--radius-card);
  }

  .group + .group {
    margin-top: 0;
  }

  .group__title {
    font-size: 1.25rem;
  }

  .group .row:last-child {
    border-bottom: 0;
  }

  .row {
    grid-template-columns: minmax(0, 1fr);
    gap: 2px;
    min-height: 0;
    padding: 12px 0;
  }

  .row dt {
    color: var(--c-muted);
    font-size: var(--fs-sm);
  }

  .row dd {
    font-size: 1rem;
  }

  .row--photo {
    gap: 12px;
    padding: 18px 0;
  }

  .photo {
    gap: 18px;
  }

  .photo :deep(.user-avatar) {
    width: 88px;
    height: 88px;
  }

  .line {
    justify-content: space-between;
    min-height: var(--touch-min);
  }

  .line__link {
    justify-content: flex-end;
    padding-right: 0;
  }

  .verify {
    margin-left: 0;
  }

  .row--action {
    padding: 0;
  }

  /* 버튼 글자가 이름을 담고 있어 모바일에서는 줄 전체를 버튼으로 쓴다(반응형 시안). */
  .row--action dt {
    position: absolute;
    width: 1px;
    height: 1px;
    overflow: hidden;
    clip: rect(0 0 0 0);
  }

  .action {
    justify-content: space-between;
    width: 100%;
    min-height: 52px;
  }

  .action::after {
    content: '›' / '';
  }
}
</style>
