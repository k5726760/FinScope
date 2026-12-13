package com.soloproject.backend.global.db;

/**
 * 이 프로젝트의 PostgreSQL advisory 잠금 키 전체 (AGENTS §2 "advisory 키 관리", PX X7부터).
 * <ul>
 *   <li>모든 키를 여기에 모으고, 값이 서로 다른지 단위 테스트({@code AdvisoryLockKeysUnitTest})로 확인한다.</li>
 *   <li>트랜잭션 범위 잠금({@code pg_advisory_xact_lock})만 쓴다. 세션 범위 잠금은 쓰지 않는다.</li>
 *   <li>값은 이름의 ASCII 바이트를 big-endian 정수로 읽은 고정값이다. 이미 쓰는 값은 바꾸지 않는다.</li>
 * </ul>
 * PX X8(2026-12-11 D1)에서 {@code NOTICE_PIN}을 등록했다. 공지 변경 트랜잭션은 {@code ROLE_CHANGE}를 <b>공유</b> 모드
 * ({@code pg_advisory_xact_lock_shared})로 먼저 잡는다(D2). 역할을 바꾸는 경로는 같은 키를 배타 모드로 잡으므로 서로 줄을 선다.
 */
public final class AdvisoryLockKeys {

    /** Outbox 선점 직렬화 ("P5RELAY" = 0x50_35_52_45_4C_41_59 = 22576625603068249). P5부터 쓰는 값, 변경 금지 */
    public static final long OUTBOX_CLAIM = 0x50_35_52_45_4C_41_59L;

    /**
     * 역할 변경 직렬화 ("PXROLE" = 0x50_58_52_4F_4C_45 = 88340268272709, PX X7). 역할을 바꾸는 모든 경로(역할 변경 API, 최초 관리자 지정
     * 명령)가 트랜잭션 첫 잠금으로 잡는다(SPEC §10.5).
     */
    public static final long ROLE_CHANGE = 0x50_58_52_4F_4C_45L;

    /**
     * 공지 상태·고정·삭제 변경 직렬화 ("PXNPIN" = 0x50_58_4E_50_49_4E = 88340201228622, PX X8). 공지 PUT·publish·unpublish·DELETE가
     * {@code ROLE_CHANGE} 공유 잠금 다음에 배타 모드로 잡는다. 고정 최대 5개를 이 잠금 안의 애플리케이션 검사로 보장한다(SPEC §10.6).
     */
    public static final long NOTICE_PIN = 0x50_58_4E_50_49_4EL;

    private AdvisoryLockKeys() {
    }
}
