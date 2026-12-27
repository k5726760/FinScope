// 화면을 옮긴 뒤 한 번 보여 줄 완료 안내(예: 삭제 뒤 목록). 다음에 화면을 옮기면 지운다.
import { ref } from 'vue'

export const flashText = ref('')
let fresh = false

export function setFlash(text: string): void {
  flashText.value = text
  fresh = true
}

/** 화면이 바뀔 때마다 AdminLayout이 부른다. */
export function ageFlash(): void {
  if (fresh) fresh = false
  else flashText.value = ''
}

export function clearFlash(): void {
  fresh = false
  flashText.value = ''
}
