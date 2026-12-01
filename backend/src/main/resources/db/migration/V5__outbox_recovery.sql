-- V5: DEAD 분석 이벤트 자동 복구 상태 (P5 5-8, 2026-11-27 사용자 승인 M1·N1~N5). 추가만 한다(additive).
-- V1~V4는 수정하지 않는다. 기존 outbox_events의 상태·last_error·retry_count·next_retry_at 의미는 그대로다.
--
-- 1) outbox_events.dead_at: 이 버전 이후 DEAD로 바뀌는 모든 SQL이 그 트랜잭션의 앱 Clock 시각을 기록한다.
--    기존 DEAD 행은 정확한 시각을 모르므로 NULL로 남긴다(created_at·next_retry_at으로 소급하지 않는다).
--    복구 스윕은 NULL이면 최초 발견 시각을 쓰고 failed_at_source = 'DISCOVERED'로 구분한다.
-- 2) uq_outbox_event_user: (event_id, user_id) 복합 FK 대상. event_id는 이미 UNIQUE이므로 값의 제약은 같고,
--    복구 행이 가리키는 이벤트가 같은 사용자의 것임을 DB가 보장하게 한다(일반 FK는 존재만 보장).
-- 3) outbox_recoveries: root(최초 DEAD 이벤트)당 1행. 이벤트 상태(DEAD 여부), 계보 일치, attempt 진행은 DB 제약으로
--    표현할 수 없으므로 서비스 트랜잭션(잠금 순서 ⓪ outbox 행 → ① users → ④ 복구 행)에서 검증한다.
--    상태별 필수·금지 NULL은 ck_recovery_state가 강제한다. NULL이 될 수 있는 컬럼은 = / IN으로 비교하지 않는다(AGENTS §8).
ALTER TABLE outbox_events ADD COLUMN dead_at TIMESTAMPTZ NULL;
ALTER TABLE outbox_events
    ADD CONSTRAINT ck_outbox_dead_at CHECK (dead_at IS NULL OR status = 'DEAD'),
    ADD CONSTRAINT uq_outbox_event_user UNIQUE (event_id, user_id);
-- 복구 스윕의 발견 단계(DEAD는 자동 삭제하지 않으므로 수가 적다)
CREATE INDEX idx_outbox_dead ON outbox_events (id) WHERE status = 'DEAD';

CREATE TABLE outbox_recoveries (
    root_event_id          UUID         NOT NULL,
    user_id                BIGINT       NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    root_stage             VARCHAR(50)  NOT NULL,   -- 최초로 실패한 단계 (바뀌지 않음)
    current_stage          VARCHAR(50)  NOT NULL,   -- 지금 다루는 단계: 실패 단계(WAITING·MANUAL·EXHAUSTED), 진행 단계(IN_PROGRESS)
    current_dead_event_id  UUID         NOT NULL,   -- 지금 복구할(또는 마지막으로 실패한) DEAD 이벤트
    active_event_id        UUID         NULL,       -- 지금 계보에서 처리 중인 이벤트 (IN_PROGRESS만)
    attempt                SMALLINT     NOT NULL DEFAULT 0,   -- root 기준 자동 복구 시도 수 (일반 Retry·retry_count·reschedule_count와 별개)
    forecast_requests      SMALLINT     NOT NULL DEFAULT 0,   -- AWAITING_FORECAST 확인용 후속 FORECAST 요청 수
    status                 VARCHAR(20)  NOT NULL,
    failed_at              TIMESTAMPTZ  NOT NULL,   -- 최초 DEAD 시각(RECORDED) 또는 최초 발견 시각(DISCOVERED)
    failed_at_source       VARCHAR(10)  NOT NULL,
    next_attempt_at        TIMESTAMPTZ  NULL,       -- WAITING: 다음 복구 시도 가능 시각, AWAITING_FORECAST: 다음 확인 시각
    hold_reason            VARCHAR(50)  NULL,       -- MANUAL·EXHAUSTED 사유 (고정 코드)
    root_recovered_at      TIMESTAMPTZ  NULL,       -- 최초 실패 단계의 업무 결과가 실제로 반영된 시각 (NOT_APPLICABLE 종료는 아님)
    forecast_result        VARCHAR(20)  NULL,       -- COMPLETED의 결과: SAVED·NOT_APPLICABLE·SUPERSEDED
    awaiting_since         TIMESTAMPTZ  NULL,
    await_ledger_version   BIGINT       NULL,
    await_analysis_version BIGINT       NULL,
    await_profile_version  BIGINT       NULL,
    completed_at           TIMESTAMPTZ  NULL,
    created_at             TIMESTAMPTZ  NOT NULL,
    updated_at             TIMESTAMPTZ  NOT NULL,
    CONSTRAINT pk_outbox_recoveries PRIMARY KEY (root_event_id),
    CONSTRAINT fk_recovery_root FOREIGN KEY (root_event_id, user_id)
        REFERENCES outbox_events (event_id, user_id) ON DELETE CASCADE,
    CONSTRAINT fk_recovery_current_dead FOREIGN KEY (current_dead_event_id, user_id)
        REFERENCES outbox_events (event_id, user_id) ON DELETE CASCADE,
    -- NO ACTION: PUBLISHED 정리가 진행 중인 복구 이벤트를 지우려 하면 문장 전체가 실패한다(마지막 안전장치).
    -- 사용자 탈퇴의 연쇄 삭제는 문장 끝에서 검사하므로 통과한다.
    CONSTRAINT fk_recovery_active FOREIGN KEY (active_event_id, user_id)
        REFERENCES outbox_events (event_id, user_id),
    CONSTRAINT uq_recovery_current_dead UNIQUE (current_dead_event_id),
    CONSTRAINT uq_recovery_active UNIQUE (active_event_id),
    CONSTRAINT ck_recovery_stage CHECK (
        root_stage IN ('ClassificationRequested', 'AnomalyCheckRequested', 'ForecastRequested')
        AND current_stage IN ('ClassificationRequested', 'AnomalyCheckRequested', 'ForecastRequested')),
    CONSTRAINT ck_recovery_status CHECK (
        status IN ('WAITING', 'IN_PROGRESS', 'AWAITING_FORECAST', 'COMPLETED', 'EXHAUSTED', 'MANUAL')),
    CONSTRAINT ck_recovery_attempt CHECK (attempt BETWEEN 0 AND 3),
    CONSTRAINT ck_recovery_forecast_requests CHECK (forecast_requests BETWEEN 0 AND 2),
    CONSTRAINT ck_recovery_failed_source CHECK (failed_at_source IN ('RECORDED', 'DISCOVERED')),
    CONSTRAINT ck_recovery_forecast_result CHECK (
        forecast_result IS NULL OR forecast_result IN ('SAVED', 'NOT_APPLICABLE', 'SUPERSEDED')),
    CONSTRAINT ck_recovery_await_versions CHECK (
        (await_ledger_version IS NULL) = (await_analysis_version IS NULL)
        AND (await_ledger_version IS NULL) = (await_profile_version IS NULL)
        AND (await_ledger_version IS NULL OR await_ledger_version >= 0)
        AND (await_analysis_version IS NULL OR await_analysis_version >= 0)
        AND (await_profile_version IS NULL OR await_profile_version >= 0)),
    CONSTRAINT ck_recovery_state CHECK (
           (status = 'WAITING'           AND active_event_id IS NULL     AND next_attempt_at IS NOT NULL
                                         AND completed_at IS NULL AND forecast_result IS NULL
                                         AND awaiting_since IS NULL AND await_ledger_version IS NULL)
        OR (status = 'IN_PROGRESS'       AND active_event_id IS NOT NULL AND next_attempt_at IS NULL AND attempt >= 1
                                         AND completed_at IS NULL AND forecast_result IS NULL
                                         AND awaiting_since IS NULL AND await_ledger_version IS NULL)
        OR (status = 'AWAITING_FORECAST' AND active_event_id IS NULL     AND next_attempt_at IS NOT NULL AND attempt >= 1
                                         AND completed_at IS NULL AND forecast_result IS NULL
                                         AND awaiting_since IS NOT NULL AND await_ledger_version IS NOT NULL
                                         AND current_stage = 'ForecastRequested')
        OR (status = 'COMPLETED'         AND active_event_id IS NULL     AND next_attempt_at IS NULL
                                         AND completed_at IS NOT NULL AND forecast_result IS NOT NULL
                                         AND (root_recovered_at IS NOT NULL OR forecast_result = 'NOT_APPLICABLE')
                                         AND awaiting_since IS NULL AND await_ledger_version IS NULL)
        OR (status = 'EXHAUSTED'         AND active_event_id IS NULL     AND next_attempt_at IS NULL AND attempt = 3
                                         AND completed_at IS NULL AND forecast_result IS NULL AND hold_reason IS NOT NULL
                                         AND awaiting_since IS NULL AND await_ledger_version IS NULL)
        OR (status = 'MANUAL'            AND active_event_id IS NULL     AND next_attempt_at IS NULL
                                         AND completed_at IS NULL AND forecast_result IS NULL AND hold_reason IS NOT NULL
                                         AND awaiting_since IS NULL AND await_ledger_version IS NULL))
);
-- 스윕이 처리할 차례인 행 (복구 시도·AWAITING 확인)
CREATE INDEX idx_recovery_due ON outbox_recoveries (next_attempt_at) WHERE status IN ('WAITING', 'AWAITING_FORECAST');
-- 사용자별 미완료 복구 (분석 정합성 판단, 안전 배치 제외)
CREATE INDEX idx_recovery_open ON outbox_recoveries (user_id) WHERE status <> 'COMPLETED';
