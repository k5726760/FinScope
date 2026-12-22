<script setup lang="ts">
// 주요 기능 소개 자동 전환(P7_FINAL_UI_SPEC §4.1·§4.2). 조작할 수 있는 것은 장면 선택 점과 재생·일시정지 버튼뿐이다.
// 이미지 안의 버튼·차트는 그림이라 동작하지 않는다(pointer-events 없음).
import { onBeforeUnmount, ref } from 'vue'
import { LANDING_SCENES, SCENE_HEIGHT, SCENE_WIDTH } from './scenes'
import { useSceneRotation } from './useSceneRotation'

const scenes = LANDING_SCENES
const ready = ref<boolean[]>(scenes.map(() => false))
const liveText = ref('')
let cancelled = false

const rotation = useSceneRotation({ count: scenes.length, isReady: (i) => ready.value[i] === true })
const { current, paused, reducedMotion } = rotation

function markReady(i: number): void {
  if (ready.value[i]) return
  ready.value = ready.value.map((v, j) => v || j === i)
  rotation.notifyReady(i)
}

/** 첫 장면이 그려진 뒤 2→5번을 차례로 받아 디코드한다(동시에 받지 않음). */
async function preloadRest(): Promise<void> {
  for (let i = 1; i < scenes.length && !cancelled; i++) {
    const scene = scenes[i]
    if (!scene) continue
    const img = new Image()
    img.src = scene.src
    try {
      await img.decode()
    } catch {
      // 받지 못한 장면은 대체 텍스트로라도 보이도록 준비 완료로 둔다(전환이 그 장면에서 멈추지 않게).
    }
    if (!cancelled) markReady(i)
  }
}

let started = false
function onFirstSettled(): void {
  markReady(0)
  if (started) return
  started = true
  void preloadRest()
}

function choose(i: number): void {
  rotation.select(i)
  const scene = scenes[i]
  if (scene) liveText.value = `${i + 1}번째 화면: ${scene.label}`
}

onBeforeUnmount(() => {
  cancelled = true
})
</script>

<template>
  <section class="scenes" role="region" aria-roledescription="carousel" aria-label="FinScope 주요 기능 소개" :class="{ 'scenes--still': reducedMotion }">
    <div class="scenes__stage">
      <img
        v-for="(scene, i) in scenes"
        :key="scene.src"
        class="scenes__img"
        :class="{ 'is-active': i === current }"
        :src="i === 0 || ready[i] ? scene.src : undefined"
        :alt="`${scene.label} 화면 소개 이미지`"
        :aria-hidden="i === current ? undefined : 'true'"
        :width="SCENE_WIDTH"
        :height="SCENE_HEIGHT"
        :fetchpriority="i === 0 ? 'high' : 'low'"
        decoding="async"
        draggable="false"
        @load="i === 0 && onFirstSettled()"
        @error="i === 0 && onFirstSettled()"
      />
    </div>
    <div class="scenes__controls">
      <div class="scenes__dots" role="group" aria-label="화면 선택">
        <button
          v-for="(scene, i) in scenes"
          :key="scene.src"
          type="button"
          class="scenes__dot"
          :aria-label="`${i + 1}번째 화면: ${scene.label}`"
          :aria-current="i === current ? 'true' : 'false'"
          @click="choose(i)"
        ></button>
      </div>
      <button
        type="button"
        class="scenes__toggle"
        :aria-label="paused ? '자동 전환 재생' : '자동 전환 일시정지'"
        :title="paused ? '재생' : '일시정지'"
        @click="rotation.togglePaused()"
      >
        <svg v-if="paused" viewBox="0 0 24 24" aria-hidden="true"><path d="M7 4.9a1 1 0 0 1 1.5-.86l12 7.1a1 1 0 0 1 0 1.72l-12 7.1A1 1 0 0 1 7 19.1Z" /></svg>
        <svg v-else viewBox="0 0 24 24" aria-hidden="true"><rect x="6" y="4" width="4" height="16" rx="1" /><rect x="14" y="4" width="4" height="16" rx="1" /></svg>
      </button>
    </div>
    <p class="visually-hidden" aria-live="polite" aria-atomic="true">{{ liveText }}</p>
  </section>
</template>

<style scoped>
.scenes__stage {
  position: relative;
  overflow: hidden;
  aspect-ratio: 1586 / 992;
  border-radius: 10px;
  background: #fff;
  box-shadow: 0 8px 28px rgb(24 53 76 / 12.5%);
}

.scenes__img {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  object-fit: contain;
  opacity: 0;
  transition: opacity 0.4s ease;
  pointer-events: none;
  user-select: none;
}

.scenes__img.is-active {
  opacity: 1;
}

.scenes--still .scenes__img {
  transition: none;
}

.scenes__controls {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  margin-top: 12px;
}

.scenes__dots {
  display: flex;
  align-items: center;
}

.scenes__dot,
.scenes__toggle {
  display: grid;
  flex-shrink: 0;
  place-items: center;
  width: 32px;
  height: 32px;
  padding: 0;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--c-muted);
  cursor: pointer;
}

.scenes__dot::before {
  content: '';
  display: block;
  width: 10px;
  height: 10px;
  border: 1px solid #7c8b9d;
  border-radius: 50%;
  background: #fff;
}

.scenes__dot[aria-current='true']::before {
  border-color: var(--c-brand);
  background: var(--c-brand);
}

.scenes__dot:hover::before {
  border-color: var(--c-brand);
}

.scenes__dot:focus-visible,
.scenes__toggle:focus-visible {
  outline: 2px solid var(--c-brand);
  outline-offset: 2px;
}

.scenes__toggle:hover {
  background: #e8eef4;
}

.scenes__toggle svg {
  display: block;
  width: 16px;
  height: 16px;
  fill: currentColor;
}

@media (max-width: 1150px) {
  /* 태블릿·모바일 터치 영역 44px(점 모양 크기는 그대로) */
  .scenes__dot,
  .scenes__toggle {
    width: 44px;
    height: 44px;
  }

  .scenes__controls {
    gap: 0;
    margin-top: 8px;
  }
}

@media (prefers-reduced-motion: reduce) {
  .scenes__img {
    transition: none;
  }
}
</style>
