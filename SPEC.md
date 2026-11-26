# SPEC.md — 소비 패턴 분석 기반 자산 런웨이 및 가용 예산 시뮬레이터

> 현재 기준: v4.7 (2026-11-24). 과거 변경 이력은 원본 참조.
## 1. 시스템 아키텍처 & 역할 분리
### 1.1 구성
- **Core Backend (Java / Spring Boot, PostgreSQL)**
  인증/인가, 원장(`transactions`) 적재 및 정합성(멱등성·트랜잭션·동시성), 런웨이·소진 시점 계산, 급여 인상 시뮬레이션, 이벤트 발행(아웃박스), 예산 초과·이상 지출 알림.
- **Analytics Engine (Python / FastAPI)**
  소비 유형 분류(고정비/변동비), 월 지출 예측, 이상 지출 탐지. **Stateless**로 동작하며 DB에 직접 쓰지 않고, 결과는 Core가 받아서 저장한다.
### 1.2 분리 근거
- 분석 로직(분류 규칙, 예측 모델, 이상치 기준)은 원장 로직보다 자주 바뀐다. 분석 서버를 따로 두면 Core를 재배포하지 않고 분석 로직만 교체할 수 있다.
- 분석 서버에 장애가 나도 원장 적재와 핵심 조회는 계속 동작해야 한다. 이 장애 격리를 실제로 구현하고 테스트하는 것이 이 프로젝트의 검증 목표 중 하나다.
- 이 근거가 의미 없어질 만큼 일정이 부족하면 Analytics 모듈을 Core 내부 패키지로 먼저 구현하고, 인터페이스(`AnalyticsClient`)만 유지한 채 나중에 분리한다.
### 1.3 통신 및 장애 대응
- 프로토콜: HTTP/JSON (내부망), 요청마다 `X-Request-Id`를 전파한다.
- 타임아웃: connect 1초, read 3초.
- 서킷브레이커 (Resilience4j): 최근 20건 중 실패율 50% 이상이면 OPEN, 30초 후 HALF_OPEN.
- 재시도: 조회성 호출만 1회 재시도(지수 백오프). 서킷이 OPEN이면 재시도하지 않는다.
### 1.4 폴백 단계 (예측값이 필요한 조회 API)
| 순서 | 소스 | 조건 | 응답 표기 |
|---|---|---|---|
| 1 | Analytics 실시간 결과 | 정상 응답 | `source = ANALYTICS` |
| 2 | `monthly_pattern_snapshots` | ① 대상 월이 같은 스냅샷, 없으면 ② 직전 대상 월 스냅샷. 둘 다 생성 후 35일 이내 | `source = SNAPSHOT`, `degraded = true`, ②이면 `snapshot_month` 표시 |
| 3 | Core 자체 계산: 기준 기간 단순 평균 | 관측 일수 30일 이상 (§3.B와 같은 기준) | `source = SIMPLE_AVERAGE`, `degraded = true`, `low_confidence = true` |
| 4 | 실패 | 1~3이 모두 불가 (관측 일수 30일 미만이면 이 단계가 아니라 `422`) | `503 ANALYTICS_UNAVAILABLE` |

- **폴백 대상은 장애뿐이다.** 타임아웃, 연결 실패, `5xx`, 서킷 OPEN만 폴백하고 서킷브레이커 실패로 센다.
- **Analytics의 `4xx`는 장애가 아니다.** 폴백하지 않고 서킷브레이커 실패로 세지 않는다(Resilience4j `ignoreExceptions`). 코드별 처리:
  | Analytics 응답 | 뜻 | Core가 클라이언트에 주는 응답 |
  |---|---|---|
  | `422 INSUFFICIENT_TRANSACTION_DATA` | 업무 규칙상 데이터 부족 | 같은 코드 `422 INSUFFICIENT_TRANSACTION_DATA` |
  | `400 INVALID_REQUEST` | Core가 계약과 다른 요청을 보냄 (Core 버그) | `500 INTERNAL_ERROR`, 오류 로그 기록 (API.md §7.1) |
  | `401` (내부 토큰 오류) | 설정 오류 | `500 INTERNAL_ERROR`, 오류 로그 기록 |
  - 사용자는 정상적으로 요청했는데 Core가 Analytics에 잘못된 데이터를 보낸 것이므로 사용자 오류(`400`)가 아니라 서버 오류다.
- **데이터 충분성은 Core가 먼저 판정한다.** 관측 일수는 Core가 수집 기간으로 계산하므로(§3.B), 30일 미만이면 Analytics를 호출하지 않고 바로 `422`를 반환한다. 폴백 3단계(단순 평균)에도 같은 기준을 적용한다. 데이터가 부족한 사용자에게 `503`이나 폴백 결과가 나가지 않는다.
- 적재 시 분류 호출이 실패하면 거래는 `expense_type = UNCLASSIFIED`로 저장하고 아웃박스 이벤트로 재분류를 예약한다. **분석 서버 장애가 원장 저장을 막지 않는다.**
- 3단계 단순 평균에서는 고정/변동 구분 없이 전체 지출을 일평균으로 다루며, 고정비 결제일 스케줄 없이 런웨이를 계산한다(§3.D의 일자별 차감이 일평균 차감으로 단순화된다).
## 2. 데이터 수집 및 전처리 (`TransactionIngestionAdapter`)
### 2.1 입력 소스
- `TransactionIngestionAdapter` 인터페이스 아래에 소스별 구현체를 둔다.
  - `KaggleSampleCsvAdapter`: `personal_transactions.csv`(DATASET.md의 D1) 전용 (`Date`, `Description`, `Amount`, `Transaction Type`, `Category`, `Account Name`). 금액은 USD로 보고 환율을 적용한다.
  - `DomesticCardCsvAdapter`: 국내 카드사 이용내역 CSV 1종 이상 (컬럼 매핑과 카테고리 매핑 테이블 포함)
    - **MVP 구현 형식 (2026-11-25 승인, D2)**: 실제 카드사의 공식 규격이 아니라 **이 프로젝트가 정의한 가상의 테스트용 표준 형식** `SOLO-CARD-V1`이다. 실제 카드사 형식은 구현체를 추가해 지원한다.
      - 헤더(순서·이름 고정): `이용일자,카드명,가맹점명,이용금액,업종,취소여부`
      - 인코딩: UTF-8, UTF-8 BOM, CP949. 판별 순서: BOM이 있으면 UTF-8 → 엄격한 UTF-8 디코딩 성공 시 UTF-8 → 엄격한 CP949 디코딩 성공 시 CP949 → 모두 실패하면 `400 INVALID_FILE_FORMAT`.
      - `이용일자`: `yyyy-MM-dd` 또는 `yyyy.MM.dd`. `카드명` → `account_name`, `가맹점명` → `description`, 금액은 원화 정수(천 단위 쉼표 허용, 앞에 `-` 허용, 0 불가).
      - `업종` → 표준 카테고리는 버전 관리하는 명시적 매핑표(`DomesticCategoryMapping` v1)로만 변환한다. 매핑표에 없는 업종은 추정하지 않고 행 실패(`UNKNOWN_CATEGORY`).
      - `취소여부`(`Y`/`N`, 대소문자 무시)와 금액 부호: `N` + 양수 → 일반 결제, `Y` + 음수 또는 양수 → 취소 행(금액은 절댓값), `N` + 음수 → 행 실패(`CANCEL_FLAG_CONFLICT`), 그 밖의 값 → 행 실패(`INVALID_CANCEL_FLAG`). 카드 이용내역이므로 모든 행은 `EXPENSE`다.
- DATASET.md의 D2·D3·D4는 서비스에 적재하지 않는다. Python 오프라인 분석에서만 사용한다(D2는 합성 데이터, D3는 통화 미확인·개인정보 포함, D4는 D1 중복).
- 단건 수동 등록 API (`POST /me/transactions`). 수동 등록한 거래일은 그날 하루가 수집된 것으로 본다(§3.B 관측 일수). 수동 등록 거래만 수정·삭제할 수 있다(§2.7).
- 모든 어댑터는 공통 내부 모델 `RawTransaction`으로 변환하고, 이후 정규화·검증·적재 로직은 공통으로 사용한다.
### 2.2 매핑 및 필터링 규칙
1. `Transaction Type == "debit"` → `EXPENSE`, `"credit"` → `INCOME`.
2. `Category == "Credit Card Payment"`는 카드 대금 이체로 보고 `is_excluded = true`로 저장한다. 원장에는 남기되 소비·수입 집계에서는 제외한다(이중 집계 방지).
3. 외화 데이터는 업로드 시 지정한 환율을 곱해 원화로 정규화한다. 데모·테스트 기본값은 학습용 고정 환율과 같은 `1345`(1 USD = 1,345 KRW, DATASET.md §4)다. 환율은 `import_batches.exchange_rate`에 기록해 재현할 수 있게 하고, 원금액과 통화는 `original_amount`, `original_currency`에 보존한다.
4. 금액은 항상 양수로 저장하고 방향은 `tx_type`(`EXPENSE`/`INCOME`), 일반 거래와 취소 행은 `entry_kind`(`NORMAL`/`REFUND`)로 구분한다.
5. **카드 취소/환불** (`DomesticCardCsvAdapter`, MVP는 **전액 취소만** 지원):
   - **저장 형태**: 취소 행(음수 금액 또는 취소 표시)은 `tx_type = EXPENSE`, `entry_kind = REFUND`, 금액은 양수, `is_excluded = true`, `expense_type = NULL`로 저장한다. `INCOME`으로 저장하지 않는다(수입이 부풀려지기 때문).
   - **매칭 후보**: 같은 사용자, **`source = CSV`**, 같은 `account_name`, 같은 `normalized_description`, **같은 금액**, `entry_kind = NORMAL`, `tx_type = EXPENSE`, 집계 제외되지 않은 거래, 아직 다른 취소 행과 연결되지 않은 거래, 거래일이 취소일 이전 90일 이내.
     - 기간은 `[취소일 − 90일, 취소일]`로 **취소일 당일을 포함**한다(2026-11-25 승인). 같은 금액은 원화 거래면 `amount_krw`, 외화 거래면 원통화·원금액이 같은 것이다.
     - 실패 사유 판정 순서(2026-11-25 승인): ① 같은 금액 후보가 기간 안에 있으나 모두 이미 취소와 연결됨 → `ALREADY_REFUNDED`, ② 같은 금액 후보는 없고 같은 계좌·가맹점의 다른 금액 일반 지출(CSV)이 기간 안에 있음 → `AMOUNT_MISMATCH`, ③ 그 밖 → `ORIGINAL_NOT_FOUND`.
     - 매칭된 원거래는 `is_anomaly = false`로만 바꾸고 `anomaly_score`·`anomaly_reason`·`anomaly_checked_at`은 이력으로 유지한다. 수동 소프트 삭제(§2.7)와 같은 처리다. 집계 제외 여부는 `is_excluded`·`exclusion_reason`으로 판단한다.
   - 수동 등록 거래를 후보에서 빼는 이유: 수동 거래는 수정·삭제될 수 있어서(§2.7), 환불 연결의 원거래가 바뀌거나 사라지면 안 된다. 카드 취소는 카드 내역(CSV)의 결제에만 연결된다.
   - **후보가 여러 건**이면 거래일이 가장 최근인 것, 같으면 `id`가 가장 작은 것을 고른다.
   - **매칭 성공**: 취소 행 `refund_of_id = 원거래 id`, `exclusion_reason = REFUND_MATCHED`. 원거래는 `is_excluded = true`, `exclusion_reason = REFUND_MATCHED`, `is_anomaly = false`로 바꾸고 `expense_type`은 유지한다(집계에서만 빠진다).
   - **매칭 실패**: 취소 행만 `exclusion_reason = REFUND_UNMATCHED`로 저장하고 import 결과에 사유와 함께 경고로 표시한다. 사유: `ORIGINAL_NOT_FOUND`, `AMOUNT_MISMATCH`(부분 환불, MVP 미지원), `ALREADY_REFUNDED`(같은 원거래에 이미 취소가 연결됨).
   - **원거래 하나에 취소 행 하나만** 연결된다(SCHEMA `uq_tx_refund_of`).
   - **원거래가 나중에 올라온 경우**: import 적재 트랜잭션의 마지막 단계에서 그 사용자의 `REFUND_UNMATCHED` 취소 행을 다시 매칭한다.
   - **후속 갱신**: 매칭은 CSV 적재 트랜잭션 안에서 일어나므로, 적재가 기록하는 `ClassificationRequested`의 페이로드에 환불로 제외된 원거래의 영향 범위를 함께 넣는다. 파이프라인이 이상 판정과 예측까지 다시 계산한다(§3.0). 이미 보낸 이상 지출 알림은 지우지 않고 이력으로 남긴다.
6. 카드대금 이체(규칙 2)는 `exclusion_reason = CARD_PAYMENT`로 기록한다. D1에서 Checking 출금 71건과 카드 입금 72건이 모두 이 규칙으로 제외된다.
7. 카드 지출은 **카드 사용일**에 지출로 집계한다. 실제 현금은 카드대금 결제일에 빠져나가므로, 런웨이의 일별 잔액은 근사치다(§3.D 한계 참조).
8. **미래 날짜 행** (2026-11-25 승인): CSV 거래일은 **업로드 접수 시점**(`import_batches.created_at`, 앱 `Clock`)의 KST 날짜 이하만 허용한다. 더 뒤의 날짜는 그 행만 실패(`FUTURE_DATE`)로 처리하고 수집 기간(`period_start`·`period_end`) 계산에서도 뺀다. 수동 등록(오늘 KST 이하)과 같은 기준이며, 워커 실행 시각이 아니라 접수 시각을 쓰므로 재시도해도 판정이 같다. 실패 행은 실패율(§2.5)에 포함된다.
### 2.3 금액 타입 규칙
- 저장: 원 단위 정수 `BIGINT` (`amount_krw`).
- 중간 계산: `BigDecimal`. `double`/`float`는 사용하지 않는다.
- 최종 반올림 규칙:
  | 대상 | 규칙 | 이유 |
  |---|---|---|
  | 환율 변환 | `HALF_UP` | 일반적인 환산 관행 |
  | 예상 지출 | `UP` (올림) | 지출을 적게 잡지 않도록 보수적으로 |
  | 가용 예산, 하루 사용 가능액 | `DOWN` (버림) | 쓸 수 있는 돈을 많게 잡지 않도록 보수적으로 |
- **안전 정수 범위**: 입력 금액의 상한(약 1조 원, API.md §1.2)만으로는 합계·누적값이 JavaScript 안전 정수(`2^53 − 1`, 약 9,007조 원)를 넘지 않는다고 보장할 수 없다(1조 원 거래 9,008건의 합).
  - Core는 응답에 담는 모든 계산값(월 합계, 예측 지출, 시뮬레이션 잔액과 `monthlyBalances`, 순현금흐름)이 `±(2^53 − 1)` 안인지 확인한다. 런웨이 시뮬레이션은 잔액이 이 범위를 벗어나는 날 계산을 멈춘다.
  - 벗어나면 `422 AMOUNT_OUT_OF_RANGE`로 응답한다. 계산 자체는 `long`·`BigDecimal`이라 넘치지 않지만, 화면에 정확한 값을 줄 수 없기 때문이다.
### 2.4 중복 차단 (2단계)

**(1) 파일·요청 단위 멱등성**
- 업로드와 수동 등록 요청에는 `Idempotency-Key` 헤더가 필수다.
- `idempotency_keys(user_id, idem_key, request_hash, response_status, response_body, expires_at)`에 저장하며 보관 기간은 24시간이다.
- **만료 정책** (2026-11-24 확정):
  - 유효기간은 24시간이다. `created_at`은 키를 선점한 시각(앱 `Clock`, 마이크로초), `expires_at = created_at + 24시간`.
  - `expires_at ≤ 현재 시각`(앱 `Clock`)이면 만료다. 정확히 24시간이 된 시각부터 만료다.
  - 만료된 키는 **정리 배치 실행 여부와 관계없이 신규 키**로 취급한다. 아래 1단계의 키 기록을 PostgreSQL 원자적 UPSERT(`INSERT ... ON CONFLICT (user_id, idem_key) DO UPDATE ... WHERE idempotency_keys.expires_at <= :now`)로 하여, 만료 행만 새 요청의 `request_hash`·`created_at`·`expires_at`으로 바꾸고 이전 응답을 지운다. 새 응답은 같은 트랜잭션 끝에서 기록한다.
  - 만료되지 않은 키는 기존 규칙(같은 요청은 저장된 응답, 다른 요청은 `409`)을 그대로 따른다.
  - 같은 만료 키로 여러 요청이 동시에 오면 첫 UPSERT가 행을 잠그고, 나머지는 그 트랜잭션이 끝난 뒤 조건을 다시 평가해 0건이 된다(저장된 응답 반환). 신규 거래는 한 건만 저장된다.
  - 신규 요청 처리가 실패하면 만료 키의 교체도 함께 롤백되어 이전 행이 그대로 남는다.
  - **정리 배치**: `expires_at ≤ 현재 시각`인 행을 묶음 단위로 지운다(`FOR UPDATE SKIP LOCKED`). 재사용 중이라 잠긴 행은 건너뛰고, 커밋 전인 신규 키는 보이지 않으므로 지우지 않는다. 정리 중인 행과 같은 키로 요청이 오면 정리 트랜잭션이 끝날 때까지 기다린 뒤 신규 키로 처리된다. 자동 실행 주기는 아직 정하지 않았다(P5 후속 검토 항목, PLAN 기록).
- **키 기록과 비즈니스 데이터 저장을 한 트랜잭션으로 묶는다.** 트랜잭션 순서:
  1. 첫 문장으로 키를 `INSERT ... ON CONFLICT DO NOTHING`. 같은 키로 동시에 들어온 다른 요청은 PostgreSQL이 앞 트랜잭션이 끝날 때까지 기다리게 한다(PostgreSQL 16에서 확인).
  2. 삽입 성공 → 비즈니스 데이터 저장(업로드는 `import_batches` 접수, 수동 등록은 거래 저장) → 응답을 키 행에 기록 → 커밋.
  3. 삽입 0건 → 롤백 후 기존 키 조회. 같은 요청이면 저장된 응답(같은 상태 코드)을 반환하고, 다른 요청이면 `409 IDEMPOTENCY_KEY_REUSED`.
- 둘이 함께 커밋되거나 함께 롤백되므로 "키만 남고 데이터가 없는" 상태나 "데이터만 저장되고 키가 없는" 상태가 없다. 그래서 처리 중 상태(`IN_PROGRESS`)와 `409 REQUEST_IN_PROGRESS`는 두지 않는다.
- 오류 응답은 저장하지 않는다(트랜잭션이 롤백되므로 같은 키로 재시도할 수 있다).
- 업로드의 비즈니스 처리는 **접수까지**다. 실제 적재는 비동기 워커가 하므로(§2.5) 업로드 키에 저장되는 응답은 `202 Accepted + import_id`다.
- 파일 업로드는 `file_sha256`도 함께 저장한다. key가 달라도 같은 사용자가 이미 `COMPLETED`된 같은 파일을 다시 올리면 기존 `import_id`를 `duplicate_of`로 반환하고 새로 접수하지 않는다.

**(2) 행 단위 중복 판정**
- `row_fingerprint = SHA-256(user_id, transacted_on, tx_type, entry_kind, normalized_description, amount_key, account_name, occurrence_index)`
- `amount_key`:
  - 외화 거래: `original_currency + ":" + original_amount`(소수 둘째 자리 고정 문자열, 예: `USD:11.11`)
  - 원화 거래: `"KRW:" + amount_krw`
  - 이유: 같은 달러 거래라도 업로드할 때 환율을 다르게 넣으면 `amount_krw`가 달라진다. 기간이 겹치는 두 파일은 파일 해시로 막을 수 없으므로, 환율의 영향을 받지 않는 원금액으로 판정한다.
- `tx_type`과 `entry_kind`를 포함하는 이유: 같은 날 같은 카드·가맹점·금액으로 결제와 취소가 함께 있으면 두 행의 키가 같아져 취소 행이 누락된다. 취소 행도 `tx_type = EXPENSE`이므로 둘을 구분하는 것은 `entry_kind`다.
- `account_name`이 NULL이면 빈 문자열로 치환한다.
- **수동 등록 거래**(`source = MANUAL`)는 파일이 없어 `occurrence_index`를 정할 수 없으므로 `row_fingerprint = SHA-256(user_id, "MANUAL", idem_key, created_at)`를 쓴다 (2026-11-24 변경).
  - `created_at`은 HTTP 요청 시각이 아니라 이 요청이 **선점한 멱등성 키의 생성 시각**이다. UTC, 마이크로초 6자리 고정 문자열(예: `2026-11-24T06:31:00.123456Z`)로 정규화한다.
  - 유효기간 안의 재전송은 같은 키 행(같은 `created_at`)과 저장된 응답을 쓰므로 거래가 새로 생기지 않는다. 만료된 키를 재사용할 때만 새 `created_at`이 부여되어 이전 거래와 fingerprint가 달라진다. 변경 전 식 `SHA-256(user_id, "MANUAL", idem_key)`로는 만료 키 재사용 시 `UNIQUE (user_id, row_fingerprint)`에 걸려 신규 거래를 저장할 수 없었다.
  - 변경 전 식으로 저장된 기존 거래의 fingerprint는 일괄 변경하지 않는다. 입력 문자열이 달라 새 식과 충돌하지 않는다. CSV 거래의 식은 바뀌지 않는다.
  - 같은 날 같은 커피를 두 번 수동 등록해도 요청마다 키가 달라 둘 다 저장된다. 같은 요청의 재전송은 멱등성 키(§2.4 (1))가 막는다.
  - 수동 등록 거래와 CSV 거래는 서로 중복 판정하지 않는다. 같은 거래를 수동으로 넣고 나중에 CSV로도 올리면 두 건이 된다. 업로드 결과에 "같은 날짜·금액·가맹점의 수동 등록 거래가 있음" 경고(`POSSIBLE_MANUAL_DUPLICATE`)를 보여준다.
  - 수동 등록은 카드 내역에 없는 **현금 거래 입력용**으로 안내하고, 수동 등록 화면은 저장 전에 같은 조건의 기존 거래를 보여준다.
  - 이미 생긴 중복은 사용자가 **수동 등록 쪽을 삭제**해 정리한다(§2.7). CSV 거래는 삭제할 수 없으므로 항상 CSV 쪽이 남는다.
- `occurrence_index` (CSV 전용): 같은 파일 안에서 앞의 일곱 값이 모두 같은 행이 몇 번째로 나왔는지(0부터 시작).
  - D1에는 이런 행이 한 건도 없어서(occurrence_index가 항상 0) 이 규칙은 직접 만든 테스트 데이터로만 검증한다.
  - **한계** (2026-11-25 기록): `occurrence_index`는 파일 안에서 같은 키가 나온 순서다. 같은 날 같은 결제가 2건인데 겹치는 다른 파일에는 그날 1건만 들어 있으면(기간이 그날 중간에 잘림), 두 번째 파일의 1건은 index 0으로 이미 저장된 행과 같다고 보고 건너뛴다. 실제로는 다른 결제일 수 있지만 구분할 수 없다. 반대로 같은 파일 안의 행 순서만 바뀐 경우는 키가 같은 행끼리만 순번을 매기므로 결과가 같다.
  - 같은 날 같은 가게에서 같은 금액으로 두 번 결제한 경우 `occurrence_index`가 0과 1로 달라서 **둘 다 저장된다.**
  - 기간이 겹치는 파일(9~10월 파일 다음에 10~11월 파일)을 올려도 겹치는 날의 행은 같은 fingerprint가 되어 중복 저장되지 않는다.
- 제약: `UNIQUE (user_id, row_fingerprint)`, 적재는 `INSERT ... ON CONFLICT DO NOTHING`.
- 한계: 카드사가 내보내는 행 순서가 파일마다 다르면 판정이 틀릴 수 있다. 이 경우 출처의 승인번호 등 고유 ID가 있으면 그것을 fingerprint로 우선 사용한다.
### 2.5 적재 처리 흐름

**① 접수** (`POST /imports`, 요청 스레드)
1. 크기(10MB 이하), 확장자, 헤더를 검증한다.
2. 파일을 서버 저장소(`storage/imports/{uuid}.csv`, 경로는 설정값)에 쓰고 SHA-256을 계산한다. **DB 트랜잭션 밖**에서 한다.
3. 한 트랜잭션에서: 멱등성 키 INSERT(§2.4) → 같은 파일의 `COMPLETED` import 확인 → `import_batches` INSERT(`PENDING`, `file_path`) → 키 행에 `202` 응답 기록 → 커밋.
   - `uq_import_in_progress` 위반이면 롤백하고 `409 IMPORT_IN_PROGRESS`.
4. `202 Accepted + import_id`를 반환한다.
- 3단계 전에 서버가 죽으면 DB에는 아무것도 없고 파일만 남는다. 어떤 `import_batches`도 가리키지 않는 파일은 하루 뒤 정리 배치가 지운다.

**② 선점** (워커, 짧은 트랜잭션)
- `PENDING`이거나 선점이 만료된 `PROCESSING` import를 하나 골라 `PROCESSING`, `claim_token`, `locked_until = now() + 10분`, `attempt_count + 1`로 바꾸고 바로 커밋한다(SCHEMA §3의 선점 쿼리).
- `attempt_count`가 3을 넘으면 처리하지 않고 `FAILED`(`MAX_ATTEMPTS_EXCEEDED`)로 바꾼다.

**③ 적재** (워커, **단일 트랜잭션**)
1. **트랜잭션을 열기 전에** `file_path`의 파일을 읽어 파싱·정규화하고 실패 행을 센다. 실패율이 50%를 넘으면 적재하지 않고, 짧은 트랜잭션에서 `FAILED`, `failed_rows`, `error_message`를 기록한다(`claim_token` 확인). 잠금을 잡기 전에 파싱해 두면 잠금 시간이 짧아진다.
2. 트랜잭션을 열고 **잠금 순서(§3.0)에 따라** ⓪ `import_batches` 행을 `FOR UPDATE`로 읽어 `claim_token`이 내 것인지 확인한다. 아니면 바로 롤백한다(선점을 잃음, 버전 변화 없음). ① 그다음 `users` 행을 `FOR UPDATE`로 잠근다. 버전은 아직 올리지 않는다.
3. 행을 `INSERT ... ON CONFLICT DO NOTHING`으로 저장한다. **1,000행은 JDBC batch 크기이며 커밋 단위가 아니다.**
4. 취소 행 매칭과 `REFUND_UNMATCHED` 재매칭을 한다(§2.2).
5. 새 거래·환불 매칭·수집 기간 확대 중 하나라도 있으면 `users.ledger_version`을 1 올린다. 전부 중복이고 수집 기간도 그대로면 올리지 않는다(§3.0).
6. `inserted_count`, `skipped_duplicate_count`, `failed_rows`, `period_start`, `period_end`를 기록하고 `COMPLETED`로 바꾼다(`WHERE id = :id AND claim_token = :token`).
7. 5에서 버전을 올렸으면 같은 트랜잭션에서 아웃박스에 `ClassificationRequested` 이벤트를 기록한다. 그리고 커밋한다.

**④ 장애 복구**
| 장애 시점 | 결과 | 복구 |
|---|---|---|
| 접수 트랜잭션 커밋 전 | DB 변경 없음, 파일만 남음 | 클라이언트가 같은 키로 재시도하면 새로 접수, 남은 파일은 정리 배치가 삭제 |
| 접수 커밋 후, 응답 전 | 접수 완료 | 같은 키로 재시도하면 저장된 `202` 응답 반환 |
| 적재 트랜잭션 도중 (서버 재시작 포함) | PostgreSQL이 전체 롤백, import는 `PROCESSING`으로 남음 | 10분 후 선점 만료 → 워커가 다시 선점해 파일을 처음부터 적재 |
| 선점 만료 후 두 워커가 동시에 적재 | 행은 fingerprint로 중복 차단 | 늦게 끝난 워커는 `claim_token` 확인에서 0건 → 롤백 |
| 3회 연속 실패 | — | `FAILED (MAX_ATTEMPTS_EXCEEDED)` |

**⑤ 세부 규칙** (2026-11-25 승인, P3)
- **행 번호**: `failedRows[].row`, `warnings[].row`는 **헤더를 뺀 CSV 레코드 순번(1부터)**이다. 빈 줄은 레코드가 아니므로 세지 않고, 따옴표 안의 줄바꿈은 한 레코드로 센다. 텍스트 편집기의 줄 번호와 다를 수 있다.
- **행 실패 사유**: `MISSING_FIELD`, `COLUMN_COUNT_MISMATCH`, `INVALID_DATE`, `FUTURE_DATE`, `INVALID_AMOUNT`, `AMOUNT_OUT_OF_RANGE`(1원 미만·999,999,999,999원 초과·환산 결과가 범위 밖), `UNKNOWN_TRANSACTION_TYPE`, `UNKNOWN_CATEGORY`, `INVALID_CANCEL_FLAG`, `CANCEL_FLAG_CONFLICT`, `DESCRIPTION_TOO_LONG`(정규화 전·후 200자 초과), `ACCOUNT_NAME_TOO_LONG`(50자 초과). 한 행에는 첫 번째 사유 하나만 기록한다. `failed_rows`는 앞의 100건만 저장하고, 전체 수는 `failed_count`다.
- **실패율 경계**: 실패율 = 실패 행 ÷ 전체 데이터 행. **50%를 넘을 때만**(`실패 × 2 > 전체`) 전체를 적재하지 않는다. 정확히 50%면 정상 행을 적재하고 `COMPLETED`.
- **빈 파일**: 헤더만 있고 데이터 레코드가 0건이면 `FAILED`, `error_message = NO_DATA_ROWS`. 헤더가 없거나 다르면 접수 단계에서 `400 INVALID_FILE_FORMAT`.
- **환율**: `KAGGLE_SAMPLE`은 요청의 `exchangeRate`를 그대로 쓰고 서버가 기본값을 넣지 않는다(학습·데모·테스트 값은 1,345, DATASET §4). `DOMESTIC_CARD`는 원화 파일이므로 `exchangeRate`를 보내면 `400 INVALID_REQUEST`.
- **시도 횟수 경계**: 선점할 때 `attempt_count`가 1 오른다. 1·2·3번째 선점은 적재하고, 4번째 선점(`attempt_count = 4`)에서 적재하지 않고 `FAILED`(`MAX_ATTEMPTS_EXCEEDED`)로 바꾼다.
- **적재 중 예외**: 트랜잭션은 전부 롤백되고 import는 `PROCESSING`으로 남는다. 선점 만료 후 다시 선점된다(강제 종료와 같은 경로).
- **건수**: `inserted_count`는 이 import의 `import_id`로 저장된 행 수를 같은 트랜잭션에서 세어 정한다(JDBC batch의 반환값 `SUCCESS_NO_INFO`에 의존하지 않는다). `skipped_duplicate_count = 정상 행 − inserted_count`.
- **경고**: `import_batches.warnings`에 전부 저장하고 전체 건수를 함께 기록한다(SCHEMA §3). 다른 import의 적재에서 재매칭에 성공한 취소 행의 `REFUND_UNMATCHED` 경고는 그 매칭과 같은 트랜잭션에서 원래 import의 경고에서 지운다.
- **업로드 파일 정리**: 접수가 실패했거나(검증 실패, 트랜잭션 롤백), 새 import를 만들지 않은 요청(멱등성 재전송, 같은 완료 파일)의 저장 파일은 응답 전에 바로 지운다. 남은 파일은 정리 배치가 지운다: 어떤 import도 가리키지 않고 1일이 지난 파일, `COMPLETED`·`FAILED` 후 7일이 지난 파일. `PENDING`·`PROCESSING` import의 파일은 지우지 않는다. 자동 실행 주기는 P5에서 정한다.
- 선점 시간(10분)은 최대 파일(10MB, 약 5만 행)의 적재 시간보다 충분히 길어야 한다. 성능 측정(§7)에서 실제 시간을 확인하고 조정한다.
- 업로드 파일은 `COMPLETED`/`FAILED` 후 7일 뒤 삭제한다.
- `GET /imports/{import_id}`로 진행 상태를 조회한다.
### 2.6 동시 업로드 제어
- 사용자당 동시에 처리 중인 import는 1건만 허용한다.
- PostgreSQL 부분 유니크 인덱스: `UNIQUE (user_id) WHERE status IN ('PENDING', 'PROCESSING')`
- 위반 시 `409 IMPORT_IN_PROGRESS`를 반환한다.
### 2.7 거래 정정 범위 (수동 등록 거래만)
- **CSV 거래**(`source = CSV`): 수정·삭제할 수 없다. 원본은 카드사·은행이 준 파일이며, 앱은 그대로 보존한다. 요청하면 `409 TRANSACTION_NOT_EDITABLE`.
  - **MVP는 CSV 거래의 정정·교체를 지원하지 않는다.** 원본 파일을 고쳐 다시 올려도 정정되지 않는다. fingerprint에 날짜·금액·가맹점이 들어가므로, 50,000원을 30,000원으로 고친 행은 **새 거래로 저장**되고 기존 50,000원 행도 남아 80,000원으로 집계된다. 고치지 않은 다른 행만 중복으로 걸러진다.
  - 그래서 업로드 화면과 README에 "이미 올린 파일의 내용을 고쳐 다시 올리지 마세요"라고 안내한다.
  - 확장할 때는 import 단위로 이전 거래를 대체하는 "파일 교체" 기능(이전 import의 거래를 일괄 제외하고 새 파일로 다시 적재)을 설계해야 한다. 이번 범위가 아니다.
- **수동 등록 거래**(`source = MANUAL`): 사용자가 직접 입력한 데이터라 오타를 고칠 수 있어야 한다.
  - **수정**: 거래일, 설명, 금액, 수입/지출, 카테고리, 계좌명. `If-Match`(거래 `version`) 필수, 불일치면 `409 CONCURRENT_MODIFICATION`.
  - **삭제**: 실제로 지우지 않는 **소프트 삭제**. `deleted_at = now()`, `is_excluded = true`, `exclusion_reason = MANUAL_DELETED`, `is_anomaly = false`로 바꾼다. 집계 쿼리는 이미 `is_excluded = false`만 보므로 별도 필터를 추가하지 않아도 빠진다. 목록 조회에서도 빠진다. 되살리기는 없다.
  - 소프트 삭제를 쓰는 이유: 알림·이상 판정 이력이 가리키는 거래가 사라지지 않고, FK 문제가 없고, 언제 지웠는지 남는다.
- **수정·삭제 시 같은 트랜잭션에서 하는 일**
  1. **먼저** `users` 행을 `FOR NO KEY UPDATE`로 잠그고(잠금 순서, §3.0), `transactions`를 `If-Match` 버전 조건으로 갱신한 뒤, 값이 실제로 바뀌었으면 `transactions.version`과 `users.ledger_version`을 1씩 올린다.
  2. 분석 결과를 초기화한다: 지출이면 `expense_type = UNCLASSIFIED`(단, `is_user_overridden = true`이고 여전히 지출이면 확정값 유지), 수입이 되면 `expense_type = NULL`·`is_user_overridden = false`. `billing_day`, `is_anomaly`, `anomaly_*`도 초기화한다.
  3. `normalized_description`을 다시 계산한다. `row_fingerprint`는 멱등성 키 기반(§2.4)이라 바뀌지 않는다.
  4. 아웃박스에 파이프라인 시작 이벤트를 기록한다: 수정은 `ClassificationRequested`, 삭제는 `AnomalyCheckRequested`(§3.0). 페이로드에 바뀐 (카테고리, 날짜)를 수정 전·후 모두 넣어 이상 판정 영향 범위(§3.C)를 계산하게 한다.
- 이미 만든 알림은 지우지 않는다. 알림이 가리키는 거래가 삭제됐으면 알림 조회 응답에 `transactionDeleted = true`를 준다.
- 관측 일수(§3.B)는 삭제되지 않은 수동 거래의 거래일만 센다.
- 삭제는 멱등이다. 이미 삭제한 거래를 다시 삭제해도 `204`를 준다. 삭제된 거래의 수정·조회는 `404 RESOURCE_NOT_FOUND`.
## 3. 핵심 도메인 기능 명세
### 3.0 분석 기준일 (`as_of_date`)
**사용자 단위 분석**(예측의 기준 기간과 대상 월, 알림을 만드는 날짜 범위, 런웨이 시작일, 일일 예산)은 **오늘 날짜가 아니라 분석 기준일**을 기준으로 계산한다. 거래의 원본 날짜는 바꾸지 않는다.

**거래 단위 분석**(분류, 이상 판정)은 `as_of_date`와 **무관하게 각 거래의 거래일**을 기준으로 한다. 분류는 거래가 속한 달과 직전 2개월(§3.A), 이상 판정은 거래일 이전 12개월(§3.C)을 본다. 그래서 프로필이 없어도, 기준일이 바뀌어도 결과가 같다.

| 환경 | `as_of_date` |
|---|---|
| 실제 서비스 | `financial_profiles.balance_as_of` (사용자가 잔액을 입력한 날, 기본값은 입력 시점의 KST 날짜) |
| 데모 (D1) | 데모 프로필의 `balance_as_of = 2019-10-01` (D1 마지막 거래 다음 날) |
| Kaggle 오프라인 학습·평가 | 분할 기준일 또는 각 평가 시점 (DATASET.md §5) |
| 테스트 | `Clock.fixed(...)`로 고정한 날짜를 기준으로 만든 프로필 값 |

- 잔액 기준일과 분석 기준일을 하나로 묶는 이유: 런웨이는 `balance_as_of`의 잔액에서 출발하므로, 예측도 같은 시점까지의 데이터로 만들어야 서로 어긋나지 않는다.
- 서비스에서 `balance_as_of`가 오늘보다 35일 넘게 지났으면 응답에 `stale_balance = true`를 넣어 잔액 갱신을 안내한다.
- Core는 Analytics 호출마다 `as_of_date`를 요청에 넣는다. Analytics는 자기 시계를 쓰지 않는다.

**오래된 분석 결과 덮어쓰기 방지** (분석은 비동기이고 재시도·선점 만료로 순서가 뒤바뀔 수 있다)
- D1을 오늘 날짜 기준으로 분석하면 최근 3개월에 거래가 없어서 항상 `422`가 된다. 이 문제를 막는 것이 이 규칙의 목적이다.

**버전 카운터**
| 카운터 | 위치 | 뜻 |
|---|---|---|
| `ledger_version` | `users` | 원장 버전: 분석 입력이 되는 거래 사실(등록·수정·삭제·제외), 고정비/변동비 분류, 수집 기간 |
| `analysis_version` | `users` | 이상 판정 결과 버전 |
| `version` | `financial_profiles` | 프로필 버전 (JPA `@Version`) |
| `version` | `transactions` (행마다) | 그 거래 행의 버전 |
- 카운터는 값이 **실제로 바뀐 경우에만** 올린다. 같은 결과를 다시 저장하거나 전부 중복인 파일을 올리면 아무 카운터도 오르지 않는다.
- 이벤트 규칙은 카운터와 따로 본다: 원장·프로필 변경이 없으면 **새 파이프라인을 시작하지 않고**, 이미 시작된 파이프라인은 결과가 같아도 **다음 단계를 기록한다**(아래 파이프라인 표). 카운터가 그대로라고 다음 단계를 건너뛰지 않는다.
- **불변 조건**: 카운터를 올리는 트랜잭션은 반드시 `FORECAST` 단계까지 이어지는 분석 이벤트를 같은 트랜잭션에서 기록한다(아래 파이프라인). 그래서 버전 불일치로 버려진 예측 결과는 언제나 더 새로운 버전으로 다시 계산된다.
- v4.5에는 "전부 중복인 CSV도 원장 버전을 올리고 후속 작업은 만들지 않는다"는 예외가 있었다. 그러면 진행 중이던 예측이 버전 불일치로 버려지는데 다시 계산할 이벤트가 없어 스냅샷이 갱신되지 않았다. 버전을 올리는 시점과 잠금을 분리해(아래 잠금 순서) 이 예외를 없앴다.

**분석 파이프라인** — 분석은 세 단계이고, 단계마다 아웃박스 이벤트 하나다.

`CLASSIFY`(분류) → `ANOMALY`(이상 판정) → `FORECAST`(예측·스냅샷·일일 예산 알림)

| 이벤트 | 단계 | 대상 | 단계 결과 저장 시 버전 | 끝나면 같은 트랜잭션에서 하는 일 |
|---|---|---|---|---|
| `ClassificationRequested` | CLASSIFY | 새로 들어오거나 바뀐 거래 | 분류가 바뀌면 `ledger_version` +1 | `AnomalyCheckRequested` 기록. 대상 = 이 이벤트의 대상 + 분류가 바뀐 거래의 영향 범위(§3.C) |
| `AnomalyCheckRequested` | ANOMALY | 거래 목록 | 판정이 바뀌면 `analysis_version` +1 | 새 이상 지출 알림을 `alerts`에 직접 INSERT, `ForecastRequested` 기록 |
| `ForecastRequested` | FORECAST | 사용자 | 없음 | 스냅샷 upsert, 일일 예산 알림 확인. 다음 단계 없음 |

- **다음 단계는 결과가 바뀌지 않았어도 항상 기록한다.** 그래서 한 변경에 대한 분석은 언제나 분류 → 이상 판정 → 예측 순서로 진행되고, 분류가 끝나기 전에 이상 판정이나 예측이 시작되지 않는다.
- v4.5는 CSV 적재 트랜잭션이 분류·이상 판정·스냅샷 이벤트를 한꺼번에 기록했다. 아웃박스 릴레이가 여러 개면 분류가 끝나기 전에 이상 판정과 예측이 돌아, 미분류 거래로 계산한 중간 결과가 먼저 저장될 수 있었다.
- **변경이 파이프라인을 시작하는 지점**
  | 변경 (원장·프로필 변경 트랜잭션) | 버전 | 기록하는 이벤트 |
  |---|---|---|
  | CSV 적재: 새 거래가 있거나, 환불 매칭이 생기거나, 수집 기간이 넓어졌을 때 | `ledger_version` +1 | `ClassificationRequested` (새 거래), 환불·수집 기간 변화의 영향 범위는 페이로드에 함께 넣어 다음 단계로 넘긴다 |
  | CSV 적재: 전부 중복이고 수집 기간도 그대로일 때 | 없음 | 없음 |
  | 수동 등록·수정 | `ledger_version` +1 | `ClassificationRequested` |
  | 수동 삭제 | `ledger_version` +1 | `AnomalyCheckRequested` (영향 범위, 분류할 거래가 없음) |
  | 사용자 분류 확정 | `ledger_version` +1 | `AnomalyCheckRequested` (영향 범위) |
  | 프로필 최초 생성, 실제 값이 바뀐 수정 | 프로필 `version` +1 | `ForecastRequested` |
  | 스냅샷 저장, 알림 생성, 알림 읽음 | 없음 | 없음 |
- "수집 기간이 넓어졌다" = 새 import의 `[period_start, period_end]`가 기존 수집 기간(SCHEMA §3의 합집합)에 다 들어가지 않는다. 관측 일수(§3.B)가 바뀌어 예측 입력이 달라진다.
- **무한 반복이 생기지 않는 이유**: 파이프라인은 세 단계 일직선이고 거꾸로 가지 않는다. 각 단계는 다음 단계 하나만 기록하고, `FORECAST`는 아무것도 기록하지 않는다. 버전 불일치 재시도는 단계마다 최대 5회다.
- 이상 판정 결과를 원장 버전과 분리한 이유: 판정 결과를 저장할 때마다 원장 버전이 오르면, 같은 원장으로 계산 중이던 다른 판정이 모두 버려지고 다시 예약되는 연쇄가 생긴다. 판정은 금액·분류(원장)만 근거로 하므로 원장 버전으로 검증하면 충분하다.
- 예측은 이상 지출을 평균에서 빼므로(§3.B) 이상 판정 결과에도 의존한다. 그래서 스냅샷은 `analysis_version`까지 확인한다.
- **같은 사용자의 이벤트는 되도록 하나씩 처리한다.** 릴레이는 선점할 때 같은 사용자의 `PROCESSING` 이벤트가 있으면 그 사용자의 이벤트를 건너뛴다(SCHEMA §7). 순서 보장은 **최선 노력**이다. 한 선점 묶음에 같은 사용자의 `PENDING` 이벤트가 여러 건 들어오거나 두 릴레이가 동시에 선점하면 겹칠 수 있다.
  - 버전 확인은 **오래된 결과가 최신 결과를 덮어쓰는 것**을 막는다. **앞 단계가 모두 끝났음**은 보장하지 않는다. 예: 프로필 수정으로 시작된 예측이, 다른 파이프라인의 분류가 아직 끝나지 않은 원장으로 계산될 수 있다. 이때 결과는 저장되지만(버전이 같음), 그 분류 파이프라인이 끝에서 예측을 다시 실행하므로 최종 상태는 맞다.
  - 남는 위험은 **중간 상태의 예산 알림**이다. 구현 후 동시성 통합 테스트(AGENTS.md §9.3)로 실제로 생기는지 확인한다.
  - **보강안** (테스트에서 문제가 확인될 때만 적용): `FORECAST` 단계를 시작할 때 같은 사용자의 `ClassificationRequested`·`AnomalyCheckRequested`가 `PENDING` 또는 `PROCESSING`이면 이 예측을 건너뛰고 `PUBLISHED`로 끝낸다. 그 파이프라인이 끝에서 예측을 다시 실행하므로 결과가 사라지지 않는다. 테이블 추가 없이 아웃박스 조회 하나로 된다.
- **알림과 분석 결과의 관계**
  - 알림은 결과 저장에 성공한 트랜잭션 안에서만 만든다. **버전 불일치로 분석 결과를 버리면 알림도 만들지 않는다.**
  - 다만 **버전이 일치해도 다른 분석 파이프라인이 진행 중이면 중간 상태의 알림이 생길 수 있다**(위 최선 노력 순서의 한계). 예: 분류가 끝나지 않은 원장으로 계산한 예측 단계에서 예산 초과 알림이 만들어지는 경우.
  - 이 위험은 동시성 통합 테스트(AGENTS.md §9.3)로 검증하고, 문제가 확인되면 위의 조건부 보강안을 적용한다.

**결과별 저장 조건** — 저장 직전에 **요청 때 버전 = 지금 버전**인지 확인한다. "더 크거나 같으면 저장"이 아니다.
| 결과 | 요청에 함께 보내고 저장 때 확인하는 버전 | 버전이 다르면 |
|---|---|---|
| 분류 | 대상 거래 `version`, `ledger_version` | 결과를 버리고 같은 단계를 다시 기록 (최대 5회, 넘으면 `DEAD` + 로그) |
| 이상 판정 | 대상 거래 `version`, `ledger_version` | 결과를 버리고 같은 단계를 다시 기록 (최대 5회) |
| 예측·스냅샷 | `ledger_version`, `analysis_version`, 프로필 `version` | 결과를 버리고 끝낸다. 버전을 올린 트랜잭션이 이미 `FORECAST`까지 이어지는 이벤트를 남겼다(불변 조건) |
- v4.1의 "더 크거나 같으면 저장"은 원장은 그대로이고 프로필 기준일만 바뀐 경우, 옛 기준일로 계산한 결과가 늦게 도착해 새 결과를 덮어쓸 수 있었다. 이상 판정도 대상 거래는 그대로인데 기준 분포의 다른 거래가 바뀐 경우를 거래 `version`만으로는 잡지 못했다.
- 거래 단위 결과는 `UPDATE transactions SET ..., version = version + 1 WHERE id = :id AND version = :version`으로 저장한다(분류는 `AND is_user_overridden = FALSE`).
- 스냅샷 upsert에는 2차 안전장치로 `WHERE (EXCLUDED.ledger_version, EXCLUDED.analysis_version, EXCLUDED.profile_version) >= (기존 행의 세 값)`을 둔다.

**잠금 순서** — 모든 트랜잭션은 아래 순서의 앞쪽부터 잠근다. 필요 없는 단계는 건너뛰되 순서를 거꾸로 하지 않는다.

| 순서 | 대상 | 방법 |
|---|---|---|
| 0 | **작업 선점·멱등성 확인** (트랜잭션마다 해당하는 것 하나) | `idempotency_keys` INSERT, 아웃박스 행 `claim_token` 확인, `import_batches` 행 `claim_token` 확인 |
| 1 | `users` | `SELECT ... FOR NO KEY UPDATE`(버전을 올릴 수 있을 때) 또는 `FOR SHARE`(읽기만). 2026-11-25 `FOR UPDATE`에서 변경, 아래 FK 잠금 참고 |
| 2 | `financial_profiles` | `FOR SHARE` 또는 INSERT/UPDATE |
| 3 | `transactions` | INSERT/UPDATE |
| 4 | 그 밖 | `monthly_pattern_snapshots`, `alerts`, 새 아웃박스 이벤트 INSERT, 0단계에서 잡은 행의 최종 갱신(응답 기록, `PUBLISHED`, `COMPLETED`) |

- **FK가 거는 `users` 잠금** (2026-11-25 추가): `users`를 참조하는 행의 INSERT(⓪ `idempotency_keys`·`import_batches`, ③ `transactions`, ④ `outbox_events`)는 PostgreSQL FK 확인 때문에 `users` 행에 `FOR KEY SHARE`를 건다. 그래서 "0단계는 `users`를 건드리지 않는다"는 버전을 읽거나 바꾸지 않는다는 뜻이고, 잠금이 전혀 없다는 뜻이 아니다. 1단계를 `FOR UPDATE`로 하면 `FOR KEY SHARE`를 쥔 두 트랜잭션이 서로의 승격을 기다려 교착 상태가 된다(같은 사용자의 수동 등록 동시 요청에서 재현). `FOR NO KEY UPDATE`는 `FOR KEY SHARE`와 충돌하지 않으므로 이 승격 교착이 없고, 버전을 올리는 트랜잭션끼리·`FOR SHARE`(프로필)와는 여전히 배타적이다(AGENTS §2).
- **0단계가 맨 앞인 이유**: 이미 처리된 요청·이벤트·선점을 잃은 작업이면 `users`를 건드리기 전에 바로 롤백해 **버전을 올리지 않는다.** 0단계 행은 같은 요청(같은 키), 같은 이벤트, 같은 import를 다루는 트랜잭션끼리만 경합하고, 그 트랜잭션들도 같은 순서를 따르므로 교착 상태를 만들지 않는다.
- **잠금과 버전 증가를 분리한다.** 1단계에서 `users`를 `FOR NO KEY UPDATE`로 잠가 두고, 실제 변경이 확정된 뒤 같은 트랜잭션 끝에서 `UPDATE users SET ledger_version = ledger_version + 1`을 한다. 잠금은 처음부터 잡혀 있으므로 순서는 지켜지고, 바뀐 것이 없으면 버전을 올리지 않는다.

| 트랜잭션 | 순서 |
|---|---|
| 업로드 접수 | ⓪ 멱등성 키 INSERT → ④ `import_batches` INSERT, 키 행 응답 기록 |
| CSV 적재 (파싱은 트랜잭션 전에 끝냄, §2.5) | ⓪ `import_batches` 행 `FOR UPDATE` + `claim_token` 확인 → ① `users` `FOR NO KEY UPDATE` → ③ 거래 INSERT·환불 매칭 → 바뀐 것이 있으면 원장 버전 +1 → ④ import 상태 `COMPLETED`, `ClassificationRequested` 기록 |
| 수동 등록 | ⓪ 멱등성 키 INSERT → ① `users` `FOR NO KEY UPDATE` → ③ 거래 INSERT → 원장 버전 +1 → ④ 키 행 응답 기록, 이벤트 기록 |
| 수동 수정·삭제, 사용자 분류 확정 | ① `users` `FOR NO KEY UPDATE` → ③ `transactions` UPDATE(`If-Match` 버전 조건) → 바뀌었으면 원장 버전 +1 → ④ 이벤트 기록 |
| 분류·이상 판정 단계 저장 | ⓪ 아웃박스 행 `FOR UPDATE` + `claim_token` 확인 → ① `users` `FOR NO KEY UPDATE`, 버전 비교 → ③ `transactions` UPDATE → 바뀌었으면 해당 카운터 +1 → ④ 알림 INSERT(이상 판정), 다음 단계 이벤트 기록, 현재 이벤트 `PUBLISHED` |
| 예측 단계 저장 | ⓪ 아웃박스 행 `claim_token` 확인 → ① `users` `FOR SHARE` → ② `financial_profiles` `FOR SHARE`, 세 버전 비교 → ④ 스냅샷 upsert, 일일 예산 알림, 현재 이벤트 `PUBLISHED` |
| 프로필 생성·수정 | ① `users` `FOR SHARE` → ② `financial_profiles` INSERT/UPDATE(`@Version`) → ④ 값이 바뀌었으면 `ForecastRequested` 기록 |

- 버전 확인과 결과 저장은 **같은 트랜잭션** 안에서 한다. 잠금은 커밋까지 유지되므로, 확인한 뒤 저장하기 전에 다른 트랜잭션이 버전을 바꿀 수 없다.
- v4.4는 원장 변경 트랜잭션이 거래를 먼저 쓰고 `users`를 마지막에 갱신했다. 이 순서는 `users`를 먼저 잠그는 분석 저장 트랜잭션과 서로를 기다려 **교착 상태**가 된다(PostgreSQL 16에서 `deadlock detected` 재현). 두 쪽 모두 `users`를 먼저 잠그면 저장 트랜잭션이 기다렸다가 새 버전을 읽고 결과를 버린다(재현으로 확인).
- CSV 적재는 처리하는 동안(수 초) 그 사용자의 `users` 행을 잠근다. 그동안 같은 사용자의 분석 저장·프로필 수정은 기다린다. 사용자당 적재가 한 번에 하나라서(§2.6) 허용한다.
- 그래도 교착 상태가 감지되면(PostgreSQL이 한쪽을 중단) 아웃박스 작업은 일반 실패로 재시도하고, API 요청은 서버가 한 번 다시 시도한 뒤 실패하면 `500 INTERNAL_ERROR`를 준다.

**프로필 등록 전** (회원가입 직후에는 `financial_profiles`가 없다)
| 기능 | 프로필이 없을 때 |
|---|---|
| CSV 업로드, 수동 등록·수정·삭제, 거래 목록 조회 | 허용 |
| 분류, 이상 판정 (거래 단위 분석) | 그대로 실행 (기준일과 무관) |
| 예측, 런웨이, 급여 인상 시뮬레이션 조회 | `422 PROFILE_REQUIRED` — Vue는 프로필 입력 화면으로 안내 |
| `FORECAST` 단계 (스냅샷, 일일 예산 알림), 이상 지출 알림 생성 | 하지 않는다 (기준일이 없음). `ForecastRequested`는 할 일 없이 `PUBLISHED`로 처리 |
| 프로필 최초 등록 | `ForecastRequested` → 스냅샷 생성, [`as_of_date` − 6일, `as_of_date`] 범위의 이상 지출·예산 초과 알림 확인 |
- 원장 저장과 분석을 분리한 설계(§1.4) 덕분에, 프로필이 없어도 데이터는 먼저 쌓을 수 있다.
### A. 소비 유형 분류 (Analytics)
- 대상: `tx_type = EXPENSE`, `entry_kind = NORMAL`이고 카드대금 이체가 아닌 거래.
- 값: `FIXED`, `VARIABLE`, `UNCLASSIFIED`(분석 실패 또는 대기).
- **판정 우선순위** (위에서부터 먼저 적용):
  1. 사용자 확정값 (`is_user_overridden = true`): 재분석 시에도 절대 덮어쓰지 않는다.
  2. 카테고리 규칙: `Mortgage & Rent`, `Utilities`, `Mobile Phone`, `Internet`, `Auto Insurance`, `Television` → `FIXED`. (어댑터가 원본 카테고리를 이 표준 카테고리로 매핑한다. 예: D2의 `Rent` → `Mortgage & Rent`)
  3. 반복 결제 감지: 아래 조건을 **모두** 만족하면 `FIXED`.
     - 정규화한 description이 같다.
     - **거래가 속한 달과 그 직전 2개월**, 3개월 **모두**에 **각 1회씩** 발생했다(`as_of_date`와 무관, §3.0).
     - 3건의 금액이 3건 중앙값의 `±5%` 이내다.
     - 3건의 결제일(일자)의 최댓값 - 최솟값이 **3일 이하**다.
     - 카테고리가 반복 판정 제외 목록에 없다: `Restaurants`, `Groceries`, `Gas & Fuel`, `Shopping`, `Fast Food`, `Coffee Shops`, `Alcohol & Bars`, `Food & Dining`, `Entertainment`, `Home Improvement`, `Electronics & Software`.
       - 위 3건 **모두**의 카테고리가 제외 목록에 없어야 한다. 3건의 카테고리가 서로 같을 필요는 없다(예: Netflix가 `Television` → `Movies & DVDs`로 바뀐 경우). 한 건이라도 제외 카테고리면 반복 결제로 보지 않는다. 이 조건은 반복 결제 규칙에만 적용하고 사용자 확정값·카테고리 규칙에는 적용하지 않는다 (2026-11-26 사용자 확정, P4 결정 ④).
  4. 그 외 → `VARIABLE`.
- 반복 조건을 강화한 이유: 기존 규칙(3개월 중 2개월, 결제일 조건 없음)은 D1에서 식당(Brunch·Thai·Greek·Fancy Restaurant), 주유소(BP, Shell), Amazon을 일부 구간에서 `FIXED`로 잘못 분류했다. 강화한 규칙은 오탐 0건이고, Netflix(카테고리가 `Movies & DVDs`로 기록된 기간 포함)와 Spotify를 잡는다.
- 분류 결과에 `classification_reason`(`USER_OVERRIDE`, `CATEGORY_RULE`, `RECURRING_PATTERN`, `DEFAULT`)을 함께 저장한다.
- `FIXED` 항목마다 `billing_day`(기준 기간 발생일 중 가장 많이 나온 일자, **동률이면 가장 이른 일자**)를 산출해 런웨이 시뮬레이션에 사용한다. 이른 날을 고르는 이유: 지출을 먼저 반영하는 쪽이 보수적이다.
- 사용자가 분류를 수정하면(`PATCH /transactions/{id}/expense-type`) 같은 패턴의 과거 거래에도 적용할지 선택할 수 있다.
### B. 월 지출 예측 (Analytics)
- **기준 기간**: `as_of_date`가 속한 달 **이전에 마감된** 최근 N개월(기본 3).
- **예측 대상 월**(`target_month`): `as_of_date`가 속한 달. 예: `as_of_date = 2019-10-01`이면 기준 기간은 2019-07~09, 대상 월은 2019-10.
- 데이터 충분성 (Core가 판정, §1.4):
  | 조건 | 처리 |
  |---|---|
  | 관측 일수 30일 미만 | `422 INSUFFICIENT_TRANSACTION_DATA` |
  | 관측 일수 30일 이상, 수집 비율(관측 일수 ÷ 기준 기간 달력 일수) 90% 미만 | 계산하고 `low_confidence = true` |
  | 수집 비율 90% 이상 | 정상 계산 |
  - 고정 일수(90일) 기준을 쓰지 않는 이유: 3개월 기준 기간은 89~92일이다. 2~4월처럼 89일인 기간은 데이터를 빠짐없이 모아도 90일 미만이 되어 항상 `low_confidence`가 된다(D1 평가에서 2018-05, 2019-05 예측이 해당).
- **관측 일수**(`observed_days`): 기준 기간의 날짜 중 **데이터가 수집된 날짜**의 수.
  | 날짜 구분 | 관측 일수 |
  |---|---|
  | 완료된 import의 수집 기간(`period_start ~ period_end`) 안의 날짜, 거래 있음 | 포함 |
  | 수집 기간 안의 날짜, 거래 없음 (그날 실제로 쓰지 않음) | 포함 |
  | 수동 등록 거래가 있는 날짜 | 포함 |
  | 어떤 수집 기간에도 속하지 않는 날짜 (데이터 자체가 없음) | **제외** |
  - **수집 기간이 겹치면 날짜는 한 번만 센다.** 관측 일수 = |기준 기간 ∩ (모든 완료 import 수집 기간 ∪ 수동 등록 거래일)|. 단순히 import별 일수를 더하면 겹치는 날이 중복된다(예: 7/1~8/15, 8/1~9/30, 9/10~9/20 세 파일은 합하면 118일이지만 실제 관측 일수는 92일, PostgreSQL에서 확인).
  - Core가 PostgreSQL 다중 범위(`range_agg`, `datemultirange`)로 계산한다(SCHEMA §3). Analytics에는 계산된 `observed_days`와 수집 기간 목록을 함께 보낸다.
  - 예: 3개월을 골랐지만 5일치 파일만 올렸다면 관측 일수는 5일이고 `422`가 된다. 달력 일수(약 92일)로 세면 충분한 데이터로 잘못 판정된다.
  - 한계: 수집 기간 안에서 카드사가 누락한 날짜는 구분할 수 없다.
- 계산식:
  - `fixed_monthly_total` = 기준 기간에 발생한 `FIXED` 항목(정규화 description 단위)별 **가장 최근 금액**의 합. 평균을 쓰면 D1의 주택대출($1,247 → $1,209 → $1,100)처럼 금액이 바뀐 직후 예측이 늦게 따라간다.
  - `variable_daily_average` = 기준 기간 `VARIABLE` 지출 합계 ÷ 관측 일수
  - `predicted_monthly_expense` = `fixed_monthly_total` + `variable_daily_average × 대상 월 실제 일수` → 원 단위 올림
- 제외 대상: `is_excluded = true`(카드대금, 취소 행, 환불된 원거래), `is_anomaly = true`(이상 지출은 평균을 부풀리므로 제외하고 `anomaly_total`로 따로 보여준다), `UNCLASSIFIED`(비율이 10%를 넘으면 `low_confidence = true`).
  - **`UNCLASSIFIED` 비율** (2026-11-26 사용자 승인, P4 A1): 금액이 아니라 **건수** 기준이다. 비율 = 기준 기간 요청 거래 중 `UNCLASSIFIED` 건수 ÷ 기준 기간 요청 거래 전체 건수(`FIXED`·`VARIABLE`·`UNCLASSIFIED`, 이상 지출 포함, 집계 제외 거래는 Core가 보내지 않으므로 제외). 정확히 10%는 해당하지 않고 10%를 **넘을 때만** `low_confidence = true`. 분모가 0이면 이 조건은 적용하지 않는다. 수집 비율(90%) 조건과는 별개이며 둘 중 하나라도 해당하면 `low_confidence = true`.
  - **정밀도** (2026-11-26 사용자 승인, P4 A2): 중간 계산은 반올림하지 않는다(Analytics는 정확한 유리수로 계산). `predicted_monthly_expense`·`long_term_monthly_expense`는 반올림 전 일평균으로 계산한 뒤 원 단위 올림한다. `variable_daily_average`·`coverage_ratio` 출력 문자열은 소수 둘째 자리 `HALF_UP`이며, 출력값을 계산에 다시 쓰지 않는다. `low_confidence` 판정도 반올림 전 비율로 한다.
  - **`fixed_schedule`** (2026-11-26 사용자 승인, P4 A4): 항목 = 정규화 description. `amount`·`name`은 기준 기간에서 가장 최근 거래(거래일, 같으면 id가 큰 것)의 금액·원문 description. 같은 날 동률을 id로 푸는 것은 날짜 단위 데이터에서 결과를 입력 순서와 무관하게 정하기 위한 결정적 규칙이며, id가 크다고 실제 결제 시각이 늦다는 뜻은 아니다 (2026-11-26 사용자 승인). `billing_day`는 그 거래에 저장된 값을 쓰고, 없으면(예: 사용자 확정으로 `billing_day`가 없는 거래) 기준 기간 발생일의 최빈값, 동률이면 가장 이른 날.
- 응답 필드: `predicted_monthly_expense`, `fixed_monthly_total`, `variable_daily_average`, `fixed_schedule[{name, amount, billing_day}]`, `anomaly_total`, `basis_months`, `observed_days`, `low_confidence`, `source`.
### C. 이상 지출 탐지 (Analytics, 비동기)
- **판정 대상**: `tx_type = EXPENSE`, `entry_kind = NORMAL`, `is_excluded = false`, `expense_type = VARIABLE`인 거래.
- **기준 분포**: 판정 대상과 같은 조건(변동비, 집계 포함, 일반 거래)이면서 같은 사용자·같은 카테고리이고, 거래일이 **[판정 거래일 − 12개월, 판정 거래일 − 1일]** 안인 거래.
  - 판정할 거래 자신, **같은 날짜의 다른 거래**, 미래 거래는 넣지 않는다. 같은 날 거래끼리 순서에 따라 결과가 달라지지 않게 하기 위해서다.
  - 수입, 집계 제외 거래, `FIXED`, `UNCLASSIFIED`는 넣지 않는다.
  - 과거에 이상 지출로 판정된 거래는 **넣는다**(빼면 분산이 줄어 판정이 연쇄적으로 늘어난다, DATASET.md §2.5).
- **계산**:
  - 표본 수 10건 미만 → 판정 안 함 (`anomaly_reason = INSUFFICIENT_SAMPLES`)
  - 표본 수가 내부 API 한도(5,000건, API.md §7.4)를 넘음 → 판정 안 함 (`anomaly_reason = BASELINE_TOO_LARGE`), 운영 로그에 경고. **기준 분포를 임의로 자르거나 표본을 뽑지 않는다**(Z-Score 결과가 달라진다). 한 카테고리에 12개월 5,000건은 하루 약 14건이라 개인 데이터에서는 거의 생기지 않는다.
  - 표준편차는 **표본표준편차**(n − 1로 나눔, Python `statistics.stdev`, pandas `std()` 기본값)
  - 표준편차 0 → 판정 안 함 (`anomaly_reason = ZERO_VARIANCE`). 0으로 나누지 않는다.
  - `z = (금액 − 평균) ÷ 표준편차`, **z ≥ 2.5**이면 이상 지출 (`is_anomaly = true`, `anomaly_reason = Z_SCORE`, `anomaly_score = z`, 소수 셋째 자리 반올림)
  - **판정과 출력** (2026-11-26 사용자 승인, P4 A3): z ≥ 2.5 판정은 출력용 반올림 전의 정확한 값으로 한다(정확히 2.5 포함). 출력은 `anomaly_score` 소수 셋째 자리, `sample_mean`·`sample_std` 소수 둘째 자리, 모두 `HALF_UP`. 그래서 2.49975처럼 표시는 `"2.500"`이어도 이상 지출이 아닐 수 있다.
  - **12개월 전 날짜** (2026-11-26 사용자 승인, P4 A5): 그 달에 같은 날이 없으면 말일로 맞춘다(예: 2020-02-29 − 12개월 = 2019-02-28). 범위의 양 끝은 포함한다.
- **재판정 대상 (영향 범위)** — 어떤 거래 X의 기준 분포는 "같은 카테고리, X 이전 12개월의 변동비 거래"다. 그래서 **(카테고리 c, 날짜 d)의 변동비 집합이 바뀌면**, c 카테고리에서 거래일이 **[d + 1일, d + 12개월]**인 변동비 거래의 기준 분포가 바뀐다.
  - 기준 분포를 바꾸는 변경(모두 원장 변경, §3.0 표):
    | 변경 | 바뀐 (카테고리, 날짜) |
    |---|---|
    | CSV 적재 | 새로 들어간 변동비 행 각각 |
    | 수동 등록 / 삭제 | 그 거래 |
    | 수동 수정 | 수정 **전**과 **후**의 (카테고리, 거래일) 둘 다 |
    | 환불 매칭 (원거래 집계 제외) | 원거래 |
    | 분류 변경 (자동·사용자, `VARIABLE` ↔ `FIXED`/`UNCLASSIFIED`) | 그 거래 |
  - Core는 변경된 (카테고리, 날짜)를 카테고리별로 모아 `[가장 이른 날짜 + 1일, 가장 늦은 날짜 + 12개월]` 범위의 같은 카테고리 변동비 거래를 재판정 대상으로 잡는다. 변경된 거래 자신도 판정 대상이면 포함한다. 이 목록은 원장 변경 트랜잭션이 아웃박스 이벤트 페이로드에 넣는다.
  - v4.4의 "새 import의 시작일이 기존 최소 거래일보다 앞설 때만" 조건은 빠진 중간 기간(예: 1~6월 데이터에 3월분 추가)을 채우는 경우를 놓쳤다. 3월이 바뀌면 4~6월 거래의 기준 분포가 바뀌는데, 시작일(3월)이 최소 거래일(1월)보다 늦어 재판정하지 않았다.
- **판정 결과를 바로 정하는 경우** (Analytics 호출 없이 Core가 같은 트랜잭션에서 처리):
  - `expense_type`이 `VARIABLE`이 아니게 되면 `is_anomaly = false`, `anomaly_reason = NULL`.
  - 환불·삭제로 집계 제외되면 `is_anomaly = false`(§2.2, §2.7).
- 재판정으로 결과가 바뀌어도 이미 만든 알림은 지우지 않는다.
- **알림 범위**: 새로 이상 지출이 된 거래 중 거래일이 **[`as_of_date` − 6일, `as_of_date`]** 안인 것만 알림을 만든다. 그보다 오래된 거래는 판정 결과만 저장한다. 2년치 과거 파일을 올렸을 때 알림이 수십 건 쏟아지는 것을 막기 위해서다.
- D1 실측 근거 (DATASET.md §2.5):
  | 규칙 | 판정 비율 | $8,000 공사비 | $9,200 공사비 |
  |---|---|---|---|
  | v2: 6개월, 과거 이상치 제외, Z 또는 IQR | 16.5% | 탐지 | **표본 부족으로 미판정** |
  | v3: 12개월, 과거 이상치 포함, Z만 (전체 지출 기준) | 3.9% | 탐지 | 탐지 |
  | v4: v3 + 변동비만 판정·기준 분포, 같은 날 제외, 표본표준편차 | 5.2% (변동비 326건 중 17건) | 탐지 | 탐지 |
  - v4는 v3와 **같은 17건**을 잡는다. 비율이 달라진 것은 분모가 변동비 판정 건수로 바뀌었기 때문이다.
  - 과거 이상치를 빼면 기준 분포의 분산이 계속 작아져서 평범한 식료품·쇼핑까지 이상으로 잡혔다.
  - IQR 조건은 금액이 한쪽으로 치우친 소액 카테고리에서 오탐을 두 배 가까이 늘렸고, Z와 함께 써도(AND) 결과가 Z 단독과 같았다.
  - 6개월 기준에서는 가끔 발생하는 카테고리(Home Improvement)가 표본 10건을 채우지 못해 가장 큰 지출을 놓쳤고, 그 금액이 변동비 평균에 들어가 이후 3개월 예측이 실제의 약 2.4배가 됐다.
- 처리 흐름 (원장 저장을 막지 않음, 쿼리는 SCHEMA §7, 파이프라인은 §3.0):
  1. 앞 단계(분류 단계 저장, 수동 삭제, 사용자 분류 확정)가 아웃박스에 `AnomalyCheckRequested` 이벤트를 기록한다.
  2. **선점**: 릴레이(폴링, 5초 간격)가 짧은 트랜잭션으로 이벤트를 최대 10건 `PROCESSING`(`claim_token`, `locked_until = now() + 120초`)으로 바꾸고 커밋한다. 묶음 크기와 만료 시간의 관계는 SCHEMA §7의 산정식을 따른다.
  3. **외부 호출**: 트랜잭션 밖에서 Analytics 탐지 API를 호출한다.
  4. **결과 저장**: 짧은 트랜잭션에서 잠금 순서(§3.0)대로 ⓪ 아웃박스 행의 `claim_token`을 `FOR UPDATE`로 확인하고(불일치면 바로 롤백) ① `users`를 잠가 버전을 비교한 뒤, `is_anomaly`, `anomaly_score`, `anomaly_reason`을 갱신한다. 같은 트랜잭션에서 알림 대상(§3.C 알림 범위, 프로필 있음)이면 `alerts`에 직접 INSERT하고(`uq_alert_anomaly_tx`가 중복을 막는다), `ForecastRequested`를 기록하고, 원래 이벤트를 `PUBLISHED`로 바꾼다.
  5. 별도의 알림 이벤트·컨슈머는 두지 않는다. 판정 저장과 알림 생성이 한 트랜잭션이라 판정이 버려지면 알림도 생기지 않는다.
- **복구**: 릴레이가 2~3단계에서 죽으면 이벤트는 `PROCESSING`으로 남고, 120초 후 선점이 만료되어 다른 릴레이가 다시 가져간다.
- 전달 보장은 at-least-once다. Analytics 호출은 같은 이벤트에 대해 두 번 일어날 수 있지만(Analytics는 상태가 없어 문제없음), 결과 저장은 토큰 확인 때문에 한 번만 된다.
- 실패하면 `retry_count + 1`, 지수 백오프 후 `PENDING`으로 돌린다. 5번째 실패에서 `DEAD`로 표시하고 운영 로그를 남긴다.
### D. 자산 런웨이 & 소진 시점 (Core)
**입력** (`financial_profiles`, SCHEMA.md §2):
- `current_balance`(≥ 0), `balance_as_of`(잔액 기준일)
- 급여: `pay_cycle`, `pay_amount`(회당 세후 급여, ≥ 0)
  - `MONTHLY`: 매월 `payday`(1~28)에 지급
  - `BIWEEKLY`: `pay_anchor_date`(실제 지급일 하나)부터 14일 간격으로 지급
- §3.B의 예측 결과(`fixed_schedule`, `variable_daily_average`)

**환산 월급** (`monthly_income`, 계산값이며 저장하지 않는다):
- `MONTHLY`: `pay_amount`
- `BIWEEKLY`: `pay_amount × 26 ÷ 12`, 원 단위 버림 (1년 26회 지급을 12개월로 나눔)
- D1의 급여는 2주 간격 "Biweekly Paycheck"이라 달마다 2~3회 들어온다(3회: 2018-03, 2018-08, 2019-03, 2019-08). `MONTHLY`만 지원하면 이 패턴을 표현할 수 없어서 `BIWEEKLY`를 추가했다.

**단일 기준: 일자별 시뮬레이션.** 개월 수를 포함한 모든 런웨이 수치는 이 시뮬레이션 결과에서 산출한다.

- 시작 잔액: `current_balance`. `balance_as_of` 이전(당일 포함)의 거래는 잔액에 이미 반영된 것으로 보고, **`balance_as_of` 다음 날부터** 하루씩 시뮬레이션한다.
- 시뮬레이션 기간: 최대 60개월.
- 하루 처리 순서 (보수적으로 지출을 먼저 반영):
  1. 변동비 차감: `variable_daily_average`
  2. 고정비 차감: 그날이 `billing_day`인 `FIXED` 항목. `billing_day`가 그 달의 마지막 날보다 크면 마지막 날에 차감한다(예: 31일 결제 → 2월 28/29일).
  3. 급여 가산: 그날이 지급일이면 `pay_amount` (`MONTHLY`는 `payday`, `BIWEEKLY`는 `pay_anchor_date + 14 × n`일)
  4. 잔액이 처음으로 `0 이하`가 된 날을 `first_non_positive_date`로 기록하고, 시뮬레이션은 기간 끝까지 계속한다(`CASH_SHORTAGE`의 회복일 계산).

**한계** (응답 문서와 README에 명시):
- 카드 지출은 사용일에 차감하므로 실제 현금 흐름(카드대금 결제일 출금)보다 지출이 앞당겨 반영된다. 결과적으로 보수적인 추정이 된다.
- 이상 지출은 예측에서 빠지므로, 큰 일회성 지출이 다시 생기는 경우는 반영하지 않는다(`anomaly_total`로 별도 표시).

**상태 판정** — 두 값을 함께 본다.
- **장기 방향**: `net_cashflow` = `monthly_income(환산 월급) − long_term_monthly_expense`. 매달 돈이 늘어나는지 줄어드는지를 정한다. **상태 판정의 입력값**이다.
  - `long_term_monthly_expense` = `fixed_monthly_total + variable_daily_average × 30.4375`(평균 월 일수), 원 단위 올림.
  - `predicted_monthly_expense`(대상 월 실제 일수 기준)를 쓰지 않는 이유: 같은 지출 패턴이라도 대상 월이 28일이냐 31일이냐에 따라 장기 방향이 바뀌면 안 된다. 환산 월급도 1년 평균(× 26 ÷ 12)이므로 지출도 평균 월로 맞춘다.
  - `predicted_monthly_expense`는 대상 월 화면 표시와 스냅샷에 계속 쓴다.
- **단기 잔액**: 일자별 시뮬레이션에서 잔액이 처음으로 `0 이하`가 되는 날(`first_non_positive_date`). 날짜를 정한다.

| `net_cashflow` | 60개월 안에 잔액 ≤ 0인 날 | 상태 | 반환 |
|---|---|---|---|
| ≥ 0 | 없음 | `SUSTAINABLE` | `depletion_date = null` |
| ≥ 0 | 있음 | `CASH_SHORTAGE` | `shortage_date`(최초 0 이하일), `min_balance`, `recovery_date`(다시 0 초과가 되는 첫날) |
| < 0 | 있음 | `DEPLETING` | `depletion_date`(최초 0 이하일) |
| < 0 | 없음 | `DEPLETING` | `depletion_date = null`, `depletes_beyond_horizon = true` |

- `CASH_SHORTAGE`는 장기적으로는 흑자지만 지급일 사이에 잔액이 바닥나는 경우다. `BIWEEKLY`는 지급일이 달마다 다르므로, 같은 환산 월급이라도 `MONTHLY`와 결과가 다를 수 있다.
- 참고: D1을 기본 데모 프로필(2주 급여, DATASET.md §7)로 넣으면 장기 방향은 흑자(월 +3,004,860원)다. 시작 잔액이 충분하면 `SUSTAINABLE`, 시작 잔액이 첫 지급일까지의 지출보다 적으면 `CASH_SHORTAGE`가 된다.
- `runway_days` = 소진일 − `balance_as_of`
- `runway_months` = `runway_days ÷ 30.4375`(평균 월 일수), 소수점 첫째 자리에서 버림
- 공통 반환: `monthly_balances[{month: YYYY-MM, end_balance}]`(월말 잔액 추이), `depletion_month`(`YYYY-MM`), `source`, `degraded`, `low_confidence`.
### E. 급여 인상 시 추가 가용 예산 (Core)
- 입력: `new_monthly_income`(인상 후 환산 월급), `target_savings`(기본값은 `financial_profiles.target_savings`, ≥ 0).
- 검증: `new_monthly_income <= monthly_income(환산 월급)`이면 `400 INVALID_INCOME_INCREASE`.
- `BIWEEKLY`인 경우 재시뮬레이션에 쓰는 회당 급여는 `new_monthly_income × 12 ÷ 26`, 원 단위 버림이다.
- 계산:
  - `income_delta` = `new_monthly_income - monthly_income`
  - `deficit_offset` = `net_cashflow < 0 ? |net_cashflow| : 0`
  - `extra_monthly_budget` = `max(0, income_delta - deficit_offset - target_savings)`
  - `extra_daily_budget` = `extra_monthly_budget ÷ 대상 월 실제 일수`, 원 단위 버림 (§3.B와 일수 기준 통일)
  - `remaining_deficit` = `max(0, deficit_offset - income_delta)` (인상분으로 적자를 다 메우지 못한 금액)
- 인상 후 급여로 §3.D 시뮬레이션을 다시 실행해 `new_status`, `new_depletion_date`를 함께 반환한다. 시뮬레이션 로직은 D와 같은 도메인 서비스를 재사용한다.
### F. 일일 예산 초과 알림 (Core)
- **일일 변동비 예산**: `daily_variable_budget` = `max(0, monthly_income(환산 월급) − fixed_monthly_total − target_savings) ÷ 대상 월 실제 일수`, 원 단위 버림.
- **발생 조건** (모두 만족):
  1. 날짜 d의 변동비 합계(`tx_type = EXPENSE`, `entry_kind = NORMAL`, `is_excluded = false`, `expense_type = VARIABLE`, 이상 지출 포함)가 `daily_variable_budget`을 **초과**한다.
  2. d가 **[`as_of_date` − 6일, `as_of_date`]** 안이다(과거 파일 업로드 시 알림 폭주 방지, §3.C와 같은 범위).
  3. `daily_variable_budget > 0`이다. 예산이 0이면(이미 적자) 매일 알림이 생기므로 만들지 않고, 런웨이 상태(`DEPLETING`)로 안내한다.
  4. 같은 사용자, 같은 d에 이미 알림이 없다(SCHEMA `uq_alert_budget_daily`).
- **확인 시점**: 파이프라인의 `FORECAST` 단계(§3.0)가 스냅샷을 저장하는 같은 트랜잭션에서, [`as_of_date` − 6일, `as_of_date`]의 날짜들을 확인한다. 스냅샷이 버전 불일치로 버려지면 예산 알림도 만들지 않는다.
- `alerts.alert_date = d`, `payload = {spent, budget, over}`.
## 4. `monthly_pattern_snapshots` 갱신 정책
- 갱신 시점: 분석 파이프라인의 **`FORECAST` 단계**(`ForecastRequested` 이벤트, §3.0). 이 단계는 다음 경우에 실행된다.
  1. 원장이 바뀐 뒤 분류 → 이상 판정 단계를 거쳐서 (CSV 적재, 수동 등록·수정·삭제, 사용자 분류 확정, 환불 매칭)
  2. 프로필이 처음 생성되거나 **어떤 값이든 실제로 바뀌었을 때**. 기준일이 바뀌면 대상 월이 바뀌고, 잔액·급여·목표 저축액이 바뀌면 런웨이·일일 예산·알림 판단이 바뀐다. 같은 값으로 다시 저장하면 버전도 이벤트도 생기지 않는다.
  3. 매일 04:00 KST 배치 (그날 변경이 있었던 사용자만, 놓친 갱신을 메우는 안전장치)
- 저장 내용: §3.B 응답 전체, `as_of_date`, `generated_at`, `analytics_version`.
- 유효 기간: 35일. 이보다 오래되면 폴백 2단계를 건너뛴다(§1.4).
- 예측 대상 월(`target_month` = `as_of_date`가 속한 달)마다 1건을 upsert하고, 12개월보다 오래된 행은 정리 배치로 삭제한다.
- 폴백은 **요청한 대상 월과 같은 스냅샷**을 먼저 쓴다. 없으면 직전 대상 월 스냅샷을 쓰고 응답에 `snapshot_month`를 표시한다. 가장 최근에 생성된 행을 무조건 쓰지 않는다. 과거 기준일로 다시 만든 스냅샷이 최신 생성일을 가질 수 있기 때문이다.
## 5. 주요 테이블
테이블 목록·역할·컬럼·제약·인덱스는 SCHEMA.md §1~10을 따른다.
- 모든 사용자 데이터 조회는 인증된 `user_id`로 범위를 제한한다. 다른 사용자의 리소스 ID로 접근하면 `404`를 반환한다(존재 여부 노출 방지).
## 6. 에러 코드
| HTTP | 코드 | 상황 |
|---|---|---|
| 400 | `INVALID_INCOME_INCREASE` | 인상 후 급여가 현재 급여 이하 |
| 400 | `INVALID_FILE_FORMAT` | 지원하지 않는 CSV 형식 |
| 401 | `INVALID_CREDENTIALS` | 로그인 실패 (이메일이 없거나 비밀번호가 틀림, 둘을 구분하지 않음) |
| 409 | `EMAIL_ALREADY_EXISTS` | 회원가입 시 이미 있는 이메일 (대소문자 무시) |
| 413 | `FILE_TOO_LARGE` | 업로드 파일이 10MB 초과 |
| 400 | `INVALID_REQUEST` | 입력값 검증 실패 (payday 범위, `Idempotency-Key` 누락 등) |
| 401 | `UNAUTHORIZED` | 인증 없음 또는 토큰 만료 |
| 404 | `RESOURCE_NOT_FOUND` | 리소스가 없거나 다른 사용자의 리소스 (존재 여부를 구분하지 않음, AGENTS.md §5) |
| 409 | `IDEMPOTENCY_KEY_REUSED` | 같은 key로 다른 요청 |
| 409 | `CONCURRENT_MODIFICATION` | 낙관적 락 충돌 (`financial_profiles.version` 또는 `transactions.version` 불일치, 예: 두 탭에서 동시에 급여 수정). 클라이언트는 다시 조회한 뒤 재시도한다 |
| 409 | `TRANSACTION_NOT_EDITABLE` | CSV로 올린 거래를 수정·삭제하려 함 (§2.7) |
| 409 | `IMPORT_IN_PROGRESS` | 사용자의 다른 import가 처리 중 |
| 422 | `INSUFFICIENT_TRANSACTION_DATA` | 관측 일수 30일 미만 |
| 422 | `PROFILE_REQUIRED` | 재무 프로필 등록 전에 예측·런웨이·급여 시뮬레이션을 요청함 (§3.0) |
| 422 | `AMOUNT_OUT_OF_RANGE` | 합계·시뮬레이션 결과가 JavaScript 안전 정수 범위를 넘음 (§2.3) |
| 500 | `INTERNAL_ERROR` | 예상하지 못한 서버 오류. 메시지에 내부 정보를 담지 않고 `traceId`만 준다 |
| 503 | `ANALYTICS_UNAVAILABLE` | 폴백 단계까지 모두 실패 (데이터 부족은 `422`) |
## 7. 테스트 및 검증 기준
- **통합 테스트**: 로컬 PostgreSQL 16의 테스트 전용 DB(AGENTS.md §9.4)로 실제 DB 제약(유니크, 부분 인덱스, ON CONFLICT)을 검증한다.
- **멱등성**: 같은 파일 재업로드, 기간이 겹치는 파일 업로드, 같은 날 같은 금액 2건이 있는 파일, 같은 달러 거래를 다른 환율로 올린 두 파일(중복 저장 0건), 같은 키 동시 요청 2건(두 번째가 기다린 뒤 같은 응답)을 각각 테스트한다.
- **장애 복구**: 적재 트랜잭션 도중 강제 종료 → 행 0건 + 선점 만료 후 재적재 성공. 접수 커밋 후 응답 전 종료 → 같은 키 재시도 시 같은 `import_id`. 아웃박스 선점 후 릴레이 종료 → 만료 후 다른 릴레이가 처리, 이전 릴레이의 늦은 저장은 0건.
- **거래 정정**: 수동 거래 수정 시 `version`·`ledger_version` 증가와 분석 초기화, 소프트 삭제 후 집계·목록·관측 일수에서 빠짐, 재삭제 `204`, CSV 거래 수정·삭제 `409 TRANSACTION_NOT_EDITABLE`, 수정 후 같은 카테고리 이후 거래의 이상 판정 재계산.
- **환불**: 수동 거래는 매칭 후보가 아님, 전액 취소 매칭, 후보 여러 건 중 선택 규칙, 부분 환불(`AMOUNT_MISMATCH`), 같은 원거래에 두 번째 취소(`ALREADY_REFUNDED`), 원거래가 나중에 올라온 경우 재매칭.
- **관측 일수**: 3개월 기준 기간에 5일치 파일만 있을 때 `422`, 수집 기간 안 거래 없는 날은 포함.
- **이상 탐지 경계**: 표준편차 0, 표본 정확히 10건, 같은 날 거래가 기준 분포에 들어가지 않음, 기준일 7일 밖 거래는 알림 없음.
- **동시성**: 같은 사용자의 업로드 요청 10건을 동시에 보내 1건만 처리되는지 확인한다.
- **장애 대응**: WireMock으로 Analytics의 지연(5초)과 500 응답을 재현해 폴백 단계별 응답과 서킷 OPEN 동작을 확인한다.
- **시뮬레이션 경계값**: 2월(28/29일), `billing_day = 31`, `payday = 28`, 급여일 당일에 잔액이 0이 되는 경우, `CASH_SHORTAGE` 케이스를 테스트한다.
- **급여 주기**: `BIWEEKLY`에서 한 달에 3회 지급되는 달, 환산 월급(`× 26 ÷ 12`) 버림, 인상 시 회당 급여 역산.
- **fingerprint**: 같은 날 같은 카드·가맹점·금액의 결제와 환불이 둘 다 저장되는지, 취소 행이 원거래와 매칭되는지 테스트한다.
- **분류 오탐**: 식당에서 한 달에 한 번 비슷한 금액을 쓴 3개월 데이터가 `FIXED`가 되지 않는지 테스트한다.
- **오프라인 회귀 검증** (Kaggle D1, CI 제외): `analytics/training/eval_baseline.py`로 **v4 규칙**의 기준값을 다시 확인한다. 기준값(2026-11-24 실행): 이상 판정 17건(변동비 판정 326건 중 5.2%), $8,000·$9,200 공사비 탐지, 반복 감지 오탐 0건, 예측 MAPE 9.6%(18개월, 최대 오차 29.8%). 규칙을 바꾼 뒤 이 값보다 나빠지면 변경을 채택하지 않는다(DATASET.md §5).
- **분석 결과 덮어쓰기**: 분석 요청 후 사용자가 분류를 수정하면 늦게 도착한 결과가 반영되지 않는지, 더 오래된 `ledger_version`의 스냅샷이 최신 스냅샷을 덮어쓰지 않는지 테스트한다.
- **Analytics 422**: Analytics가 `422`를 반환해도 서킷 실패율이 오르지 않고 폴백 결과가 나가지 않는지 테스트한다.
- **성능**: 5만 행 CSV 적재 시간을 단건 insert와 batch insert로 비교하고 결과 수치를 README에 기록한다.
## 8. 설계 결정 기록 (README에 옮길 것)
1. **분석 서버 분리**: 배포 독립성과 장애 격리 때문에 분리했다. 대신 폴백 4단계로 핵심 API의 가용성을 유지한다.
2. **행 단위 fingerprint에 `occurrence_index` 추가**: 단순 해시로는 같은 날 같은 금액의 정상 거래가 누락되는 문제가 있었다.
3. **런웨이 기준 단일화**: 나눗셈 공식과 일자별 시뮬레이션의 결과가 급여일 타이밍 때문에 달라지는 문제가 있어서 시뮬레이션을 단일 기준으로 삼았다.
4. **보수적 반올림**: 지출은 올리고 가용 예산은 버려서 사용자가 돈을 실제보다 많이 쓸 수 있다고 오해하지 않게 했다.
5. **트랜잭셔널 아웃박스**: 원장 저장은 성공했는데 이벤트 발행이 실패하는 불일치를 막기 위해 도입했다.
6. **이상 지출 기준 변경 (실측 기반)**: 6개월·과거 이상치 제외 규칙은 D1에서 판정 대상의 16.5%를 이상으로 잡으면서도 $9,200 공사비는 놓쳤다. 12개월·Z-Score 단독으로 바꿔 3.9%로 줄이고 큰 지출 두 건을 모두 잡았다.
7. **반복 결제 조건 강화 (실측 기반)**: "3개월 중 2개월" 조건이 식당과 주유소를 고정비로 오분류해서, 3개월 연속·결제일 ±3일·변동 카테고리 제외 조건을 추가했다.
8. **고정비는 최근 금액으로 예측**: 3개월 평균은 금액 변경을 늦게 반영했다. 규칙 6~8을 함께 적용해 D1 예측 오차(MAPE)가 38.2%에서 9.6%로 줄었다. v4 규칙(관측 일수, 이상 탐지 세부 규칙)으로 정식 평가 스크립트에서 다시 계산해도 9.6%다. D1은 한 파일이 전 기간을 덮어 관측 일수가 달력 일수와 같기 때문이다.
9. **2주 급여 지원**: D1의 실제 급여 패턴이 2주 간격이라 월 1회 지급 모델로는 런웨이가 어긋났다.
10. **아웃박스 선점 상태**: `FOR UPDATE SKIP LOCKED` 잠금은 트랜잭션이 끝나면 풀리는데, 외부 호출은 트랜잭션 밖에서 해야 한다. 그래서 선점을 `PROCESSING` + 만료 시각으로 DB에 남기고, 결과 저장 때 토큰을 확인한다.
11. **멱등성 키와 데이터를 한 트랜잭션에**: 키를 먼저 커밋하고 나중에 데이터를 저장하면 그 사이 장애로 "처리 중"에 갇히거나 중복 처리된다. 한 트랜잭션으로 묶어 `IN_PROGRESS` 상태 자체를 없앴다.
12. **적재는 단일 트랜잭션**: 1,000행씩 커밋하면 실패율 50% 초과 시 이미 커밋한 행을 되돌릴 수 없다. 전체를 한 트랜잭션으로 하고 1,000행은 JDBC batch 크기로만 쓴다.
13. **분석 기준일**: 과거 데이터(D1, 2019년)를 오늘 기준으로 분석하면 항상 데이터 부족이 된다. 잔액 기준일을 분석 기준일로 삼아 데모·평가·서비스를 같은 코드로 처리한다.
14. **비동기 결과의 버전 확인**: 분석 결과는 재시도와 선점 만료 때문에 순서가 바뀌어 도착할 수 있다. 거래 `version`과 사용자 `ledger_version`으로 더 오래된 결과를 버린다.
15. **정정은 수동 등록 거래만**: 외부에서 받아온 원장(CSV)은 바꾸지 않고, 사용자가 직접 입력한 데이터만 수정·소프트 삭제를 허용한다. 원장 불변성을 지키면서 입력 실수는 고칠 수 있다. 수동 거래는 바뀔 수 있으므로 환불 연결 대상에서 뺐다.
## 9. 미정 사항
- ~~REST API와 FastAPI DTO 계약~~ → **작성됨: `API.md`** (2026-11-24). 프론트엔드 Vue, Access 토큰만, 거래 수정·삭제 없음, 외부 camelCase / 내부 snake_case, 커서 페이지네이션. 이 문서(§3)의 필드명은 DB·내부 API 이름이고, 외부 이름은 API.md §8.1 매핑을 따른다.
- ~~ML 학습 범위~~ → **결정됨 (2026-11-24): 머신러닝 제외.** 분류·예측·이상 탐지는 이 문서의 규칙·통계 기준선으로만 구현한다. Analytics 서버는 학습 모델을 로딩하지 않는다(DATASET.md §3).
