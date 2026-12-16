-- PY Y3 (SPEC §11.4, SCHEMA §13.3): 회원 탈퇴 감사 action
-- admin_audit_logs.ck_admin_audit_logs_action을 같은 이름으로 DROP → ADD 하며 기존 14개 값에 ACCOUNT_WITHDRAWAL만 더한다.
--   SCHEMA §12.3의 "V9에서 PX 전체 목록을 한 번에 정의" 서술은 PX 범위의 설명이며 이 교체는 PY의 의도된 변경이다.
-- 탈퇴 감사 행: actor_user_id = NULL, target_type = 'USER'(기존 값), target_id = 삭제된 사용자 id(FK 없음, IDENTITY라 재사용 안 됨),
--   detail = source·role·userCreatedAt·서버 생성 requestId만(애플리케이션 규칙).
-- 새 컬럼·테이블·인덱스·FK 변경 없음. 기존 행 불변(기존 값은 모두 새 목록에 있다). 탈퇴의 사용자 데이터 삭제는 기존 FK
--   ON DELETE CASCADE·SET NULL 규칙을 그대로 쓴다.
-- CHECK의 NULL 비교(AGENTS §8): action은 NOT NULL이라 결과가 NULL(UNKNOWN)이 되지 않는다.
-- 이 파일은 Y3 코드와 같은 커밋으로만 나간다. V1~V15는 바꾸지 않는다.

ALTER TABLE admin_audit_logs DROP CONSTRAINT ck_admin_audit_logs_action;

ALTER TABLE admin_audit_logs
    ADD CONSTRAINT ck_admin_audit_logs_action CHECK (action IN (
        'BOOTSTRAP_PROMOTE', 'ROLE_GRANT', 'ROLE_REVOKE',
        'NOTICE_CREATE', 'NOTICE_UPDATE', 'NOTICE_DELETE', 'NOTICE_PUBLISH', 'NOTICE_UNPUBLISH',
        'MAINTENANCE_WINDOW_CREATE', 'MAINTENANCE_WINDOW_UPDATE', 'MAINTENANCE_WINDOW_CANCEL',
        'SERVICE_MODE_ON', 'SERVICE_MODE_OFF', 'SERVICE_MODE_EMERGENCY_OFF',
        'ACCOUNT_WITHDRAWAL'));
