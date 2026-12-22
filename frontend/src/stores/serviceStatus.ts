// 서비스 점검 상태(공개 API). 사용자별 데이터가 아니므로 세션 전환 때 지우지 않는다.
import { defineStore } from 'pinia'
import { ref } from 'vue'
import { fetchServiceStatus } from '@/api/endpoints/serviceStatus'
import type { ServiceStatusResponse } from '@/api/types'

/** 서버 캐시(3초)와 맞춘 화면 쪽 재조회 간격. */
export const SERVICE_STATUS_TTL_MS = 30_000

export const useServiceStatusStore = defineStore('serviceStatus', () => {
  const status = ref<ServiceStatusResponse | null>(null)
  const loadedAt = ref<number | null>(null)

  async function ensureFresh(now: number = Date.now()): Promise<ServiceStatusResponse | null> {
    if (status.value && loadedAt.value !== null && now - loadedAt.value < SERVICE_STATUS_TTL_MS) {
      return status.value
    }
    try {
      status.value = await fetchServiceStatus()
      loadedAt.value = now
    } catch {
      // 조회 실패는 화면을 막지 않는다. 서버가 각 API에서 점검을 다시 판정한다.
      status.value = null
      loadedAt.value = null
    }
    return status.value
  }

  /** 점검 안내 화면의 "다시 확인": 캐시를 건너뛰고 조회한다. 실패하면 오류를 올린다(화면이 실패를 구분해 보여 준다). */
  async function refresh(now: number = Date.now()): Promise<ServiceStatusResponse> {
    const next = await fetchServiceStatus()
    status.value = next
    loadedAt.value = now
    return next
  }

  return { status, ensureFresh, refresh }
})
