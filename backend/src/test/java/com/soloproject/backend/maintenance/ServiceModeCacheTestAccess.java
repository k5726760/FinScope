package com.soloproject.backend.maintenance;

import java.time.Instant;

/**
 * 테스트 전용 점검 상태 캐시 접근 (PX X9 E4). 운영 코드에는 캐시를 비우는 공개 경로가 없다. 각 통합 테스트 전에 공통 초기화가 부른다.
 */
public final class ServiceModeCacheTestAccess {

    private ServiceModeCacheTestAccess() {
    }

    /** 정상 조회값·마지막 정상 조회 시각을 비운다(다음 조회는 DB를 읽는다). ON·UNKNOWN·과거 값이 다음 테스트로 넘어가지 않게 한다 */
    public static void reset(ServiceModeCache cache) {
        cache.clear();
    }

    /** 정상 조회값을 직접 넣는다(버전 비교 규칙 그대로) */
    public static void offer(ServiceModeCache cache, ServiceModeRow row, Instant checkedAt) {
        cache.offer(row, checkedAt);
    }
}
