-- V8: account_tokens 계정 일회용 토큰 (PX X2, SCHEMA §12.2, SPEC §10.2·§10.3, 2026-12-09 X0 확정·2026-12-10 작성 승인)
-- 이메일 인증(24시간)·비밀번호 재설정(15분) 토큰의 SHA-256 해시(소문자 16진 64자)만 저장한다. 원문 토큰 컬럼은 없다.
-- 발송 결과 컬럼(mail_sent_at 등)·영속 메일 큐는 두지 않는다(SPEC §10.2 Q1).
-- 사용자·목적당 미소비 토큰은 하나다(uq_account_tokens_active). 만료는 시각이라 인덱스 조건에 넣지 않고,
-- 소비 때 조건부 UPDATE(expires_at > :now)로 판정한다. 만료됐지만 미사용·미폐기인 토큰은 재발급 때 폐기된다.
-- created_at·expires_at·used_at·revoked_at은 앱 Clock 값이다.
-- 새 테이블만 추가한다. V1~V7은 수정하지 않고 기존 행에 영향이 없다.

CREATE TABLE account_tokens (
    id          BIGINT       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id     BIGINT       NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    purpose     VARCHAR(30)  NOT NULL,
    token_hash  CHAR(64)     NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL,
    expires_at  TIMESTAMPTZ  NOT NULL,
    used_at     TIMESTAMPTZ  NULL,
    revoked_at  TIMESTAMPTZ  NULL,
    CONSTRAINT uq_account_tokens_token_hash UNIQUE (token_hash),
    CONSTRAINT ck_account_tokens_purpose CHECK (purpose IN ('EMAIL_VERIFICATION', 'PASSWORD_RESET')),
    CONSTRAINT ck_account_tokens_token_hash CHECK (token_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_account_tokens_expires_after_created CHECK (expires_at > created_at),
    -- 소비와 폐기는 동시에 있을 수 없다. num_nonnulls는 NULL에 안전하다(AGENTS §8)
    CONSTRAINT ck_account_tokens_single_end CHECK (num_nonnulls(used_at, revoked_at) <= 1)
);

-- 사용자·목적당 미소비(사용·폐기 전) 토큰 1개. 현재 시각 비교는 넣지 않는다.
CREATE UNIQUE INDEX uq_account_tokens_active
    ON account_tokens (user_id, purpose)
    WHERE used_at IS NULL AND revoked_at IS NULL;

-- 요청 제한의 DB 기준 건수(재설정 계정 1시간 3회, 인증 메일 60초 간격·1시간 3회, SPEC §10.3)
CREATE INDEX idx_account_tokens_user_purpose_created
    ON account_tokens (user_id, purpose, created_at DESC);
