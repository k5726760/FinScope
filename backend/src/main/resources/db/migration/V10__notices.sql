-- V10: 공지사항 (PX X8, SCHEMA §12.4, SPEC §10.6, 2026-12-11 사용자 승인)
-- 새 테이블만 만든다. 기존 테이블·데이터·V1~V9는 바꾸지 않는다.
-- 고정 최대 5개는 여러 행에 걸친 조건이라 CHECK로 보장할 수 없다: AdvisoryLockKeys.NOTICE_PIN 잠금 안의 애플리케이션 검사로 보장한다.
-- title·body는 일반 텍스트다(HTML 미허용 = 렌더링하지 않음). 길이는 char_length(유니코드 코드 포인트)로 센다.

CREATE TABLE notices (
    id                BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    title             VARCHAR(100) NOT NULL,
    body              TEXT         NOT NULL,
    status            VARCHAR(20)  NOT NULL,
    pinned            BOOLEAN      NOT NULL DEFAULT FALSE,
    publish_starts_at TIMESTAMPTZ  NULL,                                           -- 노출 시작(포함)
    publish_ends_at   TIMESTAMPTZ  NULL,                                           -- 노출 종료(제외)
    published_at      TIMESTAMPTZ  NULL,                                           -- 가장 최근 게시 동작 시각
    sort_at           TIMESTAMPTZ  NULL,                                           -- 목록 정렬 키 (SPEC §10.6)
    created_by        BIGINT       NULL REFERENCES users (id) ON DELETE SET NULL,
    updated_by        BIGINT       NULL REFERENCES users (id) ON DELETE SET NULL,
    created_at        TIMESTAMPTZ  NOT NULL,
    updated_at        TIMESTAMPTZ  NOT NULL,
    deleted_at        TIMESTAMPTZ  NULL,                                           -- 소프트 삭제
    version           BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT ck_notices_title_length CHECK (char_length(title) BETWEEN 1 AND 100),
    CONSTRAINT ck_notices_body_length CHECK (char_length(body) BETWEEN 1 AND 5000),
    CONSTRAINT ck_notices_status CHECK (status IN ('DRAFT', 'PUBLISHED')),
    CONSTRAINT ck_notices_period CHECK (publish_starts_at IS NULL OR publish_ends_at IS NULL
                                        OR publish_ends_at > publish_starts_at),
    CONSTRAINT ck_notices_published CHECK (status <> 'PUBLISHED' OR (published_at IS NOT NULL AND sort_at IS NOT NULL))
);

-- 공개 목록·고정 배열·고정 개수 셈 (pinned = TRUE)
CREATE INDEX idx_notices_visible ON notices (pinned, sort_at DESC, id DESC)
    WHERE status = 'PUBLISHED' AND deleted_at IS NULL;
