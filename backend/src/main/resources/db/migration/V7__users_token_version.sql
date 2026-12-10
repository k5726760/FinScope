-- V7: users 인증 상태 (PX X1, SCHEMA §12.1, SPEC §10.1·§10.4, 2026-12-09 X0 확정·2026-12-10 작성 승인)
-- token_version: JWT ver 클레임과 비교하는 인증 전용 카운터. 분석 근거 버전(ledger_version·analysis_version)이 아니며
--                올려도 Outbox 이벤트를 만들지 않는다. 기존 행은 0이다(ADD COLUMN ... DEFAULT 0은 테이블을 다시 쓰지 않는다).
-- email_verified_at: 이메일 인증 완료 시각. NULL = 미인증. 기존 행은 NULL이고 일괄 인증하지 않는다(R14).
-- 추가형 변경만 한다. V1~V6은 수정하지 않는다.

ALTER TABLE users
    ADD COLUMN token_version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE users
    ADD CONSTRAINT ck_users_token_version
    CHECK (token_version >= 0);

ALTER TABLE users
    ADD COLUMN email_verified_at TIMESTAMPTZ NULL;
