-- PX X12 (SPEC §10.9 R23·§10.10, SCHEMA §12.7): 비정기 소득 IRREGULAR와 예상 월 소득
-- expected_monthly_income: IRREGULAR의 예상 월 소득(원). NULL = 입력하지 않음, 0 = 0원을 명시. 확정 소득이 아니며 런웨이의 미래 입금으로
-- 쓰지 않는다(일일 예산 기준과 예상 순현금흐름 참고값에만 쓴다). 다른 유형은 반드시 NULL.
-- 기존 행은 모두 IRREGULAR가 아니고 새 컬럼이 NULL이라 새 제약을 그대로 만족한다. 데이터 이동·기본값·백필·인덱스 변경이 없다.
-- 이 파일은 X12 코드와 같은 커밋으로만 나간다(D16).
-- 범위 CHECK의 NULL 통과는 의도한 동작이다(선택 입력). 조합 제약의 비교는 NOT NULL 컬럼(pay_cycle·pay_amount)이거나 IS [NOT] NULL이라
-- 결과가 NULL(UNKNOWN)이 되지 않는다(AGENTS §8).

ALTER TABLE financial_profiles ADD COLUMN expected_monthly_income BIGINT NULL;

ALTER TABLE financial_profiles
    ADD CONSTRAINT ck_fp_expected_monthly_income CHECK (expected_monthly_income BETWEEN 0 AND 999999999999);

ALTER TABLE financial_profiles DROP CONSTRAINT ck_fp_pay_cycle;
ALTER TABLE financial_profiles
    ADD CONSTRAINT ck_fp_pay_cycle CHECK (pay_cycle IN ('MONTHLY', 'BIWEEKLY', 'WEEKLY', 'DAILY', 'NONE', 'IRREGULAR'));

ALTER TABLE financial_profiles DROP CONSTRAINT ck_fp_pay_cycle_fields;
ALTER TABLE financial_profiles
    ADD CONSTRAINT ck_fp_pay_cycle_fields CHECK (
           (pay_cycle = 'MONTHLY' AND payday IS NOT NULL AND pay_anchor_date IS NULL AND work_days IS NULL)
        OR (pay_cycle IN ('BIWEEKLY', 'WEEKLY') AND payday IS NULL AND pay_anchor_date IS NOT NULL AND work_days IS NULL)
        OR (pay_cycle = 'DAILY' AND payday IS NULL AND pay_anchor_date IS NULL AND work_days IS NOT NULL)
        OR (pay_cycle = 'NONE' AND payday IS NULL AND pay_anchor_date IS NULL AND work_days IS NULL AND pay_amount = 0)
        OR (pay_cycle = 'IRREGULAR' AND payday IS NULL AND pay_anchor_date IS NULL AND work_days IS NULL AND pay_amount = 0));

ALTER TABLE financial_profiles
    ADD CONSTRAINT ck_fp_expected_only_irregular CHECK (pay_cycle = 'IRREGULAR' OR expected_monthly_income IS NULL);
