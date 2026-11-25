package com.soloproject.backend.importbatch;

/** 선점을 잃었다(다른 워커가 다시 선점함). 적재 트랜잭션 전체를 롤백한다 (SPEC §2.5 ④, AGENTS §2). */
public final class LostClaimException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public LostClaimException(long importId) {
        super("lost claim on import " + importId);
    }
}
