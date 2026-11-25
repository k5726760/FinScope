# SCHEMA.md — 데이터베이스 테이블 및 인덱스 설계 (PostgreSQL)

> 현재 기준: v4.6 (2026-11-24). 과거 변경 이력은 원본 참조.
## 0. 공통 규칙
- PK: `BIGINT GENERATED ALWAYS AS IDENTITY`
- 일시: `TIMESTAMPTZ` (저장은 UTC, 화면과 계산은 KST로 변환). 날짜만 필요한 값은 `DATE`.
- 금액: 원 단위 `BIGINT`. 소수가 생기는 계산 결과만 `NUMERIC`.
- 상태값: `VARCHAR` + `CHECK` 제약 (PostgreSQL `ENUM` 타입은 값 추가·삭제가 번거로워서 쓰지 않음).
- 사용자 데이터 FK는 `ON DELETE CASCADE` (회원 탈퇴 시 함께 삭제).
- 마이그레이션은 Flyway로 관리한다 (`V1__init.sql`부터).
- `WHERE`가 붙은 UNIQUE(부분 유니크)는 테이블 제약이 아니라 `CREATE UNIQUE INDEX ... WHERE ...`로 만든다. PostgreSQL 테이블 제약 문법은 `WHERE`를 지원하지 않는다.
- **잠금 순서**: ⓪ 작업 선점·멱등성 확인(`idempotency_keys` INSERT, 아웃박스 행·`import_batches` 행의 `claim_token` 확인) → ① `users` → ② `financial_profiles` → ③ `transactions` → ④ 그 밖의 테이블. 트랜잭션별 순서는 SPEC §3.0 표가 기준이다. 순서를 거꾸로 하면 교착 상태가 생긴다. ⓪에서 이미 처리됐거나 선점을 잃었으면 ①로 가기 전에 롤백한다.
## 1. `users` (회원 및 인증)
| 컬럼명 | 타입 | 제약조건 | 설명 |
|---|---|---|---|
| `id` | `BIGINT` | `PK, IDENTITY` | 사용자 ID |
| `email` | `VARCHAR(100)` | `NOT NULL` | 로그인 이메일 |
| `password_hash` | `VARCHAR(255)` | `NOT NULL` | BCrypt 해시 |
| `role` | `VARCHAR(20)` | `NOT NULL, CHECK IN ('ROLE_USER','ROLE_ADMIN')` | 권한 |
| `ledger_version` | `BIGINT` | `NOT NULL DEFAULT 0` | 원장 버전. 거래 등록·수정·삭제·제외, 분류 변경 시 1 증가 (SPEC §3.0 증가 규칙표) |
| `analysis_version` | `BIGINT` | `NOT NULL DEFAULT 0` | 이상 판정 결과 버전. 판정 결과가 실제로 바뀔 때 1 증가. 원장 버전과 분리해 재분석 연쇄를 막는다 (SPEC §3.0) |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT now()` | 가입 일시 |

- **인덱스:** `uq_users_email_lower`: `UNIQUE (lower(email))` — 대소문자만 다른 이메일 중복 가입 방지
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
              FROM transactions WHERE user_id = :user_id AND source = 'MANUAL' AND deleted_at IS NULL) x
  )
  SELECT COALESCE(sum(upper(r) - lower(r)), 0) AS observed_days
    FROM coverage, unnest(coverage.m * datemultirange(daterange(:basis_start, :basis_end, '[]'))) AS r;
  ```
  `range_agg`와 `datemultirange`는 PostgreSQL 14 이상 기능이다.
- **수집 기간이 넓어졌는지** (CSV 적재 시 원장 버전을 올릴지 판단, SPEC §3.0): 위 `coverage.m`을 새 import를 넣기 **전에** 계산해 두고, `NOT (coverage.m @> daterange(:period_start, :period_end, '[]'))`이면 넓어진 것이다. 기존 수집 기간에 다 들어가는 전부 중복 파일은 `false`가 된다(PostgreSQL 16에서 확인).
- 같은 묶음에 같은 사용자의 이벤트가 여러 건 선점되면 릴레이는 `id` 순서대로 하나씩 처리한다.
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
| `anomaly_score` | `NUMERIC(8, 3)` | `NULL` | Z-Score 등 점수 |
| `anomaly_reason` | `VARCHAR(30)` | `NULL, CHECK IN ('Z_SCORE','INSUFFICIENT_SAMPLES','ZERO_VARIANCE','BASELINE_TOO_LARGE')` | 판정 사유 (SPEC §3.C). `Z_SCORE`만 이상 지출이고 나머지는 판정 불가 사유 |
| `anomaly_checked_at` | `TIMESTAMPTZ` | `NULL` | 이상 탐지 완료 일시 (NULL이면 미처리) |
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
| `variable_daily_average` | `NUMERIC(15, 2)` | `NOT NULL` | 변동 지출 일평균 |
| `predicted_monthly_expense` | `BIGINT` | `NOT NULL` | 예상 월 지출 (원, 올림) |
| `fixed_schedule` | `JSONB` | `NOT NULL DEFAULT '[]'` | `[{name, amount, billing_day}]` — 폴백 시에도 일자별 런웨이 계산에 필요 |
| `anomaly_total` | `BIGINT` | `NOT NULL DEFAULT 0` | 제외한 이상 지출 합계 |
| `basis_months` | `SMALLINT` | `NOT NULL` | 기준 개월 수 |
| `observed_days` | `INT` | `NOT NULL` | 관측 일수 |
| `low_confidence` | `BOOLEAN` | `NOT NULL DEFAULT FALSE` | 데이터 부족 경고 |
| `analytics_version` | `VARCHAR(20)` | `NOT NULL` | 분석 로직 버전 |
| `generated_at` | `TIMESTAMPTZ` | `NOT NULL DEFAULT now()` | 산출 일시 (35일 유효성 판단 기준) |

- **제약조건:** `uq_snapshot_user_month`: `UNIQUE (user_id, target_month)` — 대상 월마다 1건, 갱신은 `ON CONFLICT (user_id, target_month) DO UPDATE SET ... WHERE (EXCLUDED.ledger_version, EXCLUDED.analysis_version, EXCLUDED.profile_version) >= (monthly_pattern_snapshots.ledger_version, monthly_pattern_snapshots.analysis_version, monthly_pattern_snapshots.profile_version)`. 이 조건은 2차 안전장치이고, 1차는 저장 직전 "요청 때 버전 = 지금 버전" 확인이다(SPEC §3.0, AGENTS §2)
- **제약조건:** `ck_snapshot_as_of_month`: `CHECK (date_trunc('month', as_of_date)::date = target_month)` — 대상 월과 기준일이 어긋나지 않게 한다
- **인덱스:** `idx_snapshot_user_generated`: `(user_id, generated_at DESC)` — 폴백 시 스냅샷 조회
- 폴백 선택 순서는 SPEC §1.4를 따른다: 대상 월이 같은 스냅샷 → 없으면 직전 대상 월 스냅샷. 둘 다 생성 후 35일 이내여야 한다.
- 대상 월마다 1건씩 남으므로 별도 이력 테이블 없이 월별 이력이 쌓인다. 12개월보다 오래된 행은 정리 배치로 삭제한다.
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
- **처리는 세 트랜잭션으로 나눈다:**
  1. **선점** (짧은 트랜잭션, 바로 커밋)
     ```sql
     UPDATE outbox_events
        SET status = 'PROCESSING', claim_token = :token, locked_until = now() + interval '120 seconds'
      WHERE id IN (SELECT id FROM outbox_events
                    WHERE ((status = 'PENDING' AND next_retry_at <= now())
                        OR (status = 'PROCESSING' AND locked_until < now()))
                      AND NOT EXISTS (SELECT 1 FROM outbox_events p          -- 같은 사용자의 처리 중 이벤트가 있으면 건너뜀
                                       WHERE p.user_id = outbox_events.user_id
                                         AND p.status = 'PROCESSING' AND p.locked_until >= now())
                    ORDER BY id
                    LIMIT 10
                    FOR UPDATE SKIP LOCKED)
     RETURNING id, event_id, event_type, payload;
     ```
     만료된 `PROCESSING`(릴레이가 죽은 경우)도 같은 쿼리로 다시 가져간다. 같은 사용자의 이벤트는 `id` 순서로 하나씩 처리되도록 처리 중인 사용자를 건너뛴다. 두 릴레이가 동시에 선점하면 드물게 겹칠 수 있으며, 그때 정확성은 버전 확인(SPEC §3.0)이 보장한다.
     - 인덱스: `idx_outbox_user_processing`: `(user_id) WHERE status = 'PROCESSING'`
  2. **외부 호출** (트랜잭션 없음): 선점한 이벤트를 순서대로 Analytics에 보낸다.
     - **선점 만료 산정식**: `만료 시간 > 묶음 크기 × 이벤트당 최악 처리 시간 + 여유`.
       이벤트당 최악 처리 시간 ≈ (connect 1초 + read 3초) × 2회(재시도 1회) + 백오프 약 1초 ≈ 9초. 묶음 10건이면 약 90초이므로 만료를 120초로 둔다.
     - v4의 "100건, 60초"는 이 식을 만족하지 못했다. 100건을 순서대로 처리하면 최악의 경우 15분이 걸려, 처리 중인 이벤트의 선점이 만료되고 다른 릴레이가 같은 이벤트를 가져간다.
     - 묶음 크기나 타임아웃을 바꾸면 이 식으로 만료 시간을 다시 계산한다.
  3. **결과 저장** (짧은 트랜잭션)
     - 성공: 결과 반영 + `UPDATE ... SET status = 'PUBLISHED', published_at = now(), claim_token = NULL, locked_until = NULL WHERE id = :id AND claim_token = :token`
     - 실패: `UPDATE ... SET retry_count = retry_count + 1, status = CASE WHEN retry_count + 1 >= 5 THEN 'DEAD' ELSE 'PENDING' END, next_retry_at = now() + 백오프, last_error = :error, claim_token = NULL, locked_until = NULL WHERE id = :id AND claim_token = :token`
     - **0건이면 선점을 잃은 것**(만료 후 다른 릴레이가 가져감)이므로 결과 반영까지 전부 롤백한다. 같은 이벤트의 결과가 두 번 저장되지 않는다.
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
## 11. 문서 간 합의 사항
- 급여 정보는 `users`가 아니라 `financial_profiles`에 저장한다. 저장 컬럼은 `pay_cycle`, `pay_amount`, `payday`, `pay_anchor_date`이며, **환산 월급(`monthly_income`)은 저장하지 않는 계산값**이다. (SPEC §3.D)
- 알림 테이블 이름은 `alerts`다. (SPEC §3.C, §3.F, §5)
- 거래 일자 컬럼은 `transacted_on`이다. 수입 거래에도 쓰이기 때문이다. (SPEC §2.4)
- 스냅샷은 대상 월마다 1건 upsert, 12개월 보관한다. (SPEC §4)
- `balance_as_of`는 런웨이 시뮬레이션 시작일이자 분석 기준일이다. **`balance_as_of` 이전(당일 포함)의 거래는 `current_balance`에 이미 반영된 것으로 보고**, 시뮬레이션은 그다음 날부터 차감·가산한다. (SPEC §3.0, §3.D)
- 이 문서는 **DB 테이블, 컬럼, 제약조건, 인덱스, 쿼리 패턴**의 기준이다. 다른 문서의 요약과 다르면 이 문서를 따르고, 정책 자체가 충돌하면 AGENTS.md §0의 절차를 따른다.
