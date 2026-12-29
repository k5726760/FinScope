-- 단계마다 분포와 정합성을 기록한다(읽기 전용).
\pset footer off
SELECT CASE WHEN email ~ '^o' THEN 'O(일반)' ELSE upper(split_part(email, '@', 1)) END AS 회원, count(DISTINCT u.id) AS 회원수, count(t.id) AS 거래, min(t.transacted_on), max(t.transacted_on)
  FROM users u JOIN transactions t ON t.user_id = u.id GROUP BY 1 ORDER BY 1;
SELECT source, entry_kind, coalesce(exclusion_reason, '-') AS 제외, is_anomaly AS 이상, count(*), round(100.0 * count(*) / sum(count(*)) OVER (), 2) AS "%" FROM transactions GROUP BY 1, 2, 3, 4 ORDER BY 5 DESC;
SELECT category, count(*), round(100.0 * count(*) / sum(count(*)) OVER (), 1) AS "%", round(avg(amount_krw)) AS 평균금액 FROM transactions GROUP BY 1 ORDER BY 2 DESC;
SELECT to_char(transacted_on, 'YYYY-MM') AS 월, count(*) FROM transactions GROUP BY 1 ORDER BY 1 DESC LIMIT 13;
SELECT extract(isodow FROM transacted_on) AS 요일, count(*) FROM transactions GROUP BY 1 ORDER BY 1;
SELECT count(*) FILTER (WHERE NOT convalidated) AS 검증안된제약, count(*) FILTER (WHERE contype = 'c') AS "CHECK", count(*) FILTER (WHERE contype = 'f') AS fk, count(*) FILTER (WHERE contype IN ('u', 'p')) AS 유일 FROM pg_constraint WHERE connamespace = 'public'::regnamespace;
SELECT count(*) - count(DISTINCT (user_id, row_fingerprint)) AS 중복지문, count(DISTINCT (user_id, transacted_on, normalized_description, amount_krw)) AS 서로다른내용, count(*) AS 전체 FROM transactions;
SELECT status, count(*) FROM outbox_events GROUP BY 1;
SELECT relname, pg_size_pretty(pg_relation_size(oid)) FROM pg_class WHERE relnamespace = 'public'::regnamespace AND (relname IN ('transactions', 'outbox_events') OR relname ~ '^(idx_tx|uq_tx|transactions_pkey|idx_outbox|outbox_events_pkey|uq_outbox)') ORDER BY pg_relation_size(oid) DESC;
