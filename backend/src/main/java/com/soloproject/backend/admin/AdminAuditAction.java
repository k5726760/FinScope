package com.soloproject.backend.admin;

/**
 * 관리자 감사 기록의 action 값 (SCHEMA §12.3 V9 CHECK와 같은 목록, PX 전체). X7은 앞의 세 값만 쓴다. 공지·점검 값은 X8·X9에서 쓴다.
 * PY Y3: {@link #ACCOUNT_WITHDRAWAL}을 V16 CHECK 교체와 함께 더했다(SCHEMA §13.3).
 */
public enum AdminAuditAction {
    BOOTSTRAP_PROMOTE,
    ROLE_GRANT,
    ROLE_REVOKE,
    NOTICE_CREATE,
    NOTICE_UPDATE,
    NOTICE_DELETE,
    NOTICE_PUBLISH,
    NOTICE_UNPUBLISH,
    MAINTENANCE_WINDOW_CREATE,
    MAINTENANCE_WINDOW_UPDATE,
    MAINTENANCE_WINDOW_CANCEL,
    SERVICE_MODE_ON,
    SERVICE_MODE_OFF,
    SERVICE_MODE_EMERGENCY_OFF,
    /** PY Y3 회원 탈퇴 (V16에서 CHECK에 추가, 행위자 NULL·대상 USER) */
    ACCOUNT_WITHDRAWAL
}
