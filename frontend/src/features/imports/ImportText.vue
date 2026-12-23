<script setup lang="ts">
// 안내 문장의 줄바꿈만 정한다. 글자와 공백은 받은 그대로다.
// - 문장이 남은 자리에 다 들어가지 않으면 다음 줄에서 시작한다.
// - "다를 / 수 있습니다", "확인해 / 주세요"처럼 붙어야 할 말은 갈라지지 않게 한다.
import { computed } from 'vue'

const props = defineProps<{ text: string }>()

const KEEP = /(\S+ 수 있습니다\.|\S+ 주세요\.|\S+ 못했습니다\.|거래 내역\S*|줄 번호와)/

const sentences = computed(() =>
  props.text.split(/(?<=\.) /).map((s) => s.split(KEEP).map((t) => ({ t, keep: KEEP.test(t) })).filter((x) => x.t !== '')),
)
</script>

<template>
  <template v-for="(s, i) in sentences" :key="i">
    {{ i > 0 ? ' ' : '' }}<span class="sentence"><span v-for="(x, j) in s" :key="j" :class="{ keep: x.keep }">{{ x.t }}</span></span>
  </template>
</template>

<style scoped>
.sentence {
  display: inline-block;
  max-width: 100%;
}

.keep {
  white-space: nowrap;
}
</style>
