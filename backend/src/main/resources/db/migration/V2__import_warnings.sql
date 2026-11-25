-- V2: import_batches.warnings (SCHEMA §3, 2026-11-25 승인 D1)
-- 추가만 한다(additive). V1은 수정하지 않는다. 기존 행은 NULL로 남고 API 하위 호환성에 영향이 없다.
-- 형식: {"totalCount": n, "items": [...]}. 항목은 전부 저장하고 API는 앞의 100건만 내보낸다.
ALTER TABLE import_batches ADD COLUMN warnings JSONB NULL;

ALTER TABLE import_batches ADD CONSTRAINT ck_import_warnings_object
    CHECK (warnings IS NULL OR jsonb_typeof(warnings) = 'object');
