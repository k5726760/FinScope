-- PX X9 (SPEC §10.7, SCHEMA §12.5): 점검 안내와 실제 점검 모드
-- maintenance_windows: 점검 안내(조회용, 요청 차단과 무관). 예약 시각에 자동으로 점검 모드를 바꾸지 않는다.
-- service_mode: 실제 차단 여부의 단일 행(id = 1). 행을 지우는 경로는 만들지 않는다. 적용 직후 점검 모드는 꺼져 있다.
-- 기존 테이블·데이터는 바꾸지 않는다.

CREATE TABLE maintenance_windows (
    id                  BIGINT       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    title               VARCHAR(100) NOT NULL,
    body                TEXT         NOT NULL,
    scheduled_start_at  TIMESTAMPTZ  NOT NULL,
    scheduled_end_at    TIMESTAMPTZ  NOT NULL,
    status              VARCHAR(20)  NOT NULL,
    created_by          BIGINT       NULL REFERENCES users (id) ON DELETE SET NULL,
    updated_by          BIGINT       NULL REFERENCES users (id) ON DELETE SET NULL,
    created_at          TIMESTAMPTZ  NOT NULL,
    updated_at          TIMESTAMPTZ  NOT NULL,
    version             BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT ck_maintenance_windows_title_length CHECK (char_length(title) BETWEEN 1 AND 100),
    CONSTRAINT ck_maintenance_windows_body_length CHECK (char_length(body) BETWEEN 1 AND 2000),
    CONSTRAINT ck_maintenance_windows_period CHECK (scheduled_end_at > scheduled_start_at),
    CONSTRAINT ck_maintenance_windows_status CHECK (status IN ('SCHEDULED', 'CANCELLED'))
);

CREATE INDEX idx_maintenance_windows_upcoming ON maintenance_windows (scheduled_end_at, id) WHERE status = 'SCHEDULED';

CREATE TABLE service_mode (
    id               SMALLINT     PRIMARY KEY,
    enabled          BOOLEAN      NOT NULL,
    message          VARCHAR(500) NULL,
    expected_end_at  TIMESTAMPTZ  NULL,
    updated_by       BIGINT       NULL REFERENCES users (id) ON DELETE SET NULL,
    updated_at       TIMESTAMPTZ  NOT NULL,
    version          BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT ck_service_mode_single_row CHECK (id = 1)
);

INSERT INTO service_mode (id, enabled, updated_at) VALUES (1, FALSE, now());
