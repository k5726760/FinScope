package com.soloproject.backend.importbatch;

/**
 * 적재 트랜잭션의 마지막 단계(COMPLETED 기록) 직전에 불리는 확장 지점. 운영 코드에는 구현체가 없다.
 * 통합 테스트가 예외를 던져 "적재 트랜잭션 도중 강제 종료"를 재현하는 데 쓴다(예외 주입 방식, 2026-11-25 승인).
 */
@FunctionalInterface
public interface ImportLoadHook {

    void beforeComplete(long importId);
}
