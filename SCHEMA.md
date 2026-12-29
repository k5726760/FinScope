# SCHEMA.md — 데이터베이스 테이블 및 인덱스 설계 (PostgreSQL)

> 현재 기준: v4.6 (2026-11-24). 과거 변경 이력은 원본 참조.
## 0. 공통 규칙
- PK: `BIGINT GENERATED ALWAYS AS IDENTITY`
- 일시: `TIMESTAMPTZ` (저장은 UTC, 화면과 계산은 KST로 변환). 날짜만 필요한 값은 `DATE`.
- 금액: 원 단위 `BIGINT`. 소수가 생기는 계산 결과만 `NUMERIC`.
- 상태값: `VARCHAR` + `CHECK` 제약 (PostgreSQL `ENUM` 타입은 값 추가·삭제가 번거로워서 쓰지 않음).
- 사용자 데이터 FK는 `ON DELETE CASCADE` (회원 탈퇴 시 함께 삭제).
  - (PY Y0, 2026-12-16 사용자 승인 명세, 미구현 → 2026-12-16 Y3 구현 완료) 회원 탈퇴는 PY Y3에서 `DELETE FROM users` 물리 삭제로 구현한다. 사용자 데이터는 이 CASCADE, 운영 데이터 작성자는 아래 SET NULL 예외를 그대로 쓴다(§13.3).
  - **예외 (PX, 2026-12-09 X0 반영, V8~V11 구현, §12):** 운영 데이터의 작성자·행위자 FK(`notices.created_by`·`updated_by`, `maintenance_windows.created_by`·`updated_by`, `service_mode.updated_by`, `admin_audit_logs.actor_user_id`)는 `ON DELETE SET NULL`이다. 관리자가 탈퇴해도 공지·점검 기록·감사 기록은 남아야 하기 때문이다. 사용자 소유 데이터(`account_tokens` 포함)는 계속 CASCADE다.
- 마이그레이션은 Flyway로 관리한다 (`V1__init.sql`부터).
- `WHERE`가 붙은 UNIQUE(부분 유니크)는 테이블 제약이 아니라 `CREATE UNIQUE INDEX ... WHERE ...`로 만든다. PostgreSQL 테이블 제약 문법은 `WHERE`를 지원하지 않는다.
- **잠금 순서**: ⓪ 작업 선점·멱등성 확인(`idempotency_keys` INSERT, 아웃박스 행·`import_batches` 행의 `claim_token` 확인) → ① `users` → ② `financial_profiles` → ③ `transactions` → ④ 그 밖의 테이블. 트랜잭션별 순서는 SPEC §3.0 표가 기준이다. 순서를 거꾸로 하면 교착 상태가 생긴다. ⓪에서 이미 처리됐거나 선점을 잃었으면 ①로 가기 전에 롤백한다.
  - (PX, 2026-12-09 X0 반영, X7 구현 완료) 역할 변경·최초 관리자 지정은 ⓪ 앞에 역할 advisory 잠금 단계를 둔다. advisory 키 목록은 AGENTS §2가 기준이다.
## 1. `users` (회원 및 인증)
| 컬럼명 | 타입 | 제약조건 | 설명 |
|---|---|---|---|
| `id` | `BIGINT` | `PK, IDENTITY` | 사용자 ID |
| `email` | `VARCHAR(100)` | `NOT NULL` | 로그인 이메일 |
| `password_hash` | `VARCHAR(255)` | `NOT NULL` | BCrypt 해시 |
| `role` | `VARCHAR(20)` | `NOT NULL, CHECK IN ('ROLE_USER','ROLE_ADMIN')` | 권한 |
| `ledger_version` | `BIGINT` | `NOT NULL DEFAULT 0` | 원장 버전. 거래 등록·수정·삭제·제외, 분류 변경 시 1 증가 (SPEC §3.0 증가 규칙표) |
| `analysis_version` | `BIGINT` | `NOT NULL DEFAULT 0` | 이상 판정 결과 버전. ANOMALY 저장에서 판정 필드(`is_anomaly`·`anomaly_reason`·`anomaly_score`)가 실제로 바뀐 행이 있으면 이벤트당 1 증가(2026-11-26 P5 K1). 원장 버전과 분리해 재분석 연쇄를 막는다 (SPEC §3.0) |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT now()` | 가입 일시 |

- **인덱스:** `uq_users_email_lower`: `UNIQUE (lower(email))` — 대소문자만 다른 이메일 중복 가입 방지
- (PX, 2026-12-09 X0 반영, X1·X5 구현 완료) V7에서 `token_version`·`email_verified_at`을 추가했다(§12.1). `role` 컬럼과 `ck_users_role`은 V1에 이미 있어 바꾸지 않는다. 회원가입은 계속 `ROLE_USER`만 넣는다.
## 2. `financial_profiles` (자산·급여 설정, 사용자와 1:1)
| 컬럼명 | 타입 | 제약조건 | 설명 |
|---|---|---|---|
| `user_id` | `BIGINT` | `PK, FK(users.id)` | 사용자 ID (1:1이라 PK로 사용) |
| `current_balance` | `BIGINT` | `NOT NULL, CHECK (>= 0)` | 현금성 자산 (원) |
| `balance_as_of` | `DATE` | `NOT NULL` | 잔액 기준일. 런웨이 시뮬레이션 시작일이자 분석 기준일(`as_of_date`, SPEC §3.0) |
| `pay_cycle` | `VARCHAR(10)` | `NOT NULL, CHECK IN ('MONTHLY','BIWEEKLY')` | 급여 주기 |
| `pay_amount` | `BIGINT` | `NOT NULL, CHECK (>= 0)` | 회당 세후 급여 (원) |
| `payday` | `SMALLINT` | `NULL, CHECK (BETWEEN 1 AND 28)` | 월급일 (`MONTHLY`만) |
| `pay_anchor_date` | `DATE` | `NULL` | 실제 지급일 하나, 이후 14일 간격 (`BIWEEKLY`만) |
| `target_savings` | `BIGINT` | `NOT NULL DEFAULT 0, CHECK (>= 0)` | 기본 목표 저축액 (원) |
| `version` | `BIGINT` | `NOT NULL DEFAULT 0` | 낙관적 락 (JPA `@Version`) |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT now()` | 수정 일시 |

- **제약조건:**
  - `ck_fp_pay_cycle_fields`: `CHECK ((pay_cycle = 'MONTHLY' AND payday IS NOT NULL AND pay_anchor_date IS NULL) OR (pay_cycle = 'BIWEEKLY' AND payday IS NULL AND pay_anchor_date IS NOT NULL))` — 주기에 맞는 필드만 채운다.
- 환산 월급(`MONTHLY`: `pay_amount`, `BIWEEKLY`: `pay_amount × 26 ÷ 12` 버림)은 계산값이라 저장하지 않는다(SPEC §3.D).
- (PX, 2026-12-09 X0 반영. 2026-12-14 X11 DONE으로 V12, X12 DONE으로 V13 작성·TEST DB 적용(2026-12-14 로컬 커밋)) V12·V13에서 `pay_cycle` 값과 `ck_fp_pay_cycle_fields`를 다시 쓰고 `work_days`·`expected_monthly_income`을 추가했다(§12.6·§12.7). 위 정의는 V1 시점의 원래 식이고 현재 제약은 §12.7이다.
- `version`: 두 탭에서 동시에 급여를 수정할 때 나중 요청이 앞 요청을 모르고 덮어쓰는 문제를 막는다.
## 3. `import_batches` (CSV 업로드 단위)
| 컬럼명 | 타입 | 제약조건 | 설명 |
|---|---|---|---|
| `id` | `BIGINT` | `PK, IDENTITY` | import ID |
| `user_id` | `BIGINT` | `NOT NULL, FK(users.id)` | 사용자 ID |
| `source_type` | `VARCHAR(30)` | `NOT NULL, CHECK IN ('KAGGLE_SAMPLE','DOMESTIC_CARD')` | 어댑터 종류 |
| `original_filename` | `VARCHAR(255)` | `NOT NULL` | 업로드 파일명 |
| `file_sha256` | `CHAR(64)` | `NOT NULL` | 파일 해시 (같은 파일 재업로드 감지) |
| `exchange_rate` | `NUMERIC(12, 4)` | `NULL` | 외화 환율 (원화 파일이면 NULL) |
| `file_path` | `VARCHAR(500)` | `NOT NULL` | 서버에 저장한 업로드 파일 경로 (재시작 후 재처리용, SPEC §2.5) |
| `status` | `VARCHAR(20)` | `NOT NULL, CHECK IN ('PENDING','PROCESSING','COMPLETED','FAILED')` | 처리 상태 |
| `claim_token` | `UUID` | `NULL` | 처리 중인 워커의 선점 토큰 |
| `locked_until` | `TIMESTAMPTZ` | `NULL` | 선점 만료 시각. 지나면 다른 워커가 다시 가져간다 |
| `attempt_count` | `SMALLINT` | `NOT NULL DEFAULT 0` | 처리 시도 횟수 (3회 초과 시 `FAILED`) |
| `period_start` | `DATE` | `NULL` | 파일 안 거래의 최소 거래일 (수집 기간 시작) |
| `period_end` | `DATE` | `NULL` | 파일 안 거래의 최대 거래일 (수집 기간 끝) |
| `total_rows` | `INT` | `NULL` | 전체 행 수 |
| `inserted_count` | `INT` | `NOT NULL DEFAULT 0` | 저장된 행 수 |
| `skipped_duplicate_count` | `INT` | `NOT NULL DEFAULT 0` | 중복으로 건너뛴 행 수 |
| `failed_count` | `INT` | `NOT NULL DEFAULT 0` | 파싱 실패 행 수 |
| `failed_rows` | `JSONB` | `NULL` | 실패 행 번호와 사유 `[{row, reason}]` |
| `error_message` | `VARCHAR(500)` | `NULL` | 배치 전체 실패 사유 |
| `warnings` | `JSONB` | `NULL`, `CHECK (warnings IS NULL OR jsonb_typeof(warnings) = 'object')` | 적재 경고 (V2, 2026-11-25 추가). `{"totalCount": n, "items": [...]}`. 항목은 `{type, row, reason}`(`REFUND_UNMATCHED`, 내부 식별용 `refundTransactionId` 포함) 또는 `{type, row, transactionId}`(`POSSIBLE_MANUAL_DUPLICATE`). **항목은 전부 저장**하고 `totalCount`는 항목 수와 같다. 재매칭된 취소 행의 경고는 `refundTransactionId`로 찾아 지운다. API는 앞의 100건만 내보내고 `totalCount`를 `warningCount`로 함께 준다 (API §4.2). 재매칭으로 항목을 지우면 `totalCount`도 같은 UPDATE에서 다시 센다. 적재 전·실패한 import는 NULL |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT now()` | 요청 일시 |
| `started_at` | `TIMESTAMPTZ` | `NULL` | 마지막 처리 시작 일시 |
| `completed_at` | `TIMESTAMPTZ` | `NULL` | 완료·실패 일시 |

- **제약조건 / 인덱스:**
  - `ck_import_claim`: `CHECK ((status = 'PROCESSING') = (claim_token IS NOT NULL AND locked_until IS NOT NULL))` — 처리 중일 때만 선점 정보가 있다
  - `ck_import_warnings_object` (V2): `CHECK (warnings IS NULL OR jsonb_typeof(warnings) = 'object')`
  - `ck_import_period`: `CHECK (status <> 'COMPLETED' OR (period_start IS NOT NULL AND period_end IS NOT NULL AND period_start <= period_end))` — 완료된 import는 수집 기간이 있다
  - `idx_import_claimable`: `(created_at) WHERE status = 'PENDING'`, `idx_import_lease`: `(locked_until) WHERE status = 'PROCESSING'` — 워커의 선점·복구 조회
  - `uq_import_in_progress`: `UNIQUE (user_id) WHERE status IN ('PENDING','PROCESSING')` — **사용자당 처리 중 업로드 1건** (SPEC §2.6)
  - `uq_import_completed_file`: `UNIQUE (user_id, file_sha256) WHERE status = 'COMPLETED'` — 성공한 파일의 재적재 방지. 실패한 파일은 다시 올릴 수 있다.
  - `idx_import_user_created`: `(user_id, created_at DESC, id DESC)` — 업로드 이력 커서 조회(API.md §1.6)
  - `idx_import_user_period`: `(user_id, period_start, period_end) WHERE status = 'COMPLETED'` — 관측 일수 계산(SPEC §3.B)
- **관측 일수 계산** (수집 기간이 겹쳐도 날짜는 한 번만 센다):
  ```sql
  WITH coverage AS (
    SELECT range_agg(r) AS m
      FROM (SELECT daterange(period_start, period_end, '[]') AS r
              FROM import_batches WHERE user_id = :user_id AND status = 'COMPLETED'
            UNION ALL
            SELECT daterange(transacted_on, transacted_on, '[]')
              FROM transactions WHERE user_id = :user_id AND source = 'MANUAL' AND deleted_at IS NULL
               AND transacted_on BETWEEN :basis_start AND :basis_end) x
  )
  SELECT COALESCE(sum(upper(r) - lower(r)), 0) AS observed_days
    FROM coverage, unnest(coverage.m * datemultirange(daterange(:basis_start, :basis_end, '[]'))) AS r;
  ```
  `range_agg`와 `datemultirange`는 PostgreSQL 14 이상 기능이다.
- **수집 기간이 넓어졌는지** (CSV 적재 시 원장 버전을 올릴지 판단, SPEC §3.0): 위 `coverage.m`을 새 import를 넣기 **전에** 계산해 두고, `NOT (coverage.m @> daterange(:period_start, :period_end, '[]'))`이면 넓어진 것이다. 기존 수집 기간에 다 들어가는 전부 중복 파일은 `false`가 된다(PostgreSQL 16에서 확인).
- 릴레이는 이벤트를 처리 직전에 1건씩 선점하고 `id` 순서로 처리한다(§7, 2026-11-26 P5 K1).
- **워커 선점 쿼리** (트랜잭션 1, 바로 커밋):
  ```sql
  UPDATE import_batches
     SET status = 'PROCESSING', claim_token = :token, locked_until = now() + interval '10 minutes',
         attempt_count = attempt_count + 1, started_at = now()
   WHERE id = (SELECT id FROM import_batches
                WHERE status = 'PENDING' OR (status = 'PROCESSING' AND locked_until < now())
                ORDER BY created_at
                LIMIT 1
                FOR UPDATE SKIP LOCKED)
  RETURNING id, user_id, file_path, attempt_count;
  ```
  - `attempt_count`가 3을 넘으면 처리하지 않고 `FAILED`(`error_message = 'MAX_ATTEMPTS_EXCEEDED'`)로 바꾼다.
  - 적재 트랜잭션의 마지막 상태 변경은 `WHERE id = :id AND claim_token = :token`으로 한다. 0건이면 선점을 잃은 것이므로 전체를 롤백한다.
## 4. `idempotency_keys` (요청 단위 멱등성)
| 컬럼명 | 타입 | 제약조건 | 설명 |
|---|---|---|---|
| `user_id` | `BIGINT` | `PK(복합), FK(users.id)` | 사용자 ID |
| `idem_key` | `VARCHAR(100)` | `PK(복합)` | `Idempotency-Key` 헤더 값 |
| `request_hash` | `CHAR(64)` | `NOT NULL` | 요청 해시 (같은 key, 다른 요청 감지). 업로드는 파일 SHA-256과 폼 파라미터로 계산 |
| `response_status` | `SMALLINT` | `NULL` | 저장된 HTTP 상태 코드 |
| `response_body` | `JSONB` | `NULL` | 저장된 응답 본문 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT now()` | 생성 일시 |
| `expires_at` | `TIMESTAMPTZ` | `NOT NULL` | 만료 일시 (`created_at` + 24시간). `expires_at ≤ 현재 시각`이면 만료 (SPEC §2.4 만료 정책) |

- **PK:** `(user_id, idem_key)` — 키는 사용자별로 고유하면 된다.
- **인덱스:** `idx_idem_expires`: `(expires_at)` — 만료 키 정리 배치용
- **만료 키 재사용** (SPEC §2.4, 2026-11-24): 1단계 INSERT는 만료 행만 덮어쓰는 원자적 UPSERT다. `created_at`·`expires_at`은 앱 `Clock` 값(마이크로초)으로 넣는다.
  ```sql
  INSERT INTO idempotency_keys (user_id, idem_key, request_hash, created_at, expires_at)
  VALUES (:user_id, :key, :hash, :now, :now + interval '24 hours')
  ON CONFLICT (user_id, idem_key) DO UPDATE
     SET request_hash = EXCLUDED.request_hash, response_status = NULL, response_body = NULL,
         created_at = EXCLUDED.created_at, expires_at = EXCLUDED.expires_at
   WHERE idempotency_keys.expires_at <= :now;
  ```
  1건이면 이 요청이 키를 선점했다(신규 또는 만료 키 재사용). 0건이면 유효한 키가 있으므로 아래 3단계로 간다.
- **정리 배치 쿼리** (한 문장, 잠긴 행은 건너뜀):
  ```sql
  DELETE FROM idempotency_keys
   WHERE (user_id, idem_key) IN (SELECT user_id, idem_key FROM idempotency_keys
                                  WHERE expires_at <= :now ORDER BY expires_at LIMIT :batch
                                  FOR UPDATE SKIP LOCKED)
     AND expires_at <= :now;
  ```
- **처리 흐름** (SPEC §2.4): 키 INSERT, 비즈니스 데이터 저장, 응답 기록을 **한 트랜잭션**에서 한다.
  1. 트랜잭션의 첫 문장으로 키를 선점한다: 위 UPSERT(만료 행만 갱신, 유효한 행은 그대로). 같은 키의 다른 트랜잭션이 진행 중이면 PostgreSQL이 그 트랜잭션이 끝날 때까지 기다리게 한다.
  2. 1건 삽입 → 비즈니스 처리 → 같은 트랜잭션 끝에서 `response_status`, `response_body`를 채우고 커밋.
  3. 0건 → 트랜잭션을 롤백하고 기존 행을 조회한다. `request_hash`가 같으면 저장된 응답을 반환하고, 다르면 `409 IDEMPOTENCY_KEY_REUSED`.
- 키 기록과 비즈니스 데이터가 함께 커밋되거나 함께 롤백되므로, 장애가 나도 "키는 있는데 데이터가 없는" 상태나 "데이터는 있는데 키가 없는" 상태가 생기지 않는다. 그래서 `IN_PROGRESS` 상태가 필요 없다.
- 커밋된 행은 항상 `response_status`, `response_body`가 채워져 있다. 커밋 전 같은 트랜잭션 안에서만 NULL이다(애플리케이션 규칙, AGENTS.md §4).
- 오류 응답(4xx/5xx)은 저장하지 않는다. 트랜잭션이 롤백되므로 같은 키로 다시 시도할 수 있다.
## 5. `transactions` (수입/지출 원장)
| 컬럼명 | 타입 | 제약조건 | 설명 |
|---|---|---|---|
| `id` | `BIGINT` | `PK, IDENTITY` | 거래 ID |
| `user_id` | `BIGINT` | `NOT NULL, FK(users.id)` | 사용자 ID |
| `import_id` | `BIGINT` | `NULL, FK(import_batches.id) ON DELETE SET NULL` | 업로드 출처 (수동 등록이면 NULL) |
| `source` | `VARCHAR(10)` | `NOT NULL, CHECK IN ('CSV','MANUAL')` | 등록 경로 |
| `transacted_on` | `DATE` | `NOT NULL` | 거래 일자 (CSV `Date`) |
| `description` | `VARCHAR(200)` | `NOT NULL` | 적요/가맹점명 원문 |
| `normalized_description` | `VARCHAR(200)` | `NOT NULL` | 공백·대소문자·특수문자 정규화 값 (반복 결제 감지, fingerprint용) |
| `amount_krw` | `BIGINT` | `NOT NULL, CHECK (> 0)` | 원화 금액 (항상 양수) |
| `original_amount` | `NUMERIC(15, 2)` | `NULL` | 외화 원금액 (원화면 NULL) |
| `original_currency` | `CHAR(3)` | `NULL` | 외화 통화 코드 (예: `USD`) |
| `tx_type` | `VARCHAR(10)` | `NOT NULL, CHECK IN ('INCOME','EXPENSE')` | 수입/지출 |
| `entry_kind` | `VARCHAR(10)` | `NOT NULL DEFAULT 'NORMAL', CHECK IN ('NORMAL','REFUND')` | 일반 거래 / 카드 취소·환불 행 (SPEC §2.2) |
| `refund_of_id` | `BIGINT` | `NULL, FK(transactions.id)` (`ON DELETE` 동작 없음 = `NO ACTION`) | 취소 행이 연결된 원거래 ID (매칭 성공 시) |
| `category` | `VARCHAR(50)` | `NOT NULL` | 카테고리 |
| `account_name` | `VARCHAR(50)` | `NULL` | 결제 수단/계좌 |
| `expense_type` | `VARCHAR(20)` | `NULL, CHECK IN ('FIXED','VARIABLE','UNCLASSIFIED')` | 지출 성격. 수입, 카드대금 이체, 취소 행은 NULL. 환불된 원거래는 분류를 유지한다(집계에서는 제외) |
| `classification_reason` | `VARCHAR(30)` | `NULL, CHECK IN ('USER_OVERRIDE','CATEGORY_RULE','RECURRING_PATTERN','DEFAULT')` | 분류 근거 |
| `is_user_overridden` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 사용자 확정 여부 |
| `billing_day` | `SMALLINT` | `NULL, CHECK (BETWEEN 1 AND 31)` | 고정비 결제일 (`FIXED`만) |
| `is_excluded` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 집계 제외 여부 |
| `exclusion_reason` | `VARCHAR(20)` | `NULL, CHECK IN ('CARD_PAYMENT','REFUND_MATCHED','REFUND_UNMATCHED','MANUAL_DELETED')` | 제외 사유 (SPEC §2.2, §2.7) |
| `deleted_at` | `TIMESTAMPTZ` | `NULL` | 수동 거래 소프트 삭제 일시 (SPEC §2.7) |
| `is_anomaly` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 이상 지출 여부 |
| `anomaly_score` | `NUMERIC(18, 3)` | `NULL` | Z-Score 등 점수 (V3에서 `NUMERIC(8, 3)`을 확대, 2026-11-26 승인. 이상 판정 계약의 이론 범위 \|z\| ≈ 7.21 × 10^13, 양수·음수) |
| `anomaly_reason` | `VARCHAR(30)` | `NULL, CHECK IN ('Z_SCORE','INSUFFICIENT_SAMPLES','ZERO_VARIANCE','BASELINE_TOO_LARGE')` | 판정 사유 (SPEC §3.C). `Z_SCORE`만 이상 지출이고 나머지는 판정 불가 사유 |
| `anomaly_checked_at` | `TIMESTAMPTZ` | `NULL` | 마지막으로 이상 판정 결과가 바뀌어 저장된 시각(앱 Clock). 같은 결과로 다시 판정하면 바꾸지 않는다(마지막 실행 시각이 아님, 2026-11-26 P5 K2). NULL이면 아직 판정 결과가 저장된 적 없음 |
| `row_fingerprint` | `CHAR(64)` | `NOT NULL` | 행 단위 중복 판정 해시 (SPEC §2.4) |
| `version` | `BIGINT` | `NOT NULL DEFAULT 0` | 행 버전. 분석 결과는 `WHERE version = :version`으로만 저장 (SPEC §3.0) |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT now()` | 적재 일시 |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT now()` | 수정 일시 |

- **제약조건:**
  - `uq_tx_user_fingerprint`: `UNIQUE (user_id, row_fingerprint)` — 적재는 `INSERT ... ON CONFLICT (user_id, row_fingerprint) DO NOTHING`
  - `ck_tx_income_no_expense_type`: `CHECK (tx_type = 'EXPENSE' OR expense_type IS NULL)` — 수입에는 지출 성격이 없다
  - `ck_tx_override_confirmed`: `CHECK (NOT is_user_overridden OR COALESCE(expense_type IN ('FIXED','VARIABLE'), FALSE))` — 사용자 확정값은 미분류(NULL 포함)일 수 없다
  - `ck_tx_billing_day_fixed`: `CHECK (billing_day IS NULL OR expense_type IS NOT DISTINCT FROM 'FIXED')`
  - `ck_tx_currency_pair`: `CHECK ((original_amount IS NULL) = (original_currency IS NULL))`
  - `ck_tx_exclusion_reason`: `CHECK (is_excluded = (exclusion_reason IS NOT NULL))` — 제외된 행은 반드시 사유가 있다
  - `ck_tx_deleted_reason`: `CHECK ((deleted_at IS NOT NULL) = (exclusion_reason IS NOT DISTINCT FROM 'MANUAL_DELETED'))` — 삭제 일시와 삭제 사유는 함께 있다
  - `ck_tx_deleted_manual_only`: `CHECK (deleted_at IS NULL OR source = 'MANUAL')` — CSV 거래는 삭제할 수 없다
  - `ck_tx_refund_csv_only`: `CHECK (entry_kind = 'NORMAL' OR source = 'CSV')` — 취소 행은 카드 내역(CSV)에서만 온다
  - `ck_tx_unclassifiable_rows`: `CHECK (NOT (exclusion_reason IS NOT DISTINCT FROM 'CARD_PAYMENT' OR entry_kind = 'REFUND') OR expense_type IS NULL)` — 카드대금 이체와 취소 행은 분류하지 않는다
  - `ck_tx_anomaly_reason`: `CHECK (NOT is_anomaly OR anomaly_reason IS NOT DISTINCT FROM 'Z_SCORE')`
  - `ck_tx_anomaly_active`: `CHECK (NOT (is_anomaly AND is_excluded))` — 집계 제외 거래(환불된 원거래 포함)는 이상 지출이 아니다
  - `ck_tx_refund_expense`: `CHECK (entry_kind = 'NORMAL' OR tx_type = 'EXPENSE')` — 취소 행은 지출의 취소다
  - `ck_tx_refund_excluded`: `CHECK (entry_kind = 'NORMAL' OR COALESCE(exclusion_reason IN ('REFUND_MATCHED','REFUND_UNMATCHED'), FALSE))` — 취소 행은 항상 집계 제외
  - `ck_tx_refund_link`: `CHECK ((refund_of_id IS NOT NULL) = (entry_kind = 'REFUND' AND exclusion_reason IS NOT DISTINCT FROM 'REFUND_MATCHED'))` — 매칭된 취소 행만 원거래를 가리킨다
  - `ck_tx_refund_not_self`: `CHECK (refund_of_id IS DISTINCT FROM id)`
  - `uq_tx_refund_of`: `UNIQUE (refund_of_id) WHERE refund_of_id IS NOT NULL` — 원거래 하나에 취소 행 하나 (MVP는 전액 취소만 지원)
- **CHECK와 NULL**: PostgreSQL의 CHECK는 식의 결과가 NULL이어도 통과한다. NULL이 될 수 있는 컬럼을 `=`나 `IN`으로 비교하는 제약은 `COALESCE(..., FALSE)` 또는 `IS NOT DISTINCT FROM`으로 쓴다. 이 규칙을 지키지 않은 v3의 세 제약은 NULL 값으로 잘못된 행을 허용했다.
- 원거래가 같은 사용자의 `NORMAL` 지출인지는 CHECK로 검사할 수 없으므로 애플리케이션이 매칭 쿼리에서 보장한다(SPEC §2.2).
- **`refund_of_id`의 삭제 동작**: `ON DELETE SET NULL`을 쓰지 않는다. 원거래를 지우면 취소 행의 `refund_of_id`만 NULL이 되고 `exclusion_reason = REFUND_MATCHED`는 남아 `ck_tx_refund_link` 위반으로 삭제가 실패한다(PostgreSQL 16에서 확인, 오류 메시지도 CHECK 위반이라 원인을 알기 어렵다).
  - API의 삭제는 수동 거래의 **소프트 삭제**뿐이고 행을 지우지 않는다(SPEC §2.7). 환불은 CSV 거래에만 연결되므로 소프트 삭제가 환불 연결을 건드리지 않는다. 이 규칙은 운영자가 DB에서 직접 지우는 경우를 위한 것이다.
  - 기본값 `NO ACTION`이면 원거래만 지울 때 명확한 FK 오류가 난다. 원거래를 지우려면 애플리케이션이 같은 트랜잭션에서 취소 행을 먼저 `REFUND_UNMATCHED`로 되돌린다(`refund_of_id = NULL`).
  - 회원 탈퇴(`users` 삭제 → `ON DELETE CASCADE`)는 원거래와 취소 행이 같은 문장에서 함께 지워지므로 `NO ACTION`에서도 성공한다(확인함).
- **인덱스:**
  - `idx_tx_user_date`: `(user_id, transacted_on DESC, id DESC) WHERE deleted_at IS NULL` — 거래 목록 커서 조회(삭제된 수동 거래는 목록에 나오지 않는다). 커서 조건 `(transacted_on, id) < (:d, :id)`와 정렬이 이 인덱스를 그대로 탄다(API.md §1.6)
  - `idx_tx_user_expense_active`: `(user_id, transacted_on) INCLUDE (amount_krw, expense_type) WHERE tx_type = 'EXPENSE' AND entry_kind = 'NORMAL' AND is_excluded = FALSE AND is_anomaly = FALSE` — **지출 예측·단순 평균 폴백 집계용 부분 인덱스**. 집계에 쓰는 행만 담아서 작고, 필요한 값이 인덱스에 있어 테이블을 읽지 않는다(Index Only Scan).
  - `idx_tx_user_category_date`: `(user_id, category, transacted_on)` — 이상 탐지용 카테고리별 분포 조회
  - `idx_tx_unclassified`: `(user_id) WHERE expense_type = 'UNCLASSIFIED'` — 재분류 대상 조회
  - `idx_tx_import`: `(import_id)` — import 단위 조회와 FK 삭제 성능
  - `idx_tx_refund_candidates`: `(user_id, account_name, normalized_description, amount_krw, transacted_on) WHERE entry_kind = 'NORMAL' AND tx_type = 'EXPENSE' AND source = 'CSV'` — 취소 행의 원거래 매칭 (수동 거래는 후보가 아님, SPEC §2.2)
  - `idx_tx_refund_unmatched`: `(user_id) WHERE exclusion_reason = 'REFUND_UNMATCHED'` — 재매칭 대상 조회
- `row_fingerprint`의 계산식은 SPEC §2.4가 기준이다: `SHA-256(user_id, transacted_on, tx_type, entry_kind, normalized_description, amount_key, account_name, occurrence_index)`. `amount_key`는 외화면 `원통화:원금액`(예: `USD:11.11`), 원화면 `KRW:원화금액`이다. 환율이 달라도 같은 외화 거래는 같은 키가 된다.
  - 수동 등록 거래(`source = MANUAL`)는 `SHA-256(user_id, "MANUAL", idem_key, created_at)`이다. `created_at`은 선점한 `idempotency_keys` 행의 생성 시각(UTC, 마이크로초 6자리 고정 문자열)이다(2026-11-24 변경, SPEC §2.4). 변경 전 식으로 저장된 행은 그대로 두며, `uq_tx_user_fingerprint`는 유지한다.
- `source_type`이 `KAGGLE_SAMPLE`인 데이터는 DATASET.md의 D1뿐이다. D2·D3·D4는 DB에 적재하지 않는다.
- 기존 `idx_tx_user_spent_at (user_id, is_excluded, spent_at DESC)`는 `idx_tx_user_date`와 부분 인덱스로 대체한다.
## 6. `monthly_pattern_snapshots` (예측 결과 스냅샷, 폴백용)
| 컬럼명 | 타입 | 제약조건 | 설명 |
|---|---|---|---|
| `id` | `BIGINT` | `PK, IDENTITY` | 스냅샷 ID |
| `user_id` | `BIGINT` | `NOT NULL, FK(users.id)` | 사용자 ID |
| `target_month` | `DATE` | `NOT NULL, CHECK (EXTRACT(DAY FROM target_month) = 1)` | 예측 대상 월 (= 분석 기준일이 속한 달, 매월 1일로 저장, 예: `2026-12-01`) |
| `as_of_date` | `DATE` | `NOT NULL` | 산출에 쓴 분석 기준일 (SPEC §3.0) |
| `ledger_version` | `BIGINT` | `NOT NULL` | 산출에 쓴 원장 버전 (`users.ledger_version`) |
| `analysis_version` | `BIGINT` | `NOT NULL` | 산출에 쓴 이상 판정 결과 버전 (`users.analysis_version`) |
| `profile_version` | `BIGINT` | `NOT NULL` | 산출에 쓴 프로필 버전 (`financial_profiles.version`) |
| `fixed_monthly_total` | `BIGINT` | `NOT NULL` | 월 고정 지출 합계 (원) |
| `variable_daily_average` | `NUMERIC(17, 2)` | `NOT NULL` | 변동 지출 일평균 (V3에서 `NUMERIC(15, 2)`를 확대, 2026-11-26 승인. 예측 금액이 안전 정수 안일 때 최대 약 3.22 × 10^14) |
| `predicted_monthly_expense` | `BIGINT` | `NOT NULL` | 예상 월 지출 (원, 올림) |
| `fixed_schedule` | `JSONB` | `NOT NULL DEFAULT '[]'` | `[{name, amount, billing_day}]` — 폴백 시에도 일자별 런웨이 계산에 필요 |
| `anomaly_total` | `BIGINT` | `NOT NULL DEFAULT 0` | 제외한 이상 지출 합계 |
| `basis_months` | `SMALLINT` | `NOT NULL` | 기준 개월 수 |
| `observed_days` | `INT` | `NOT NULL` | 관측 일수 |
| `low_confidence` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 데이터 부족 경고 |
| `analytics_version` | `VARCHAR(20)` | `NOT NULL` | 분석 로직 버전 |
| `generated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT now()` | 산출 일시 (35일 유효성 판단 기준). 실제로 예측을 다시 실행해 정상 결과를 저장할 때마다 앱 Clock으로 갱신(결과가 같아도, SPEC §4) |
| `long_term_monthly_expense` | `BIGINT` | `NULL, CHECK (IS NULL OR BETWEEN 0 AND 9007199254740991)` | 장기 월평균 예상 지출(고정비 + 일평균 × 30.4375, 올림). V4 추가(2026-11-27 P5 5-6 F7). V4 전 행은 NULL |
| `coverage_ratio` | `NUMERIC(5, 2)` | `NULL, CHECK (IS NULL OR BETWEEN 0 AND 1)` | 수집 비율(관측 일수 ÷ 기준 기간 달력 일수, 소수 둘째 자리). V4 추가. V4 전 행은 NULL |

- **제약조건:** `uq_snapshot_user_month`: `UNIQUE (user_id, target_month)` — 대상 월마다 1건, 갱신은 `ON CONFLICT (user_id, target_month) DO UPDATE SET ... WHERE EXCLUDED.ledger_version >= s.ledger_version AND EXCLUDED.analysis_version >= s.analysis_version AND EXCLUDED.profile_version >= s.profile_version ... RETURNING id`(세 버전을 각각 비교, 사전식 튜플 비교가 아님, 2026-11-27 P5 5-6 F5). 0건이면 결과를 버리고 예산 알림을 만들지 않는다. 이 조건은 2차 안전장치이고, 1차는 저장 직전 "요청 때 버전 = 지금 버전" 확인이다(SPEC §3.0, AGENTS §2)
- **제약조건:** `ck_snapshot_as_of_month`: `CHECK (date_trunc('month', as_of_date)::date = target_month)` — 대상 월과 기준일이 어긋나지 않게 한다
- **제약조건 (V4):** `ck_snapshot_long_term_range`, `ck_snapshot_coverage_range`(위 범위, NULL 허용), `ck_snapshot_v4_pair`: `CHECK ((long_term_monthly_expense IS NULL) = (coverage_ratio IS NULL))` — 둘 다 NULL(V4 전 스냅샷, 완전한 예측 결과가 아님)이거나 둘 다 값이 있다. 0·0.00은 실제 계산값이고 NULL과 구분한다. 새 정상 스냅샷은 두 값을 반드시 저장한다
- **인덱스:** `idx_snapshot_user_generated`: `(user_id, generated_at DESC)` — 사용자별 최근 생성 순 조회용. 폴백 선택은 생성 순이 아니라 대상 월로 고르므로 이 인덱스를 쓰지 않는다(아래)
- 폴백 선택 순서는 SPEC §1.4를 따른다: 대상 월이 같은 스냅샷 → 없으면 직전 대상 월 스냅샷. 둘 다 생성 후 35일 이내여야 한다.
  - 실제 조회 (2026-11-27 P5 5-7): `WHERE user_id = ? AND target_month IN (요청 월, 정확히 1개월 전)` 한 번(최대 2행), `uq_snapshot_user_month`로 찾는다. 유효성 검사(35일·미래 시각·V4 NULL·세 버전·값 범위·일정 JSON)는 애플리케이션에서 하고 행을 고치지 않는다(SPEC §4). 신규 인덱스는 필요 없다.
- 대상 월마다 1건씩 남으므로 별도 이력 테이블 없이 월별 이력이 쌓인다. 12개월보다 오래된 행은 정리 배치로 삭제한다: 사용자의 현재 프로필 대상 월 − 12개월보다 이전인 `target_month`만, 미래 대상 월은 남긴다(SPEC §4, 2026-11-27 P5 5-8). 실제 조회는 `idx_snapshot_user_generated`가 아니라 사용자별 `target_month` 조건이다.
## 7. `outbox_events` (트랜잭셔널 아웃박스)
| 컬럼명 | 타입 | 제약조건 | 설명 |
|---|---|---|---|
| `id` | `BIGINT` | `PK, IDENTITY` | 내부 ID (처리 순서) |
| `event_id` | `UUID` | `NOT NULL, UNIQUE` | 이벤트 고유 ID (컨슈머 중복 처리 방지용) |
| `aggregate_type` | `VARCHAR(30)` | `NOT NULL` | `IMPORT_BATCH`, `TRANSACTION` 등 |
| `aggregate_id` | `BIGINT` | `NOT NULL` | 대상 ID |
| `user_id` | `BIGINT` | `NOT NULL, FK(users.id) ON DELETE CASCADE` | 이벤트가 속한 사용자 (같은 사용자 이벤트 순차 처리용) |
| `event_type` | `VARCHAR(50)` | `NOT NULL, CHECK IN ('ClassificationRequested','AnomalyCheckRequested','ForecastRequested')` | 분석 파이프라인 단계 (SPEC §3.0) |
| `payload` | `JSONB` | `NOT NULL` | 이벤트 내용 |
| `status` | `VARCHAR(20)` | `NOT NULL DEFAULT 'PENDING', CHECK IN ('PENDING','PROCESSING','PUBLISHED','DEAD')` | 처리 상태 |
| `claim_token` | `UUID` | `NULL` | 선점한 릴레이의 토큰 |
| `locked_until` | `TIMESTAMPTZ` | `NULL` | 선점 만료 시각 (기본 120초) |
| `retry_count` | `SMALLINT` | `NOT NULL DEFAULT 0` | 실패 횟수 (5회째 실패 시 `DEAD`) |
| `next_retry_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT now()` | 다음 시도 시각 (지수 백오프) |
| `last_error` | `VARCHAR(500)` | `NULL` | 마지막 실패 사유 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT now()` | 생성 일시 |
| `published_at` | `TIMESTAMPTZ` | `NULL` | 발행 완료 일시 |

- **제약조건:** `ck_outbox_claim`: `CHECK ((status = 'PROCESSING') = (claim_token IS NOT NULL AND locked_until IS NOT NULL))`
- **인덱스:** `idx_outbox_pending`: `(next_retry_at) WHERE status = 'PENDING'`, `idx_outbox_lease`: `(locked_until) WHERE status = 'PROCESSING'`
- **왜 선점 상태가 필요한가**: `FOR UPDATE SKIP LOCKED`의 행 잠금은 트랜잭션이 끝나면 풀린다. Analytics 호출을 트랜잭션 밖에서 하므로(AGENTS.md §2), 잠금만으로는 호출 중인 이벤트를 다른 릴레이가 다시 가져갈 수 있다. 그래서 선점을 DB 상태(`PROCESSING` + 만료 시각)로 남긴다.
- **처리는 세 트랜잭션으로 나눈다** (2026-11-26 P5 5-3 승인 K1·K2·K3·K9로 갱신. 구현 `OutboxRepository`·`OutboxRelay`):
  1. **선점** (짧은 트랜잭션, 바로 커밋). **처리 직전에 1건씩** 선점하고 polling 한 번에 최대 10건을 처리한다(10건을 한꺼번에 선점하지 않는다. 기다리는 이벤트가 앞 처리 때문에 만료되어 실패 횟수를 잃지 않게 하기 위해서다).
     - 먼저 전역 트랜잭션 advisory lock `pg_advisory_xact_lock(OutboxRepository.CLAIM_LOCK_KEY)`를 잡아 선점 트랜잭션끼리 하나씩 실행한다. 앞 작업자가 커밋한 `PROCESSING`을 다음 작업자가 반드시 보므로 **같은 사용자의 유효한 `PROCESSING`은 최대 1건**이다. 잠금은 선점 커밋과 함께 풀리고 외부 호출·저장까지 쥐지 않는다.
     - 시각 `:now`는 앱 `Clock`(마이크로초)이며 잠금을 얻은 **뒤에** 읽는다. 유효 = `locked_until > :now`, 만료 = `locked_until <= :now`(모든 경로가 같은 경계).
     ```sql
     SELECT o.id, o.status, o.retry_count FROM outbox_events o
      WHERE o.event_type IN (:처리기가 등록된 종류)
        AND ((o.status = 'PENDING' AND o.next_retry_at <= :now)
             OR (o.status = 'PROCESSING' AND o.locked_until <= :now))
        AND NOT EXISTS (SELECT 1 FROM outbox_events p          -- 같은 사용자의 유효한 처리 중 이벤트가 있으면 건너뜀
                         WHERE p.user_id = o.user_id AND p.status = 'PROCESSING' AND p.locked_until > :now)
      ORDER BY o.id LIMIT 1
      FOR UPDATE OF o SKIP LOCKED;
     -- 그 행을: status = 'PROCESSING', claim_token = :새 토큰, locked_until = :now + 120초,
     --          만료된 PROCESSING을 다시 선점하면 retry_count + 1, last_error = 'LEASE_EXPIRED'
     -- 다시 선점하며 retry_count가 5에 닿으면 처리하지 않고 DEAD, last_error = 'LEASE_EXPIRED_LIMIT'
     ```
     - 처리기가 없는 종류는 선점하지 않는다. 정상 `PENDING`의 첫 선점은 retry_count를 바꾸지 않는다.
     - 인덱스: `idx_outbox_user_processing`: `(user_id) WHERE status = 'PROCESSING'`
  2. **외부 호출** (트랜잭션 없음): 선점한 이벤트 하나를 Analytics에 보낸다. 입력 읽기는 그 전에 읽기 전용(`REPEATABLE READ`) 트랜잭션에서 끝낸다.
     - **선점 연장**: `locked_until = max(현재 값, min(:now + 120초, 선점 시각 + 15분))`을 `WHERE id = :id AND claim_token = :token AND status = 'PROCESSING' AND locked_until > :now`로만 한다. 토큰이 다르면 멈추고 아무것도 바꾸지 않는다. 만료된 선점은 연장하지 않는다. 이미 상한(선점 시각 + 15분, 잠정값)까지 늘어났어도 **아직 유효하면 실패가 아니라 그대로 계속**하고(2026-11-26 P5 D1), 실제로 상한 시각에 닿아 만료됐을 때만 `LEASE_CAP_EXCEEDED`(상한 전 일반 만료는 `LEASE_EXPIRED`)로 기록한다. 다시 선점하면 새 수명(새 선점 시각)이 된다. 저장 트랜잭션 직전에 한 번 더 연장한다.
     - **선점 만료 산정식**: 이벤트 하나 기준 `만료 시간 > 이벤트당 최악 처리 시간 + 여유`. 이벤트당 최악 ≈ (connect 1초 + read 3초) × 2회(재시도 1회) + 백오프 약 1초 ≈ 9초라 120초면 충분하다. 분할 호출처럼 긴 처리는 연장으로 늘린다(상한은 5-4·5-5 측정 후 확정).
     - v4의 "100건, 60초"는 이 식을 만족하지 못했다. 묶음 크기나 타임아웃을 바꾸면 다시 계산한다.
  3. **결과 저장** (짧은 트랜잭션)
     - 첫 문장: 행을 `FOR UPDATE`로 잡은 뒤 현재 시각으로 `claim_token`과 만료를 확인한다. 토큰이 다르면 아무것도 바꾸지 않고 끝낸다.
     - 결과 반영, 다음 단계(또는 재예약) 이벤트 INSERT, 그리고 마지막에 `UPDATE ... SET status = 'PUBLISHED', published_at = :now, claim_token = NULL, locked_until = NULL WHERE id = :id AND claim_token = :token AND status = 'PROCESSING' AND locked_until > :now`(이 시점의 현재 시각으로 다시 확인).
     - **0건이면 선점을 잃었거나 저장 중 만료된 것**이므로 결과 반영·다음 이벤트·알림까지 전부 롤백한다. 같은 이벤트의 결과가 두 번 저장되지 않는다.
  4. **실패 기록** (저장이 롤백된 뒤 별도 짧은 트랜잭션): 행을 `FOR UPDATE`로 잡고 **같은 토큰일 때만**(만료됐어도 아무도 다시 선점하지 않았으면) 바꾼다. 다른 작업자가 다시 선점했으면 아무것도 바꾸지 않아 실패 횟수가 두 번 오르지 않는다. 이것마저 실패하면 `PROCESSING`으로 남고 선점 만료 → 재선점(+1) 경로로 복구된다.
     - 일반 실패: `retry_count = n`(+1), n이 5면 `DEAD`, 아니면 `PENDING`, `next_retry_at = :now + min(10초 × 2^(n−1), 600초)` (10·20·40·80초 → 5번째 DEAD).
     - 즉시 `DEAD`(retry_count +1): `INVALID_REQUEST`(400), `CONTRACT_VIOLATION`, `USAGE_TRANSACTION_ACTIVE`·`USAGE_INVALID_REQUEST_ID`·`USAGE_REQUEST_LIMIT`, `FORECAST_OUT_OF_RANGE`, `RELAY_METADATA_INVALID`, `PAYLOAD_INVALID`(손상된 업무 페이로드: 알 수 없는 trigger·필수 필드 누락·잘못된 타입, 메타데이터는 단계 이름 + 고정 규칙 문구, 예: `PAYLOAD_INVALID:ANOMALY trigger is not supported`), `INPUT_TOO_LARGE`(필요한 입력 전체를 보존하면서 처리 한도에 맞출 수 없음, 예: `INPUT_TOO_LARGE:CLASSIFY_WINDOW`·`INPUT_TOO_LARGE:ANOMALY_TARGET`) — 마지막 둘은 2026-11-26 P5 K3, 자동 복구 대상 아님. 즉시 `DEAD`(retry_count 그대로): `VERSION_MISMATCH_LIMIT`(재예약 한도는 `_relay.reschedule_count`로만 센다, 2026-11-26 P5 D2).
     - 서킷 OPEN으로 HTTP를 한 번도 보내지 않았으면 실패가 아니다: retry_count 그대로 `PENDING`, `next_retry_at = :now + 30초 + 지터 0~5초`, `last_error = 'CIRCUIT_OPEN'`, 그 polling은 멈춘다. 실제 HTTP 실패 뒤 재시도가 차단된 경우는 그 실패로 1회 세고(`예: SERVER_ERROR:503:CIRCUIT_OPEN`), 대기는 백오프와 서킷 대기 중 긴 쪽이다.
- **`last_error`** (`VARCHAR(500)`): 고정 코드(`OutboxErrorCode`) + 선택적 메타데이터(HTTP 상태, SQLSTATE, 사전에 정한 계약 규칙). 원본 예외 메시지·Python message·요청/응답 본문·거래 설명·토큰은 넣지 않는다. 일반 실패: `CONNECTION_FAILURE`, `TIMEOUT`, `SERVER_ERROR`, `UNAUTHORIZED`, `USAGE_NOT_CONFIGURED`, `DB_ERROR`(40P01 포함), `LEASE_EXPIRED`, `LEASE_CAP_EXCEEDED`, `UNEXPECTED_ERROR`.
- **`payload`의 relay 메타데이터**: 업무 페이로드와 섞이지 않게 예약 키 `_relay` 아래에만 둔다(없으면 기본값, P2·P3 이벤트 호환). 잘못된 형식·범위면 `RELAY_METADATA_INVALID`로 DEAD.
  - `reschedule_count`(0~5, 없으면 0), `rescheduled_from`(이전 event_id): 버전 불일치 재예약. 새 이벤트 INSERT와 현재 이벤트 `PUBLISHED`를 한 저장 트랜잭션에서 하며, 새 이벤트의 retry_count는 0이다. `reschedule_count = 5`인 이벤트가 또 재예약을 요구하면 `DEAD`(`VERSION_MISMATCH_LIMIT`).
  - `parent_event_id`: 다음 단계 이벤트를 기록한 앞 단계 이벤트.
  - `recovery`(`root_dead_event_id`, `recovery_of`, `attempt` 1~3): DEAD 복구 계보. 재예약·다음 단계로 그대로 승계한다. 생성·완료 판단·시도 한도는 복구 스윕과 §7.1 `outbox_recoveries`가 맡는다(2026-11-27 P5 5-8). 복구 이벤트가 있다는 것만으로 복구 완료로 보지 않는다.
- **`dead_at`** (`TIMESTAMPTZ NULL`, V5): DEAD로 바뀌는 모든 SQL(실패 기록·선점 중 DEAD)이 그 트랜잭션의 앱 Clock 시각을 넣는다. V5 전 DEAD는 NULL로 남기고 소급하지 않는다. `ck_outbox_dead_at`: `dead_at IS NULL OR status = 'DEAD'`. `uq_outbox_event_user (event_id, user_id)`: 복구 행 복합 FK 대상. `idx_outbox_dead`: `(id) WHERE status = 'DEAD'`.
- **`idx_outbox_user_pending`** (V6, 2026-12-02 P6-6b 사용자 승인): `(user_id) WHERE status IN ('PENDING', 'PROCESSING')`. 사용자별 분석 대기 확인(`PendingAnalysis`: 같은 사용자의 분류·이상 판정 이벤트가 PENDING·PROCESSING인지, `next_retry_at` 무관)용. 기존 `idx_outbox_user_processing`은 PROCESSING만 담아 이 조건에 쓰이지 않는다. 근거 `docs/performance/P6-6A_INDEX_COMPARISON.md`(후보 A).
- **보관** (2026-11-27 P5 5-8 M11): `PUBLISHED`만 `published_at` 기준 30일 뒤 지운다(매일 04:45 KST, 문장당 1,000건·실행당 50배치, MATERIALIZED CTE + `FOR UPDATE SKIP LOCKED`, DELETE에서 상태·시각 재확인). `PENDING`·`PROCESSING`·`DEAD`는 지우지 않는다. 남기는 것: 복구 행의 활성 이벤트(FK NO ACTION도 막는다), `_relay.recovery`가 있으면서 그 root가 COMPLETED 행으로 확인되지 않는 이벤트(진행 중·MANUAL·EXHAUSTED·계보 손상, root 문자열은 텍스트로만 비교해 잘못된 UUID에도 문장이 실패하지 않는다), DEAD가 `parent_event_id`·`rescheduled_from`으로 가리키는 이벤트. 복구는 DEAD 자신의 payload만 쓰므로 그 위 조상은 지워도 된다. 안전 배치 반복 방지 근거(28일)는 보관 기간보다 짧다.

## 7.1 `outbox_recoveries` (DEAD 자동 복구 상태, V5, 2026-11-27 P5 5-8 M1)
| 컬럼명 | 타입 | 제약조건 | 설명 |
|---|---|---|---|
| `root_event_id` | `UUID` | `PK`, `(root_event_id, user_id)` → `outbox_events(event_id, user_id)` `ON DELETE CASCADE` | 최초 DEAD 이벤트 (root당 1행) |
| `user_id` | `BIGINT` | `NOT NULL, FK(users.id) ON DELETE CASCADE` | 사용자 |
| `root_stage` | `VARCHAR(50)` | `NOT NULL`, 세 이벤트 종류 | 최초로 실패한 단계 |
| `current_stage` | `VARCHAR(50)` | `NOT NULL`, 세 이벤트 종류 | 지금 다루는 단계(실패 단계 또는 진행 단계) |
| `current_dead_event_id` | `UUID` | `NOT NULL, UNIQUE`, 복합 FK(같은 사용자) `ON DELETE CASCADE` | 지금 복구할(마지막으로 실패한) DEAD |
| `active_event_id` | `UUID` | `NULL, UNIQUE`, 복합 FK(같은 사용자) NO ACTION | 계보에서 처리 중인 이벤트 (IN_PROGRESS만) |
| `attempt` | `SMALLINT` | `0~3` | root 기준 자동 복구 시도 수 (Retry·`retry_count`·`reschedule_count`와 별개) |
| `forecast_requests` | `SMALLINT` | `0~2` | AWAITING 확인용 후속 FORECAST 수 (root 전체 기준, attempt·재예약에서 초기화하지 않음) |
| `status` | `VARCHAR(20)` | `WAITING`·`IN_PROGRESS`·`AWAITING_FORECAST`·`COMPLETED`·`EXHAUSTED`·`MANUAL` | 복구 상태 |
| `failed_at`, `failed_at_source` | `TIMESTAMPTZ`, `VARCHAR(10)` | `NOT NULL`, `RECORDED`·`DISCOVERED` | 최초 DEAD 시각 또는 최초 발견 시각 |
| `next_attempt_at` | `TIMESTAMPTZ` | 상태별 | WAITING: 다음 시도, AWAITING: 다음 확인. 스윕 항목이 국소 오류로 롤백되면 이 값만 조건부로 10분 미룬다(attempt·확인 요청 수 불변, SPEC §3.C DEAD 자동 복구, 2026-12-01) |
| `hold_reason` | `VARCHAR(50)` | MANUAL·EXHAUSTED 필수 | 고정 사유 코드 |
| `root_recovered_at` | `TIMESTAMPTZ` | `NULL` | 최초 실패 단계의 결과가 실제로 반영된 시각 (NOT_APPLICABLE 종료는 아님) |
| `forecast_result` | `VARCHAR(20)` | COMPLETED만, `SAVED`·`NOT_APPLICABLE`·`SUPERSEDED` | 후속 FORECAST의 끝 |
| `awaiting_since`, `await_*_version` | `TIMESTAMPTZ`, `BIGINT ×3` | AWAITING만, 셋 함께, 0 이상 | AWAITING 근거 기준 |
| `completed_at`, `created_at`, `updated_at` | `TIMESTAMPTZ` | | |

- **`ck_recovery_state`**: 상태별 필수·금지 NULL(WAITING은 `next_attempt_at` 필수·활성 없음, IN_PROGRESS는 활성 필수·attempt ≥ 1, AWAITING은 근거 기준·FORECAST 단계 필수, COMPLETED는 `completed_at`·결과 필수이고 SAVED·SUPERSEDED면 `root_recovered_at` 필수, EXHAUSTED는 attempt = 3, MANUAL·EXHAUSTED는 사유 필수). NULL 컬럼은 `=`로 비교하지 않는다(AGENTS §8).
- DB가 보장하는 것: 같은 사용자의 이벤트만 연결(복합 FK), root·현재 실패·활성 이벤트의 중복 없음, 상태별 NULL 조합. 서비스가 보장하는 것: 이벤트가 실제로 DEAD인지, 계보(root·attempt·`recovery_of`·활성 이벤트·단계) 일치, attempt 진행(조건부 UPDATE).
- 잠금 순서: ⓪ outbox 행(처리 중 이벤트 또는 DEAD 행) → ① users → ② 프로필 → ④ 이 행. 이 행을 users보다 먼저 잠그는 경로는 없다(relay 저장의 결과 기록과 복구 스윕이 같은 상대 순서).
- 인덱스: `idx_recovery_due (next_attempt_at) WHERE status IN ('WAITING', 'AWAITING_FORECAST')`, `idx_recovery_open (user_id) WHERE status <> 'COMPLETED'`.
- 완료 기록은 지우지 않는다(사용자 탈퇴 연쇄 삭제만). 계보 이벤트를 정리한 뒤에도 같은 DEAD를 다시 복구하지 않는다.
- **업무 `payload`** (2026-11-26 P5 5-4 기준, 키는 추가만 한다):
  - `ClassificationRequested`(수동 등록·수정·삭제): `trigger`(`MANUAL_CREATED`·`MANUAL_UPDATED`·`MANUAL_DELETED`), `transaction_ids`, `affected[{category, date}]`(이상 판정 영향), `classification_affected[{normalized_description, date}]`(분류 영향, 변경 전·후 중 분류 적격이었던 쪽, 중복 제거, 5-4부터). 키가 없는 P2 형식은 레거시로 읽는다(SPEC §3.A). `MANUAL_DELETED`에는 항상 있다.
  - `ClassificationRequested`(CSV): `trigger = CSV_IMPORTED`, `import_id`, `inserted_count`, `coverage_expanded`, `period_start`, `period_end`, `transaction_ids`(환불로 제외된 원거래), `affected`. 새 행은 `import_id`로 찾는다.
  - `AnomalyCheckRequested`(CLASSIFY가 기록): `trigger = CLASSIFIED`, `source_trigger`, `source_event_id`, `transaction_ids`(원래 값 ∪ 분류가 바뀐 거래, 그 import의 새 행 제외), `affected`(원래 값 ∪ VARIABLE 여부가 바뀌었거나 이상 판정이 해제된 거래의 (category, date)), CSV면 `import_id`·`inserted_count`·`coverage_expanded`·`period_start`·`period_end`, `classified_ledger_version`(진단용, 다음 단계는 현재 버전을 다시 읽는다). 사용자 분류 확정의 `AnomalyCheckRequested`(`trigger = USER_OVERRIDE`)는 그대로다.
  - ANOMALY가 받는 trigger(2026-11-26 P5 5-5): `CLASSIFIED`, `USER_OVERRIDE`, `MANUAL_DELETED`(5-4 전에 기록된 레거시 삭제 이벤트, `transaction_ids`·`affected`만). 그 밖의 trigger나 형식 오류는 `PAYLOAD_INVALID`로 즉시 DEAD. CSV 새 행은 `transaction_ids`에 없으므로 `user_id + import_id`로 찾는다. `classified_ledger_version`은 진단용이며 요청·저장 비교에는 prepare 때 읽은 현재 `ledger_version`을 쓴다.
  - `ForecastRequested`(안전 배치·복구 확인, 2026-11-27 P5 5-8 M8): `trigger = SAFETY_BATCH`, 필수 `reason`(`SNAPSHOT_MISSING`·`SNAPSHOT_INVALID`·`VERSION_MISMATCH`·`AS_OF_CHANGED`·`SNAPSHOT_AGED`·`RECOVERY_CONFIRMATION`), `target_month`(YYYY-MM), `as_of_date`(대상 월 안), 진단용 `ledger_version`·`analysis_version`·`profile_version`(0 이상). 처리는 다른 trigger처럼 prepare 때의 현재 값으로 한다. 형식 오류는 `PAYLOAD_INVALID:FORECAST …`. 기존 trigger의 검증은 그대로다.
  - `ForecastRequested`(프로필): `trigger`(`PROFILE_CREATED`·`PROFILE_UPDATED`), `profile_version`(진단용). FORECAST가 받는 trigger는 이 둘과 `ANOMALY_CHECKED`·`SAFETY_BATCH`뿐이고, 그 밖·형식 오류는 `PAYLOAD_INVALID:FORECAST …` 즉시 DEAD. 처리 조건(세 데이터 버전)은 prepare 때 읽은 현재 값이며 payload 버전을 쓰지 않는다. 입력 한도를 넘으면 `INPUT_TOO_LARGE:FORECAST_REQUEST`, 금액이 안전 정수 밖이면 `FORECAST_OUT_OF_RANGE:AMOUNT`(예산 합계는 `:BUDGET_SPENT`), `analytics_version`이 20자를 넘으면 `CONTRACT_VIOLATION:ANALYTICS_VERSION_TOO_LONG`(모두 즉시 DEAD, 기존 스냅샷 보존). 프로필 없음·분석 대기·관측 30일 미만·Analytics 422는 HTTP 없이(422는 응답 뒤) Skipped, 버전 불일치·새 분석 대기·upsert 방어는 Discarded (2026-11-27 P5 5-6).
  - `ForecastRequested`(ANOMALY가 기록, 결과가 같거나 대상이 없어도): `trigger = ANOMALY_CHECKED`, `source_trigger`(파이프라인을 시작한 변경), `source_event_id`(CLASSIFIED면 원래 값, 아니면 이 ANOMALY 이벤트), CSV면 `import_id`·`coverage_expanded`·`period_start`·`period_end`, 진단용 `analyzed_ledger_version`·`analysis_version_after`·`changed_count`. 다음 처리기(5-6)는 진단용 버전이 아니라 자기 스냅샷의 현재 버전을 쓴다. 재예약·실패 때는 기록하지 않는다.
## 8. `processed_events` (컨슈머 중복 처리 방지)
| 컬럼명 | 타입 | 제약조건 | 설명 |
|---|---|---|---|
| `consumer` | `VARCHAR(50)` | `PK(복합)` | 컨슈머 이름 (예: `anomaly-alert`) |
| `event_id` | `UUID` | `PK(복합)` | 처리한 이벤트 ID |
| `processed_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT now()` | 처리 일시 |

- **MVP에서는 쓰지 않는다.** 분석 단계 이벤트는 릴레이가 직접 처리하고, 결과 저장 트랜잭션이 아웃박스 행의 `claim_token`을 확인한 뒤 `PUBLISHED`로 바꾸므로 같은 이벤트의 결과가 두 번 반영되지 않는다(SPEC §3.0). 이상 지출 알림도 별도 컨슈머 없이 판정 저장 트랜잭션에서 만든다.
- 나중에 이벤트를 메시지 브로커로 보내 별도 컨슈머가 받게 되면 이 테이블을 쓴다. 그때 규칙: 컨슈머는 트랜잭션의 0단계(잠금 순서)로 `INSERT INTO processed_events (consumer, event_id) VALUES (...) ON CONFLICT DO NOTHING`을 실행하고, **삽입된 행이 0건이면 이미 처리한 이벤트이므로 바로 종료**한다.
- PK 충돌을 예외로 잡는 방식은 쓰지 않는다. PostgreSQL은 오류가 난 트랜잭션을 abort 상태로 만들어 이후 문장을 실행할 수 없기 때문이다.
## 9. `alerts` (이상 지출 및 예산 초과 알림)
| 컬럼명 | 타입 | 제약조건 | 설명 |
|---|---|---|---|
| `id` | `BIGINT` | `PK, IDENTITY` | 알림 ID |
| `user_id` | `BIGINT` | `NOT NULL, FK(users.id)` | 사용자 ID |
| `transaction_id` | `BIGINT` | `NULL, FK(transactions.id) ON DELETE CASCADE` | 관련 거래 |
| `alert_type` | `VARCHAR(30)` | `NOT NULL, CHECK IN ('ANOMALY_DETECTED','DAILY_BUDGET_EXCEEDED')` | 알림 종류 |
| `alert_date` | `DATE` | `NOT NULL` | 알림 기준일 (KST) |
| `message` | `VARCHAR(255)` | `NOT NULL` | 알림 메시지 |
| `payload` | `JSONB` | `NULL` | 화면 표시용 부가 정보 (이상 지출: 금액·점수, 예산 초과: 당일 변동비 합계·일일 예산) |
| `is_read` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 읽음 여부 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT now()` | 생성 일시 |

- **제약조건 (중복 알림 방지):**
  - `uq_alert_anomaly_tx`: `UNIQUE (transaction_id) WHERE alert_type = 'ANOMALY_DETECTED'` — 거래 하나에 이상 지출 알림 1건
  - `uq_alert_budget_daily`: `UNIQUE (user_id, alert_date) WHERE alert_type = 'DAILY_BUDGET_EXCEEDED'` — 예산 초과 알림은 하루 1건
- **인덱스:** `idx_alerts_user_created`: `(user_id, created_at DESC, id DESC)` — 알림 목록 커서 조회. `idx_alerts_unread`: `(user_id, created_at DESC, id DESC) WHERE is_read = FALSE` — 안 읽은 알림 조회. BOOLEAN을 인덱스 컬럼에 넣는 대신 부분 인덱스로 처리한다.
- 알림은 결과 저장 트랜잭션에서 직접 만들고, 위 UK가 같은 알림의 중복 생성을 막는다(재시도·선점 만료로 같은 판정이 두 번 저장되려 해도 한 건만 남는다).
## 10. 테이블 관계 요약
```
users 1 ─ 1 financial_profiles
users 1 ─ N import_batches 1 ─ N transactions
users 1 ─ N transactions 1 ─ N alerts
transactions 1 ─ 0..1 transactions (refund_of_id: 원거래 ← 취소 행)
users 1 ─ N idempotency_keys
users 1 ─ N monthly_pattern_snapshots
outbox_events ─(event_id)→ processed_events   (FK 없음, 논리적 관계)
```
- (PX, V8~V11 구현) `users 1 ─ N account_tokens`(CASCADE), `users 0..1 ─ N admin_audit_logs·notices·maintenance_windows`(작성자·행위자, SET NULL), `service_mode`(단일 행).
## 11. 문서 간 합의 사항
- 급여 정보는 `users`가 아니라 `financial_profiles`에 저장한다. 저장 컬럼은 `pay_cycle`, `pay_amount`, `payday`, `pay_anchor_date`이며, **환산 월급(`monthly_income`)은 저장하지 않는 계산값**이다. (SPEC §3.D)
- 알림 테이블 이름은 `alerts`다. (SPEC §3.C, §3.F, §5)
- 거래 일자 컬럼은 `transacted_on`이다. 수입 거래에도 쓰이기 때문이다. (SPEC §2.4)
- 스냅샷은 대상 월마다 1건 upsert, 12개월 보관한다. (SPEC §4)
- `balance_as_of`는 런웨이 시뮬레이션 시작일이자 분석 기준일이다. **`balance_as_of` 이전(당일 포함)의 거래는 `current_balance`에 이미 반영된 것으로 보고**, 시뮬레이션은 그다음 날부터 차감·가산한다. (SPEC §3.0, §3.D)
- 이 문서는 **DB 테이블, 컬럼, 제약조건, 인덱스, 쿼리 패턴**의 기준이다. 다른 문서의 요약과 다르면 이 문서를 따르고, 정책 자체가 충돌하면 AGENTS.md §0의 절차를 따른다.
## 12. PX 예정 스키마 V7~V13 (2026-12-09 X0 명세 반영, **V7~V9 작성·TEST DB 적용(DONE), V10 작성·TEST DB 적용(X8 DONE), V11 작성·TEST DB 적용(X9 DONE), V12 작성·TEST DB 적용(X11 DONE), V13 작성·TEST DB 적용(X12 DONE)**) (2026-12-14 X12: 이전 머리말 "V12~V13 SQL 미작성"을 고쳤다)
> 이 절은 PX 구현 때 만들 마이그레이션의 **명세**다. 실제 SQL 파일은 아직 없고 어떤 DB에도 적용하지 않았다. V1~V6은 수정하지 않는다. 모두 추가형 변경이며, 실패하면 다음 버전에서 고친다(forward fix, Flyway 커뮤니티판 undo 없음). → (2026-12-29 P8-F 정리: V7~V13은 모두 작성돼 TEST DB와 수동 검증 DB에 적용됐다. "SQL 파일은 아직 없다"는 2026-12-09 명세 작성 때의 기록이다. 개발 DB의 적용 여부는 이번에 확인하지 않았다.)
> **적용 순서:** 각 버전마다 테스트 DB(`FlywayMigrationTest`) → 수동 DB(`pg_dump -Fc` 백업 후 `-PmanualMigrationApproval=soloproject_manual:<버전>`) → 개발 DB(백업 후 별도 승인). **세 DB 적용은 각각 따로 승인한다**(일괄 승인으로 보지 않는다). DB 대상 보호(`DatabaseGuardMode`)·미승인 마이그레이션 차단·`TestDatabaseGuard`·파괴적 작업 보호는 그대로 둔다(AGENTS §9.4).
> **코드와 같은 빌드:** 각 마이그레이션은 그 컬럼·값을 처리하는 코드와 같은 커밋에 넣는다. 마이그레이션이 적용된 DB에서는 그 빌드 이상만 기동한다. 특히 V12는 X11 코드, V13은 X12 코드와 함께 나간다(SPEC §10.10).
> CHECK는 AGENTS §8 규칙대로 NULL에 안전하게 쓰고, 새 CHECK마다 NULL로 잘못된 행을 넣는 통합 테스트를 둔다.
### 12.1 V7 — `users` 인증 상태 (X1)
| 컬럼 | 타입 | 제약조건 | 설명 |
|---|---|---|---|
| `token_version` | `BIGINT` | `NOT NULL DEFAULT 0, CHECK (token_version >= 0)` | JWT `ver` 클레임과 비교한다. 비밀번호 변경·재설정, 모든 기기 로그아웃, 실제 역할 변경 때만 1 증가(SPEC §10.1). 분석 버전이 아니다 |
| `email_verified_at` | `TIMESTAMPTZ` | `NULL` | 이메일 인증 완료 시각. NULL = 미인증 |
- 기존 행: `token_version = 0`, `email_verified_at = NULL`(일괄 인증 없음, R14). `ADD COLUMN ... DEFAULT 0`은 PostgreSQL 16에서 테이블을 다시 쓰지 않는다.
- 로그인 조회(`findByEmailIgnoringCase`)는 이 두 컬럼을 같은 SELECT로 읽는다.
### 12.2 V8 — `account_tokens` (X2)
| 컬럼 | 타입 | 제약조건 | 설명 |
|---|---|---|---|
| `id` | `BIGINT` | `PK, IDENTITY` | |
| `user_id` | `BIGINT` | `NOT NULL, FK(users.id) ON DELETE CASCADE` | |
| `purpose` | `VARCHAR(30)` | `NOT NULL, CHECK IN ('EMAIL_VERIFICATION','PASSWORD_RESET')` | 토큰 목적 |
| `token_hash` | `CHAR(64)` | `NOT NULL, UNIQUE, CHECK (token_hash ~ '^[0-9a-f]{64}$')` | 원문 토큰의 SHA-256(소문자 16진). 원문은 저장하지 않는다 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL` | 발급 시각(앱 Clock) |
| `expires_at` | `TIMESTAMPTZ` | `NOT NULL, CHECK (expires_at > created_at)` | 인증 24시간, 재설정 15분 |
| `used_at` | `TIMESTAMPTZ` | `NULL` | 소비 시각 |
| `revoked_at` | `TIMESTAMPTZ` | `NULL` | 폐기 시각(재발급·비밀번호 변경 등) |
- `ck_account_tokens_single_end`: `CHECK (num_nonnulls(used_at, revoked_at) <= 1)` (NULL에 안전).
- `uq_account_tokens_active`: `UNIQUE (user_id, purpose) WHERE used_at IS NULL AND revoked_at IS NULL` — 사용자·목적당 미소비 토큰 1개. 만료는 시각이라 인덱스로 처리하지 않고 소비 시 조건부 UPDATE로 판정한다.
- `idx_account_tokens_user_purpose_created`: `(user_id, purpose, created_at DESC)` — 요청 제한의 DB 기준 건수(SPEC §10.3).
- 발급·소비 쿼리 패턴은 SPEC §10.2. 만료·소비·폐기 후 7일 지난 행은 기존 유지보수 정리 작업에 추가해 지운다(기본 꺼짐 정책 유지, AGENTS §9.4).
- 발송 결과 컬럼은 두지 않는다(SPEC §10.2, 2026-12-09 Q1 확정. 검토했던 대안 `mail_sent_at`·`mail_failed_at`).
### 12.3 V9 — `admin_audit_logs` (X7)
| 컬럼 | 타입 | 제약조건 | 설명 |
|---|---|---|---|
| `id` | `BIGINT` | `PK, IDENTITY` | |
| `actor_user_id` | `BIGINT` | `NULL, FK(users.id) ON DELETE SET NULL` | 행위자. 보호된 명령(최초 지정·비상 해제)은 NULL |
| `action` | `VARCHAR(40)` | `NOT NULL, CHECK IN (...)` | 아래 목록 |
| `target_type` | `VARCHAR(30)` | `NOT NULL, CHECK IN ('USER','NOTICE','MAINTENANCE_WINDOW','SERVICE_MODE')` | |
| `target_id` | `BIGINT` | `NULL` | 대상 id. FK를 두지 않는다(대상이 지워져도 기록 유지) |
| `detail` | `JSONB` | `NULL` | 바뀐 역할·상태 등 요약. 금액·비밀번호·토큰·이메일 원문·거래 설명 금지 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL` | 앱 Clock |
- `action` 값(V9에서 PX 전체 목록을 한 번에 정의해 V10·V11에서 CHECK를 다시 쓰지 않는다): `BOOTSTRAP_PROMOTE`, `ROLE_GRANT`, `ROLE_REVOKE`, `NOTICE_CREATE`, `NOTICE_UPDATE`, `NOTICE_DELETE`, `NOTICE_PUBLISH`, `NOTICE_UNPUBLISH`, `MAINTENANCE_WINDOW_CREATE`, `MAINTENANCE_WINDOW_UPDATE`, `MAINTENANCE_WINDOW_CANCEL`, `SERVICE_MODE_ON`, `SERVICE_MODE_OFF`, `SERVICE_MODE_EMERGENCY_OFF`.
- `idx_admin_audit_logs_created`: `(created_at DESC, id DESC)` — 관리자 감사 조회 커서.
- `users.role`은 V1 그대로다. 역할 변경은 이 테이블 INSERT와 같은 트랜잭션이다.
- (X7 2026-12-11 DONE) `V9__admin_audit_logs.sql`: 위 표 그대로이며 CHECK 이름은 `ck_admin_audit_logs_action`·`ck_admin_audit_logs_target_type`, FK는 `admin_audit_logs_actor_user_id_fkey`(ON DELETE SET NULL)다. `soloproject_test`에만 적용(Flyway 체크섬 -2098650743), V1~V8 체크섬 불변(V8 -1580981439). 개발·수동 DB 적용은 별도 승인이다.
### 12.4 V10 — `notices` (X8)
| 컬럼 | 타입 | 제약조건 | 설명 |
|---|---|---|---|
| `id` | `BIGINT` | `PK, IDENTITY` | |
| `title` | `VARCHAR(100)` | `NOT NULL, CHECK (char_length(title) BETWEEN 1 AND 100)` | 일반 텍스트 |
| `body` | `TEXT` | `NOT NULL, CHECK (char_length(body) BETWEEN 1 AND 5000)` | 일반 텍스트 |
| `status` | `VARCHAR(20)` | `NOT NULL, CHECK IN ('DRAFT','PUBLISHED')` | |
| `pinned` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 상단 고정 |
| `publish_starts_at` | `TIMESTAMPTZ` | `NULL` | 노출 시작(포함) |
| `publish_ends_at` | `TIMESTAMPTZ` | `NULL` | 노출 종료(제외) |
| `published_at` | `TIMESTAMPTZ` | `NULL` | 가장 최근 게시 동작 시각 |
| `sort_at` | `TIMESTAMPTZ` | `NULL` | 목록 정렬 키(SPEC §10.6) |
| `created_by`·`updated_by` | `BIGINT` | `NULL, FK(users.id) ON DELETE SET NULL` | |
| `created_at`·`updated_at` | `TIMESTAMPTZ` | `NOT NULL` | |
| `deleted_at` | `TIMESTAMPTZ` | `NULL` | 소프트 삭제 |
| `version` | `BIGINT` | `NOT NULL DEFAULT 0` | `@Version`·`ETag` |
- `ck_notices_period`: `CHECK (publish_starts_at IS NULL OR publish_ends_at IS NULL OR publish_ends_at > publish_starts_at)`.
- `ck_notices_published`: `CHECK (status <> 'PUBLISHED' OR (published_at IS NOT NULL AND sort_at IS NOT NULL))` (`status`는 NOT NULL).
- `idx_notices_visible`: `(pinned, sort_at DESC, id DESC) WHERE status = 'PUBLISHED' AND deleted_at IS NULL` — 공개 목록·고정 배열, 고정 개수 셈(`pinned = TRUE`)에도 쓴다.
- 고정 최대 5개(SPEC §10.6 Q5)는 여러 행에 걸친 조건이라 CHECK 제약으로 보장할 수 없다. `AdvisoryLockKeys.NOTICE_PIN` 잠금 안의 애플리케이션 검사로 보장한다.
- (X8 2026-12-11 DONE·로컬 커밋) `V10__notices.sql`: 위 표 그대로이며 길이·상태 CHECK 이름은 `ck_notices_title_length`·`ck_notices_body_length`·`ck_notices_status`, FK는 `notices_created_by_fkey`·`notices_updated_by_fkey`(ON DELETE SET NULL)다. 파일은 `CREATE TABLE`·`CREATE INDEX` 두 문장뿐이고 기존 테이블·데이터를 바꾸지 않는다. `soloproject_test`에만 적용(Flyway 체크섬 1807263998), V1~V9 체크섬 불변(V8 -1580981439, V9 -2098650743). 개발·수동 DB 적용은 별도 승인. 제목은 `VARCHAR(100)`이 101자를 먼저 거부(SQLSTATE 22001)하고 빈 문자열은 CHECK가 거부한다. 공백만인 값은 DB가 허용하고 API가 거부한다.
### 12.5 V11 — `maintenance_windows`, `service_mode` (X9)
`maintenance_windows` (점검 안내, 차단과 무관)
| 컬럼 | 타입 | 제약조건 | 설명 |
|---|---|---|---|
| `id` | `BIGINT` | `PK, IDENTITY` | |
| `title` | `VARCHAR(100)` | `NOT NULL, CHECK (char_length(title) BETWEEN 1 AND 100)` | |
| `body` | `TEXT` | `NOT NULL, CHECK (char_length(body) BETWEEN 1 AND 2000)` | 일반 텍스트 |
| `scheduled_start_at`·`scheduled_end_at` | `TIMESTAMPTZ` | `NOT NULL, CHECK (scheduled_end_at > scheduled_start_at)` | 예정 시각 |
| `status` | `VARCHAR(20)` | `NOT NULL, CHECK IN ('SCHEDULED','CANCELLED')` | |
| `created_by`·`updated_by` | `BIGINT` | `NULL, FK(users.id) ON DELETE SET NULL` | |
| `created_at`·`updated_at` | `TIMESTAMPTZ` | `NOT NULL` | |
| `version` | `BIGINT` | `NOT NULL DEFAULT 0` | `If-Match` |
- `idx_maintenance_windows_upcoming`: `(scheduled_end_at, id) WHERE status = 'SCHEDULED'` — 공개 조회(진행 중·예정).
- 본문 길이 2,000자는 2026-12-09 Q6 확정이다. API 검증도 같은 코드 포인트 기준이다(SPEC §10.7). 최대 길이 경계·초과 거부 테스트를 둔다.

`service_mode` (실제 차단, 단일 행)
| 컬럼 | 타입 | 제약조건 | 설명 |
|---|---|---|---|
| `id` | `SMALLINT` | `PK, CHECK (id = 1)` | 행은 하나 |
| `enabled` | `BOOLEAN` | `NOT NULL` | 점검 모드 |
| `message` | `VARCHAR(500)` | `NULL` | 점검 안내 문구 |
| `expected_end_at` | `TIMESTAMPTZ` | `NULL` | `Retry-After` 계산 기준 |
| `updated_by` | `BIGINT` | `NULL, FK(users.id) ON DELETE SET NULL` | |
| `updated_at` | `TIMESTAMPTZ` | `NOT NULL` | |
| `version` | `BIGINT` | `NOT NULL DEFAULT 0` | `If-Match` |
- V11은 행 하나(`id = 1, enabled = false`)를 INSERT한다. 따라서 적용 직후 점검 모드는 꺼져 있다. 행을 지우는 경로는 만들지 않는다.
- `UNKNOWN`은 저장 값이 아니라 조회 실패 시의 판정 상태다(SPEC §10.7).
- (X9 2026-12-13) `V11__maintenance.sql` 작성, `soloproject_test`에만 적용(체크섬 871991750, 개발·수동 DB 미적용). 문장은 새 테이블 2개·인덱스 1개·기본 행 INSERT 1개이고 기존 테이블·데이터를 바꾸지 않는다(V1~V10 불변). 제약 이름: `ck_maintenance_windows_title_length`·`ck_maintenance_windows_body_length`·`ck_maintenance_windows_period`·`ck_maintenance_windows_status`·`ck_service_mode_single_row`. `maintenance_windows.id`는 `GENERATED ALWAYS AS IDENTITY`. `service_mode.message`의 1~500 코드 포인트·공백만 거부는 API 검증이고 DB는 `VARCHAR(500)` 길이만 막는다. NULL·잘못된 값 거부는 `SchemaConstraintTest`의 `MaintenanceWindows`·`ServiceModeTable`이 확인한다.
### 12.6 V12 — `financial_profiles` 소득 유형 1차 (X11: `WEEKLY`·`DAILY`·`NONE`)
- (2026-12-14 X11 DONE·로컬 커밋: `V12__income_types.sql`) 컬럼 추가 1문장 + 제약 추가 1문장 + 제약 교체 4문장(DROP·ADD 두 쌍)만 있다. 데이터 UPDATE·백필·인덱스 변경 없음. `soloproject_test`에만 적용(체크섬 1732097778), V1~V11 불변.
- `work_days SMALLINT NULL`, `ck_fp_work_days`: `CHECK (work_days BETWEEN 1 AND 127)` (월 = 1, 화 = 2, 수 = 4, 목 = 8, 금 = 16, 토 = 32, 일 = 64).
- `ck_fp_pay_cycle`을 지우고 다시 만든다: `CHECK (pay_cycle IN ('MONTHLY','BIWEEKLY','WEEKLY','DAILY','NONE'))`. `VARCHAR(10)`은 그대로(`IRREGULAR` 9자).
- `ck_fp_pay_cycle_fields`를 지우고 다시 만든다(NULL에 안전하게, `pay_cycle`은 NOT NULL):
  ```sql
  CHECK (
       (pay_cycle = 'MONTHLY'  AND payday IS NOT NULL AND pay_anchor_date IS NULL     AND work_days IS NULL)
    OR (pay_cycle IN ('BIWEEKLY','WEEKLY') AND payday IS NULL AND pay_anchor_date IS NOT NULL AND work_days IS NULL)
    OR (pay_cycle = 'DAILY'    AND payday IS NULL     AND pay_anchor_date IS NULL     AND work_days IS NOT NULL)
    OR (pay_cycle = 'NONE'     AND payday IS NULL     AND pay_anchor_date IS NULL     AND work_days IS NULL AND pay_amount = 0))
  ```
  (명세용 식이며 마이그레이션 파일이 아니다. `pay_amount`는 NOT NULL이라 `= 0` 비교가 NULL이 되지 않는다.)
- 기존 행: 모두 `MONTHLY`·`BIWEEKLY`이고 `work_days`는 NULL이라 새 CHECK를 만족한다. 데이터 이동·자동 변환이 없다(`MONTHLY` 0원 행 유지, S1). CHECK를 다시 만드는 동안 짧은 배타 잠금이 걸린다(소규모라 허용).
### 12.7 V13 — `financial_profiles` 소득 유형 2차 (X12: `IRREGULAR`)
- `expected_monthly_income BIGINT NULL`, `ck_fp_expected_monthly_income`: `CHECK (expected_monthly_income BETWEEN 0 AND 999999999999)`. NULL = 미입력, 0 = 예상 소득 0원 명시(SPEC §10.9).
- `ck_fp_pay_cycle`: `IN (..., 'IRREGULAR')` 추가.
- `ck_fp_pay_cycle_fields`: V12 식에 `OR (pay_cycle = 'IRREGULAR' AND payday IS NULL AND pay_anchor_date IS NULL AND work_days IS NULL AND pay_amount = 0)`을 더한다.
- `ck_fp_expected_only_irregular`: `CHECK (pay_cycle = 'IRREGULAR' OR expected_monthly_income IS NULL)`.
- 기존 행: `expected_monthly_income = NULL`이라 모두 만족한다.
- (2026-12-14 X12 DONE·로컬 커밋: `V13__irregular_income.sql`) 컬럼 추가 1문장(NULL 허용, DEFAULT 없음) + 제약 추가 2문장(`ck_fp_expected_monthly_income`·`ck_fp_expected_only_irregular`) + 제약 교체 4문장(`ck_fp_pay_cycle`·`ck_fp_pay_cycle_fields` DROP·ADD 두 쌍), 모두 7문장이다. 데이터 UPDATE·백필·인덱스 변경 없음. `soloproject_test`에만 적용(체크섬 -1070917741), 개발·수동 DB 미적용, V1~V12 불변(V8 -1580981439, V9 -2098650743, V10 1807263998, V11 871991750, V12 1732097778). `ck_fp_expected_monthly_income`은 NULL을 통과시키는데 NULL = 미입력이 의도한 값이라 COALESCE를 쓰지 않는다(AGENTS §8, NULL 행 거부·허용은 `SchemaConstraintTest$FinancialProfiles` V13 3건). 알림 payload의 `budget_basis`는 JSONB 키라 마이그레이션이 필요 없다.
## 13. PY 예정 스키마 V14~V16 (2026-12-16 Y0 최종 명세, **미작성·미적용**) → **2026-12-16 V14~V16 작성·적용 완료**
> V1~V13은 바꾸지 않는다. 각 V는 해당 기능 코드와 같은 커밋으로 나간다(SPEC §10.10). 적용은 `soloproject_test`만이고 개발·수동 DB 적용은 별도 승인이다(AGENTS §9.4). 새 Flyway clean·TRUNCATE·DROP 경로는 없다(8 그대로). 설계 `docs/design/PY_ACCOUNT_PROFILE_WITHDRAWAL_DESIGN.md`(v3) §9. → (2026-12-29 P8-F 정리: V14(닉네임)·V15(프로필 사진)·V16(탈퇴 감사)은 2026-12-16 TEST DB, 2026-12-17 수동 검증 DB에 적용됐다. 현재 마이그레이션은 V1~V16이다.)
### 13.1 V14 — `users` 닉네임·프로필 버전 (Y1)
> **Y1 상태 (2026-12-16):** `V14__users_nickname.sql` 작성(ALTER TABLE 4문장, 아래 정의 그대로), `soloproject_test`에만 적용(Flyway 체크섬 1933445726). V1~V13 파일 SHA-256·체크섬 불변, 개발·수동 DB 미적용, V15·V16 미작성. 13자 이상은 CHECK보다 먼저 컬럼 타입 `VARCHAR(12)`가 거부한다(SQLSTATE 22001). 닉네임 인덱스 없음(중복 허용). Y1 DONE(2026-12-16 로컬 커밋 `feat: PY Y1 닉네임 및 내 정보 수정 API 구현 (DONE)`, 해시는 `git log`).
- `nickname VARCHAR(12) NULL`, `profile_version BIGINT NOT NULL DEFAULT 0`.
- `ck_users_nickname_format`: `CHECK (nickname IS NULL OR (char_length(nickname) BETWEEN 2 AND 12 AND nickname !~ '[[:space:]]'))`. 허용 문자·예약어·NFC·앞뒤 공백 제거는 애플리케이션 검증이다. 빈 문자열은 길이 조건으로 거부되며 앱은 빈 값을 `NULL`로 저장한다.
- `ck_users_profile_version`: `CHECK (profile_version >= 0)`.
- 기존 행: `nickname = NULL`, `profile_version = 0`(상수 DEFAULT라 테이블을 다시 쓰지 않는다). 유일 인덱스 없음(중복 허용).
### 13.2 V15 — `users` 프로필 사진 (Y2)
> **Y2 상태 (Y2 DONE(2026-12-16 로컬 커밋 `feat: PY Y2 프로필 사진 등록·변경·삭제 및 고아 파일 정리 (DONE)`, 해시는 `git log`)):** `V15__users_profile_image.sql` 작성(ALTER TABLE 4문장, 아래 정의 그대로), `soloproject_test`에만 적용(Flyway 체크섬 -760844741). V1~V14 파일 SHA-256·체크섬 불변, 개발·수동 DB 미적용, V16 미작성. 41자 이상 키는 CHECK보다 먼저 컬럼 타입 `VARCHAR(40)`이 거부한다(SQLSTATE 22001). 사진 인덱스 없음(고아 정리의 재확인은 키 1건 `EXISTS`).
- `profile_image_key VARCHAR(40) NULL`(서버 생성 `소문자 UUID.jpg`), `profile_image_updated_at TIMESTAMPTZ NULL`.
- `ck_users_profile_image_key`: `CHECK (profile_image_key IS NULL OR profile_image_key ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.jpg$')`.
- `ck_users_profile_image_pair`: `CHECK (num_nonnulls(profile_image_key, profile_image_updated_at) IN (0, 2))`(NULL 안전, AGENTS §8).
- 파일 자체는 DB 밖(로컬 폴더). DB가 참조하지 않는 서버 형식 파일은 고아다.
### 13.3 V16 — 회원 탈퇴 감사 action (Y3)
> **Y3 상태 (2026-12-16, Y3 DONE(2026-12-16 로컬 커밋 `feat: PY Y3 회원 탈퇴 및 탈퇴 경쟁 검증 (DONE)`, 해시는 `git log`)):** `V16__admin_audit_logs_account_withdrawal.sql` 작성(DROP → ADD 2문장, 기존 14개 + `ACCOUNT_WITHDRAWAL`), `soloproject_test`에만 적용(Flyway 체크섬 -1580764056). V1~V15 파일 SHA-256·체크섬 불변, 개발·수동 DB 미적용. 구현 전 TEST DB `pg_constraint` 재확인: `users(id)` 참조 FK 15개, 삭제 정책이 아래 표와 같음(테스트 `WithdrawalForeignKeyY3IntegrationTest#theAllowlist…`가 허용 목록 = 실제 FK를 매번 대조).
- `admin_audit_logs`의 `ck_admin_audit_logs_action`을 같은 이름으로 DROP → ADD하며 기존 목록에 `ACCOUNT_WITHDRAWAL`을 더한다. 기존 행 불변, `target_type`은 기존 `USER`를 쓴다. §12.3의 "V9에서 PX 전체 목록을 한 번에 정의" 서술은 PX 범위의 설명이며 이 교체는 PY의 의도된 변경이다.
- 탈퇴 감사 행: `actor_user_id = NULL`, `target_type = 'USER'`, `target_id` = 삭제된 사용자 id(FK 없음, IDENTITY라 재사용 안 됨), `detail` = `source`·`role`·`userCreatedAt`·서버 생성 `requestId`만.
- 탈퇴 시 테이블 처리(스키마 변경 없음):

| 테이블 | 참조 | 탈퇴 시 |
|---|---|---|
| `financial_profiles`, `import_batches`, `idempotency_keys`, `transactions`, `monthly_pattern_snapshots`, `outbox_events`, `outbox_recoveries`, `alerts`, `account_tokens` | `user_id` `ON DELETE CASCADE` | 삭제 (`transactions.refund_of_id`·`fk_recovery_active` NO ACTION은 같은 문장의 문장 끝 검사로 통과) |
| `admin_audit_logs` | `actor_user_id` SET NULL, `target_id` FK 없음 | 보존 + `ACCOUNT_WITHDRAWAL` 1건 |
| `notices`, `maintenance_windows`, `service_mode` | 작성자 FK SET NULL | 보존 |
| `processed_events` | 사용자 참조 없음 | 변경 없음 |
- Y3 구현 전 `pg_constraint`로 실제 FK 정의를 TEST DB에서 다시 확인하고, `users(id)`를 참조하는 FK 목록을 23503 처리 허용 목록과 맞춘다(SPEC §11.4).
### 13.4 P7-B
- P7-B 초안의 거래 부분 인덱스 후보는 V16 뒤 번호로 미룬다(측정 근거가 있을 때만, 별도 승인).
