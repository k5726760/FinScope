-- V3: 분석 결과 컬럼 정밀도 확대 (P5 5-1, 2026-11-26 사용자 승인 Q1·Q2)
-- 추가만 한다(additive). V1·V2는 수정하지 않는다. 소수 자릿수(scale)는 그대로이고 정수부만 넓힌다.
-- 두 컬럼을 참조하는 CHECK·FK·UNIQUE·인덱스는 없으며, 기존 값과 NULL은 그대로 남는다.
--
-- transactions.anomaly_score: NUMERIC(8,3) → NUMERIC(18,3)
--   Analytics 이상 판정 계약(금액 1 ~ 999,999,999,999원, 요청당 기준 분포 5,000건 + 대상 200건)에서
--   |z| ≤ (최대 금액 − 1) × √5199 ≈ 7.21 × 10^13 (정수부 14자리, 양수·음수 같음).
--   기존 범위(|z| ≤ 99,999.999)를 넘으면 판정 저장이 numeric field overflow(22003)로 실패했다.
--
-- monthly_pattern_snapshots.variable_daily_average: NUMERIC(15,2) → NUMERIC(17,2)
--   예측 금액이 JavaScript 안전 정수(2^53 − 1) 안이면 일평균 ≤ (2^53 − 1) ÷ 28 ≈ 3.22 × 10^14 (정수부 15자리).
ALTER TABLE transactions
    ALTER COLUMN anomaly_score TYPE NUMERIC(18, 3);

ALTER TABLE monthly_pattern_snapshots
    ALTER COLUMN variable_daily_average TYPE NUMERIC(17, 2);
