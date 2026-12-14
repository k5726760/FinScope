-- PX X11 (SPEC §10.9·§10.10, SCHEMA §12.6): 소득 유형 1차 — WEEKLY·DAILY·NONE
-- work_days: DAILY 근무 요일 비트마스크 (월 = 1, 화 = 2, 수 = 4, 목 = 8, 금 = 16, 토 = 32, 일 = 64, 1~127). 그 밖의 유형은 NULL.
-- 기존 행은 모두 MONTHLY·BIWEEKLY이고 work_days가 NULL이라 새 제약을 그대로 만족한다. 데이터 이동·자동 변환·인덱스 변경이 없다
-- (MONTHLY 0원 행은 NONE으로 바꾸지 않는다, S1). 이 파일은 X11 코드와 같은 커밋으로만 나간다(D16).
-- 조합 제약의 모든 비교는 NOT NULL 컬럼(pay_cycle·pay_amount)이거나 IS [NOT] NULL이라 결과가 NULL(UNKNOWN)이 되지 않는다(AGENTS §8).

ALTER TABLE financial_profiles ADD COLUMN work_days SMALLINT NULL;

ALTER TABLE financial_profiles
    ADD CONSTRAINT ck_fp_work_days CHECK (work_days BETWEEN 1 AND 127);

ALTER TABLE financial_profiles DROP CONSTRAINT ck_fp_pay_cycle;
ALTER TABLE financial_profiles
    ADD CONSTRAINT ck_fp_pay_cycle CHECK (pay_cycle IN ('MONTHLY', 'BIWEEKLY', 'WEEKLY', 'DAILY', 'NONE'));

ALTER TABLE financial_profiles DROP CONSTRAINT ck_fp_pay_cycle_fields;
ALTER TABLE financial_profiles
    ADD CONSTRAINT ck_fp_pay_cycle_fields CHECK (
           (pay_cycle = 'MONTHLY' AND payday IS NOT NULL AND pay_anchor_date IS NULL AND work_days IS NULL)
        OR (pay_cycle IN ('BIWEEKLY', 'WEEKLY') AND payday IS NULL AND pay_anchor_date IS NOT NULL AND work_days IS NULL)
        OR (pay_cycle = 'DAILY' AND payday IS NULL AND pay_anchor_date IS NULL AND work_days IS NOT NULL)
        OR (pay_cycle = 'NONE' AND payday IS NULL AND pay_anchor_date IS NULL AND work_days IS NULL AND pay_amount = 0));
