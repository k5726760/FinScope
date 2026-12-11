-- V9: 관리자 감사 기록 (PX X7, SCHEMA §12.3, SPEC §10.5, 2026-12-11 사용자 승인)
-- 새 테이블만 만든다. users.role·token_version·email_verified_at 등 기존 테이블·데이터는 바꾸지 않는다.
-- action 값은 PX 전체 목록을 한 번에 정의한다(V10·V11에서 CHECK를 다시 쓰지 않는다).
-- detail에는 금액·비밀번호·토큰·이메일 원문·거래 설명을 넣지 않는다(애플리케이션 규칙).

CREATE TABLE admin_audit_logs (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    actor_user_id BIGINT      NULL REFERENCES users (id) ON DELETE SET NULL,   -- 보호된 명령(최초 지정·비상 해제)은 NULL
    action        VARCHAR(40) NOT NULL,
    target_type   VARCHAR(30) NOT NULL,
    target_id     BIGINT      NULL,                                            -- FK 없음: 대상이 지워져도 기록 유지
    detail        JSONB       NULL,
    created_at    TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_admin_audit_logs_action CHECK (action IN (
        'BOOTSTRAP_PROMOTE', 'ROLE_GRANT', 'ROLE_REVOKE',
        'NOTICE_CREATE', 'NOTICE_UPDATE', 'NOTICE_DELETE', 'NOTICE_PUBLISH', 'NOTICE_UNPUBLISH',
        'MAINTENANCE_WINDOW_CREATE', 'MAINTENANCE_WINDOW_UPDATE', 'MAINTENANCE_WINDOW_CANCEL',
        'SERVICE_MODE_ON', 'SERVICE_MODE_OFF', 'SERVICE_MODE_EMERGENCY_OFF')),
    CONSTRAINT ck_admin_audit_logs_target_type CHECK (target_type IN ('USER', 'NOTICE', 'MAINTENANCE_WINDOW', 'SERVICE_MODE'))
);

-- 관리자 감사 조회 커서: (created_at, id) 내림차순
CREATE INDEX idx_admin_audit_logs_created ON admin_audit_logs (created_at DESC, id DESC);
