-- V4: 예측 스냅샷에 장기 월평균 예상 지출과 수집 비율 추가 (P5 5-6 F7, 2026-11-27 사용자 승인)
-- 추가만 한다(additive). V1·V2·V3는 수정하지 않는다. 기존 월별 UNIQUE·CHECK·FK·인덱스는 그대로다.
--
-- long_term_monthly_expense: Analytics 응답 long_term_monthly_expense (고정비 + 일평균 × 30.4375, 원 단위 올림).
--   반올림된 variable_daily_average로 다시 계산하면 값이 달라질 수 있어 응답 값을 그대로 저장한다.
-- coverage_ratio: Analytics 응답 coverage_ratio (관측 일수 ÷ 기준 기간 달력 일수, 소수 둘째 자리 HALF_UP).
--
-- 기존 행 호환: 두 컬럼 모두 NULL 허용, 기존 행은 NULL로 남는다(0이나 계산값을 채우지 않는다).
--   NULL = 이 컬럼이 생기기 전에 저장된 스냅샷(완전한 예측 결과가 아님, 5-7 폴백이 구분해야 한다).
--   0 / 0.00 = 실제로 계산된 값. 새 정상 스냅샷은 두 값을 반드시 함께 저장한다(ck_snapshot_v4_pair).
-- 범위: 금액은 0 이상 JavaScript 안전 정수(2^53 − 1) 이하, 비율은 0.00 이상 1.00 이하.
--   CHECK는 NULL이면 통과하므로 `IS NULL OR ...`로 명시한다(AGENTS §8 CHECK 작성 규칙).
ALTER TABLE monthly_pattern_snapshots
    ADD COLUMN long_term_monthly_expense BIGINT NULL,
    ADD COLUMN coverage_ratio NUMERIC(5, 2) NULL;

ALTER TABLE monthly_pattern_snapshots
    ADD CONSTRAINT ck_snapshot_long_term_range
        CHECK (long_term_monthly_expense IS NULL OR long_term_monthly_expense BETWEEN 0 AND 9007199254740991),
    ADD CONSTRAINT ck_snapshot_coverage_range
        CHECK (coverage_ratio IS NULL OR coverage_ratio BETWEEN 0 AND 1),
    ADD CONSTRAINT ck_snapshot_v4_pair
        CHECK ((long_term_monthly_expense IS NULL) = (coverage_ratio IS NULL));
