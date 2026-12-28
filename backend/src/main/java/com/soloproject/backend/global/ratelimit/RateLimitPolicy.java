package com.soloproject.backend.global.ratelimit;

import java.time.Duration;

/**
 * 메모리 요청 제한 정책 (PX X2, SPEC §10.3 개별 한도·U1 엔드포인트 전체 한도, PLAN PX E.7.1). 수치는 확정값이며 테스트 편의로 바꾸지 않는다.
 * <ul>
 *   <li>{@link Kind#ENDPOINT_TOTAL}: 엔드포인트마다 키 없는 버킷 1개(정책마다 1개). 저장소 포화와 관계없이 항상 적용한다.</li>
 *   <li>{@link Kind#KEYED}: IP·이메일·사용자 키별 버킷(합쳐 최대 10,000개) + 포화 때 쓰는 정책별 overflow 버킷(정책마다 1개).</li>
 * </ul>
 * DB 기준 한도(재설정 계정 1시간 3회, 인증 메일 60초 간격·1시간 3회)는 여기 없다({@code account_tokens} 건수, X4·X5).
 */
public enum RateLimitPolicy {

    // ---- 엔드포인트 전체 한도 (U1, 2026-12-09 확정, 단일 인스턴스 초기 설정값)
    /** {@code POST /api/v1/auth/login} 1분 120회 (X2 연결) */
    LOGIN_TOTAL(Kind.ENDPOINT_TOTAL, 120, Duration.ofMinutes(1)),
    /** {@code POST /api/v1/auth/password-reset/request} 1시간 120회 (X4 연결) */
    PASSWORD_RESET_REQUEST_TOTAL(Kind.ENDPOINT_TOTAL, 120, Duration.ofHours(1)),
    /** {@code POST /api/v1/auth/password-reset/confirm} 1분 120회 (X4 연결) */
    PASSWORD_RESET_CONFIRM_TOTAL(Kind.ENDPOINT_TOTAL, 120, Duration.ofMinutes(1)),
    /** {@code POST /api/v1/auth/password-reset/verification} 1분 120회 */
    PASSWORD_RESET_VERIFICATION_TOTAL(Kind.ENDPOINT_TOTAL, 120, Duration.ofMinutes(1)),
    /** {@code POST /api/v1/auth/email-verification/confirm} 1분 120회 (X5 연결) */
    EMAIL_VERIFICATION_CONFIRM_TOTAL(Kind.ENDPOINT_TOTAL, 120, Duration.ofMinutes(1)),
    /** {@code POST /api/v1/auth/email-verification/request} 1분 60회 (X5 연결) */
    EMAIL_VERIFICATION_REQUEST_TOTAL(Kind.ENDPOINT_TOTAL, 60, Duration.ofMinutes(1)),
    /** {@code PUT /api/v1/me/password} 1분 60회 (X3 연결) */
    PASSWORD_CHANGE_TOTAL(Kind.ENDPOINT_TOTAL, 60, Duration.ofMinutes(1)),

    // ---- 개별 키 한도 (SPEC §10.3 표)
    /** 로그인 IP 1분 10회 (X2 연결) */
    LOGIN_IP(Kind.KEYED, 10, Duration.ofMinutes(1)),
    /** 로그인 실패 정규화 이메일 15분 5회. 실패만 센다(BCrypt 전 예약, 성공이면 같은 창일 때만 되돌림) (X2 연결) */
    LOGIN_FAILURE_EMAIL(Kind.KEYED, 5, Duration.ofMinutes(15)),
    /** 비밀번호 재설정 요청 IP 1시간 5회 (X4 연결) */
    PASSWORD_RESET_REQUEST_IP(Kind.KEYED, 5, Duration.ofHours(1)),
    /** 재설정 링크 확인 IP 15분 30회. 링크를 여는 것만으로 {@link #TOKEN_CONFIRM_IP}가 줄지 않게 따로 센다 */
    PASSWORD_RESET_VERIFICATION_IP(Kind.KEYED, 30, Duration.ofMinutes(15)),
    /** 재설정 확인·이메일 인증 확인 IP 15분 10회. 두 확인 엔드포인트가 이 카운터 하나를 함께 쓴다 (X4·X5 연결) */
    TOKEN_CONFIRM_IP(Kind.KEYED, 10, Duration.ofMinutes(15)),
    /** 현재 비밀번호 불일치 사용자 15분 5회. 불일치만 센다. 비밀번호 변경·회원 탈퇴·현재 비밀번호 확인이 이 카운터 하나를 함께 쓴다 */
    CURRENT_PASSWORD_MISMATCH_USER(Kind.KEYED, 5, Duration.ofMinutes(15)),
    /**
     * 프로필 사진 업로드 사용자 1시간 10회 (PY Y2, SPEC §11.3·§10.3, 설계 §5.6). 결과와 관계없는 "시도" 수다(예약·되돌림 없음).
     * {@code ProfileImageUploadPrecheckFilter}가 멀티파트 본문 해석 전에 센다. 조회·삭제는 세지 않는다
     */
    PROFILE_IMAGE_UPLOAD_USER(Kind.KEYED, 10, Duration.ofHours(1)),
    /** 현재 비밀번호 확인({@code POST /api/v1/me/password-verification}) 사용자 15분 10회. 일치·불일치와 관계없는 시도 수라 되돌리지 않는다 */
    PASSWORD_VERIFICATION_USER(Kind.KEYED, 10, Duration.ofMinutes(15)),
    /** 관리자의 회원 확인({@code GET /api/v1/admin/users/{userId}}) 관리자별 15분 20회. 없는 회원 조회를 포함한 시도 수라 되돌리지 않는다 */
    ADMIN_USER_LOOKUP_USER(Kind.KEYED, 20, Duration.ofMinutes(15));

    public enum Kind { ENDPOINT_TOTAL, KEYED }

    private final Kind kind;
    private final int limit;
    private final Duration window;

    RateLimitPolicy(Kind kind, int limit, Duration window) {
        if (limit < 1 || window.toMillis() % 1000 != 0 || window.toMillis() <= 0) {
            throw new IllegalArgumentException("invalid rate limit policy");
        }
        this.kind = kind;
        this.limit = limit;
        this.window = window;
    }

    public Kind kind() {
        return kind;
    }

    public int limit() {
        return limit;
    }

    public Duration window() {
        return window;
    }

    long windowMillis() {
        return window.toMillis();
    }
}
