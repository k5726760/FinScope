// 화면 파일을 불러오지 못해 이동이 끝나지 않은 상태(네트워크 끊김, 새 버전 배포 등). 화면에 안내와 [다시 시도]를 보여 주는 데만 쓴다.
// 자동으로 다시 이동하거나 새로고침하지 않는다. 지금 화면은 그대로 남으므로 입력 중인 내용이나 보내는 중인 요청에 영향이 없다.
import { shallowRef } from 'vue'
import type { RouteLocationNormalized, Router } from 'vue-router'

/** 불러오지 못한 화면. 다른 화면으로 이동하면 비운다. */
export const failedRoute = shallowRef<RouteLocationNormalized | null>(null)

export function trackLoadFailure(router: Router): void {
  let latest: RouteLocationNormalized | null = null
  failedRoute.value = null
  router.beforeEach((to) => {
    latest = to
  })
  // 이미 다른 화면으로 가는 중이면 앞선 이동의 늦은 실패는 알리지 않는다.
  router.onError((_error, to) => {
    if (to === latest) failedRoute.value = to
  })
  router.afterEach((_to, _from, failure) => {
    if (!failure) failedRoute.value = null
  })
}
