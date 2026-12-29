-- P8 합성 데이터. 실행: psql -v stage=1|2|3|4 -f p8-seed.sql (순서대로 한 번씩). 기준일 2026-12-28 고정.
-- 난수 대신 md5(사용자, 번호, 용도)를 써서 다시 실행해도 같은 데이터가 나온다. 실제 개인 거래나 Kaggle 자료를 쓰지 않는다.
-- S 1,000건/24개월, 일반 회원 O 500건/24개월, M 10,000건/60개월(하루 약 5건), L 100,000건/60개월(하루 약 55건, 스트레스 조건).
\set ON_ERROR_STOP 1
\set QUIET 1
BEGIN;
CREATE FUNCTION pg_temp.h(k text, g int, salt int) RETURNS float8 LANGUAGE sql IMMUTABLE AS
$$ SELECT ('x' || substr(md5(k || ':' || g || ':' || salt), 1, 8))::bit(32)::bigint / 4294967296.0 $$;

-- 회원과 재무정보는 1단계에서 모두 만든다(회원 181명). 비밀번호 해시는 로그인할 수 없는 값이다.
INSERT INTO users (email, password_hash, role, email_verified_at, created_at)
SELECT k || '@p8.perf.test', 'not-a-login', 'ROLE_USER', now(), now()
  FROM (SELECT unnest(ARRAY['s', 'm', 'l']) k UNION ALL SELECT 'o' || lpad(g::text, 3, '0') FROM generate_series(1, 178) g) x
 WHERE :stage = 1;
INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday)
SELECT id, 5000000, DATE '2026-12-28', 'MONTHLY', 3000000, 25 FROM users WHERE :stage = 1;

-- 이번 단계에서 거래를 만들 회원
CREATE TEMP TABLE tgt ON COMMIT DROP AS
SELECT u.id AS uid, split_part(u.email, '@', 1) AS k, x.n, x.m, x.s0
  FROM users u CROSS JOIN LATERAL (SELECT * FROM (VALUES
        ('s', 1, 1000, 24, DATE '2025-01-01'), ('m', 3, 10000, 60, DATE '2022-01-01'), ('l', 4, 100000, 60, DATE '2022-01-01')) v(k, st, n, m, s0)
        WHERE v.k = split_part(u.email, '@', 1) AND v.st = :stage
      UNION ALL SELECT 'o', :stage, 500, 24, DATE '2025-01-01' WHERE u.email ~ '^o[0-9]{3}@'
        AND CASE :stage WHEN 2 THEN substr(u.email, 2, 3)::int BETWEEN 1 AND 18 WHEN 3 THEN substr(u.email, 2, 3)::int BETWEEN 19 AND 178 ELSE FALSE END) x;

INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status, period_start, period_end, created_at, completed_at)
SELECT uid, 'DOMESTIC_CARD', 'p8-' || to_char(ms, 'YYYYMM') || '.csv', encode(sha256(convert_to(k || ms, 'UTF8')), 'hex'), 'synthetic', 'COMPLETED',
       ms, LEAST((ms + INTERVAL '1 month - 1 day')::date, DATE '2026-12-28'), now(), now()
  FROM tgt CROSS JOIN LATERAL (SELECT (s0 + make_interval(months => i))::date AS ms FROM generate_series(0, m - 1) i) d
 ORDER BY ms, uid;

CREATE TEMP TABLE src ON COMMIT DROP AS
-- 매달 고정 5건: 급여, 주거비, 휴대폰, 인터넷, 공과금
SELECT t.uid, t.k, -(i * 5 + f.o) AS g, (t.s0 + make_interval(months => i) + make_interval(days => f.day - 1))::date AS d, f.cat, f.cat AS descr,
       CASE WHEN f.cat = 'Utilities' THEN 80000 + floor(pg_temp.h(t.k, i, 9) * 60)::bigint * 1000 ELSE f.amt END AS amt,
       'FIX' AS kind, f.day AS bday, FALSE AS manual
  FROM tgt t CROSS JOIN LATERAL generate_series(0, t.m - 1) i
 CROSS JOIN (VALUES (1, 25, 'Paycheck', 3000000), (2, 1, 'Mortgage & Rent', 700000), (3, 10, 'Mobile Phone', 55000), (4, 15, 'Internet', 33000), (5, 20, 'Utilities', 0)) f(o, day, cat, amt)
UNION ALL
-- 변동 거래: g % 200으로 종류를 정한다(0과 199 환불 쌍, 1 미연결 환불, 2~4 카드 대금, 5~8 삭제한 수동 거래, 9~10 이상 지출, 11 미분류, 10의 자리 규칙 수동 거래)
SELECT t.uid, t.k, g, LEAST(DATE '2026-12-28', b.d0 + CASE WHEN extract(isodow FROM b.d0) IN (1, 2) AND pg_temp.h(t.k, gg, 2) < 0.35 THEN 6 - extract(isodow FROM b.d0)::int ELSE 0 END
         + CASE WHEN g % 200 = 0 THEN 1 + floor(pg_temp.h(t.k, g, 3) * 10)::int ELSE 0 END) AS d,
       CASE WHEN g % 200 IN (2, 3, 4) THEN 'Credit Card Payment' ELSE c.cat END,
       CASE WHEN g % 200 IN (2, 3, 4) THEN 'Card Payment' ELSE c.cat || ' ' || lpad((1 + floor(12 * power(pg_temp.h(t.k, gg, 5), 2.5)))::text, 2, '0') END,
       GREATEST(100, round(c.base * (0.4 + 1.2 * pg_temp.h(t.k, gg, 6)) * CASE WHEN g % 200 IN (9, 10) THEN 8 ELSE 1 END / 100) * 100)::bigint,
       CASE g % 200 WHEN 0 THEN 'RM' WHEN 199 THEN 'RMO' WHEN 1 THEN 'RU' WHEN 2 THEN 'CP' WHEN 3 THEN 'CP' WHEN 4 THEN 'CP' WHEN 5 THEN 'DEL' WHEN 6 THEN 'DEL'
            WHEN 7 THEN 'DEL' WHEN 8 THEN 'DEL' WHEN 9 THEN 'AN' WHEN 10 THEN 'AN' WHEN 11 THEN 'UN' ELSE 'VAR' END,
       NULL, g % 200 IN (5, 6, 7, 8) OR (g % 200 > 11 AND g % 10 = 2)
  FROM tgt t CROSS JOIN LATERAL generate_series(1, t.n - t.m * 5) g
 CROSS JOIN LATERAL (SELECT CASE WHEN g % 200 = 0 THEN g - 1 ELSE g END AS gg) r
 CROSS JOIN LATERAL (SELECT t.s0 + floor(pg_temp.h(t.k, gg, 1) * (DATE '2026-12-28' - t.s0 + 1))::int AS d0, pg_temp.h(t.k, gg, 4) AS hc) b
 CROSS JOIN LATERAL (SELECT cat, base FROM (VALUES (0.20, 'Restaurants', 14000), (0.38, 'Coffee Shops', 5500), (0.56, 'Groceries', 32000), (0.66, 'Fast Food', 9000),
        (0.74, 'Gas & Fuel', 60000), (0.84, 'Shopping', 45000), (0.89, 'Food & Dining', 18000), (0.93, 'Alcohol & Bars', 35000), (0.96, 'Entertainment', 25000),
        (0.97, 'Electronics & Software', 90000), (0.98, 'Haircut', 25000), (0.99, 'Movies & DVDs', 15000), (1.01, 'Home Improvement', 50000)) w(cum, cat, base)
        WHERE b.hc < cum ORDER BY cum LIMIT 1) c;

-- 저장 순서: 달 → 회원 → 날짜. 회원들이 매달 파일을 올리는 상황처럼 한 회원의 행이 디스크에 달마다 나뉘어 놓인다.
INSERT INTO transactions (user_id, import_id, source, transacted_on, description, normalized_description, amount_krw, tx_type, entry_kind, refund_of_id, category,
        account_name, expense_type, classification_reason, billing_day, is_excluded, exclusion_reason, deleted_at, is_anomaly, anomaly_score, anomaly_reason, row_fingerprint)
SELECT s.uid, CASE WHEN NOT manual THEN b.id END, CASE WHEN manual THEN 'MANUAL' ELSE 'CSV' END, s.d, descr, lower(descr), amt,
       CASE WHEN cat = 'Paycheck' THEN 'INCOME' ELSE 'EXPENSE' END, CASE WHEN kind = 'RU' THEN 'REFUND' ELSE 'NORMAL' END, NULL, cat,
       CASE WHEN NOT manual THEN 'CARD-' || (1 + abs(g) % 2) END,
       CASE WHEN cat = 'Paycheck' OR kind IN ('RU', 'CP') THEN NULL WHEN kind = 'FIX' THEN 'FIXED' WHEN kind = 'UN' THEN 'UNCLASSIFIED' ELSE 'VARIABLE' END,
       CASE WHEN cat = 'Paycheck' OR kind IN ('RU', 'CP', 'UN') THEN NULL WHEN kind = 'FIX' THEN 'CATEGORY_RULE' ELSE 'DEFAULT' END,
       CASE WHEN kind = 'FIX' AND cat <> 'Paycheck' THEN bday END,
       kind IN ('RU', 'RMO', 'CP', 'DEL'), CASE kind WHEN 'RU' THEN 'REFUND_UNMATCHED' WHEN 'RMO' THEN 'REFUND_MATCHED' WHEN 'CP' THEN 'CARD_PAYMENT' WHEN 'DEL' THEN 'MANUAL_DELETED' END,
       CASE WHEN kind = 'DEL' THEN now() END, kind = 'AN', CASE WHEN kind = 'AN' THEN round((2.6 + 3 * pg_temp.h(k, g, 7))::numeric, 3) END,
       CASE WHEN kind = 'AN' THEN 'Z_SCORE' END, encode(sha256(convert_to('p8:' || k || ':' || g, 'UTF8')), 'hex')
  FROM src s LEFT JOIN import_batches b ON b.user_id = s.uid AND b.period_start = date_trunc('month', s.d)::date
 WHERE kind <> 'RM' ORDER BY date_trunc('month', s.d), s.uid, s.d, md5(s.k || s.g);
INSERT INTO transactions (user_id, import_id, source, transacted_on, description, normalized_description, amount_krw, tx_type, entry_kind, refund_of_id, category,
        account_name, is_excluded, exclusion_reason, row_fingerprint)
SELECT s.uid, b.id, 'CSV', s.d, s.descr, lower(s.descr), s.amt, 'EXPENSE', 'REFUND', o.id, s.cat, o.account_name, TRUE, 'REFUND_MATCHED',
       encode(sha256(convert_to('p8:' || s.k || ':' || s.g, 'UTF8')), 'hex')
  FROM src s JOIN transactions o ON o.user_id = s.uid AND o.row_fingerprint = encode(sha256(convert_to('p8:' || s.k || ':' || (s.g - 1), 'UTF8')), 'hex')
  LEFT JOIN import_batches b ON b.user_id = s.uid AND b.period_start = date_trunc('month', s.d)::date
 WHERE s.kind = 'RM' ORDER BY s.d, s.uid;
UPDATE import_batches b SET total_rows = c.n, inserted_count = c.n FROM (SELECT import_id, count(*) n FROM transactions GROUP BY 1) c WHERE c.import_id = b.id AND b.total_rows IS NULL;
UPDATE users u SET ledger_version = c.n FROM (SELECT user_id, count(*) n FROM import_batches GROUP BY 1) c WHERE c.user_id = u.id AND u.id IN (SELECT uid FROM tgt);

-- 처리 완료 이벤트: 단계별 누적 1천, 1만, 10만, 10만. 거래 규모와는 별개의 축이다. 대기 이벤트는 넣지 않는다.
INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status, next_retry_at, created_at, published_at)
SELECT md5('p8-ev-' || g)::uuid, 'USER', u.id, u.id, (ARRAY['ClassificationRequested', 'AnomalyCheckRequested', 'ForecastRequested'])[1 + g % 3],
       '{"trigger": "CSV_IMPORTED"}', 'PUBLISHED', t.ts, t.ts, t.ts + INTERVAL '3 seconds'
  FROM generate_series((SELECT count(*) + 1 FROM outbox_events), (ARRAY[1000, 10000, 100000, 100000])[:stage]) g
 CROSS JOIN LATERAL (SELECT TIMESTAMPTZ '2026-11-28 00:00+09' + g * INTERVAL '25 seconds' AS ts) t
  JOIN LATERAL (SELECT id FROM users WHERE id = (SELECT min(id) FROM users) + floor(pg_temp.h('ev', g::int, 1) * 181)::int) u ON TRUE
 ORDER BY g;
COMMIT;
VACUUM (ANALYZE);
SELECT count(*) AS total_tx, (SELECT count(*) FROM outbox_events) AS events FROM transactions;
