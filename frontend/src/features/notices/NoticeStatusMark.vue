<script setup lang="ts">
// 공지 상태 표시(P7-2 디자인 보완). 상태는 API가 주는 값만 쓴다.
// - pinned: 압정 아이콘만 보인다. 마우스를 올리면 "고정 공지", 스크린리더는 숨김 글자 "고정 공지"를 읽는다.
// - ongoing·upcoming: 아이콘 + 상태 문구. 아이콘은 문구와 뜻이 같아 스크린리더에서 숨긴다.
// 점검 완료 상태는 공개 API(GET /maintenance)가 주지 않으므로 두지 않는다(브라우저 시각으로 추정하지 않음).
// 버튼처럼 보이지 않도록 배경·테두리·포커스 대상이 없다.
import AppIcon from '@/components/base/AppIcon.vue'

export type NoticeStatus = 'pinned' | 'ongoing' | 'upcoming'

defineProps<{ status: NoticeStatus }>()
</script>

<template>
  <span v-if="status === 'pinned'" class="mark mark--pinned">
    <span class="mark__icon" aria-hidden="true" title="고정 공지"><AppIcon name="pin" /></span>
    <span class="visually-hidden">고정 공지</span>
  </span>
  <span v-else class="mark" :class="`mark--${status}`">
    <span class="mark__icon" aria-hidden="true"><AppIcon :name="status === 'ongoing' ? 'wrench' : 'calendarclock'" /></span>
    <span class="mark__text">{{ status === 'ongoing' ? '점검 진행 중' : '점검 예정' }}</span>
  </span>
</template>

<style scoped>
.mark {
  display: inline-flex;
  flex-shrink: 0;
  align-items: center;
  gap: 6px;
  vertical-align: middle;
  white-space: nowrap;
}

.mark__icon {
  display: inline-flex;
  line-height: 0;
}

.mark__icon :deep(.app-icon) {
  width: var(--mark-icon, 18px);
  height: var(--mark-icon, 18px);
}

.mark__text {
  font-size: var(--mark-text, 15px);
  font-weight: var(--fw-semibold);
  line-height: 1.3;
}

/* 색: 고정 #215C9D, 진행 중 딥 앰버 #A45100(진행 중에만 위계), 예정 보조색. 빨강·깜빡임·반복 애니메이션 없음 */
.mark--pinned {
  color: #215c9d;
}

.mark--ongoing {
  color: #a45100;
}

.mark--upcoming {
  color: var(--c-muted);
}

@media (max-width: 760px) {
  .mark {
    --mark-icon: 16px;
    --mark-text: 13px;
  }

  /* 고정은 문구 없이 아이콘만 보이므로 줄이지 않는다. */
  .mark--pinned {
    --mark-icon: 18px;
  }
}
</style>
