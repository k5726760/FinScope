package com.soloproject.backend.global.db;

/**
 * 이 프로젝트의 PostgreSQL advisory 잠금 키 전체 (AGENTS §2 "advisory 키 관리", PX X7부터).
 * <ul>
 *   <li>모든 키를 여기에 모으고, 값이 서로 다른지 단위 테스트({@code AdvisoryLockKeysUnitTest})로 확인한다.</li>
 *   <li>트랜잭션 범위 잠금({@code pg_advisory_xact_lock})만 쓴다. 세션 범위 잠금은 쓰지 않는다.</li>
 *   <li>값은 이름의 ASCII 바이트를 big-endian 정수로 읽은 고정값이다. 이미 쓰는 값은 바꾸지 않는다.</li>
 * </ul>
 * {@code NOTICE_PIN}은 X8에서 값을 정해 이 목록에 등록한다.
 */
public final class AdvisoryLockKeys {

    /** Outbox 선점 직렬화 ("P5RELAY" = 0x50_35_52_45_4C_41_59 = 22576625603068249). P5부터 쓰는 값, 변경 금지 */
    public static final long OUTBOX_CLAIM = 0x50_35_52_45_4C_41_59L;

    /**
     * 역할 변경 직렬화 ("PXROLE" = 0x50_58_52_4F_4C_45 = 88340268272709, PX X7). 역할을 바꾸는 모든 경로(역할 변경 API, 최초 관리자 지정
     * 명령)가 트랜잭션 첫 잠금으로 잡는다(SPEC §10.5).
     */
    public static final long ROLE_CHANGE = 0x50_58_52_4F_4C_45L;

    private AdvisoryLockKeys() {
    }
}
