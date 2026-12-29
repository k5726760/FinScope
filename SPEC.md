# SPEC.md — 소비 패턴 분석 기반 자산 런웨이 및 가용 예산 시뮬레이터

> 현재 기준: v4.7 (2026-11-24). 과거 변경 이력은 원본 참조.
## 1. 시스템 아키텍처 & 역할 분리
### 1.1 구성
- **Core Backend (Java / Spring Boot, PostgreSQL)**
  인증/인가, 원장(`transactions`) 적재 및 정합성(멱등성·트랜잭션·동시성), 런웨이·소진 시점 계산, 소득 변화 시뮬레이션(2026-12-03 급여 인상 시뮬레이션에서 확장), 이벤트 발행(아웃박스), 예산 초과·이상 지출 알림.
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
- 재시도 (2026-11-26 P5 5-2 승인 정책, 2026-12-01 문구 정리): 상태 없는 분석 호출(CLASSIFY·ANOMALY·FORECAST, Analytics는 부작용이 없다)에서 일시적 장애(연결 실패·타임아웃·5xx)만 1회 재시도한다. 최대 2회 HTTP 시도(최초 포함), 대기는 고정 1초(설정 `app.analytics.retry`). 서킷이 OPEN이면 재시도하지 않고(차단은 HTTP를 보내지 않은 것으로 본다), 4xx·응답 계약 위반은 재시도하지 않는다. 이 HTTP 재시도는 아웃박스 이벤트의 실패 재시도(`retry_count`, 백오프, SCHEMA §7)와 별개다.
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
- **동기 예측 조회 내부 계약** (2026-11-27 P5 5-7 D1~D11 사용자 승인, 구현 `ForecastProvider`. 외부 응답 필드·null·문구는 P6에서 정한다)
  - 입력·기준 기간·관측 일수·적격 거래·30일 기준·0원 예측은 `FORECAST` 단계(§3.B)와 같다. 조회는 쓰기를 하지 않는다: 스냅샷 저장·`generated_at` 갱신·알림·아웃박스 이벤트·버전 변경이 없다(스냅샷 갱신은 §4의 `FORECAST` 단계만).
  - **입력 용량 제한 폴백 (D7)**: 기준 기간 입력이 단일 요청 한도(거래 50,000건 또는 실제 요청 25,000,000바이트, API §7.3)를 넘으면 HTTP 없이 2·3단계로 간다. Analytics 장애가 아니라 Core 용량 제한이며 내부적으로 구분한다. 입력을 자르거나 나누지 않는다. `FORECAST` 단계의 `INPUT_TOO_LARGE`(즉시 `DEAD`)는 그대로다.
  - **분석 대기 (D9)**: 같은 사용자의 `ClassificationRequested`·`AnomalyCheckRequested`가 `PENDING`(`next_retry_at`이 미래여도)·`PROCESSING`이면 HTTP 없이 **일시적 제공 불가**로 끝낸다. 장애가 아니므로 폴백하지 않는다. 폴백 입력을 읽을 때도 다시 확인한다. `ForecastRequested`·`DEAD`는 조건이 아니다(§3.0 보강안과 같은 이유). 공개 오류 코드는 P6에서 정한다(기존 `503 ANALYTICS_UNAVAILABLE`의 문구는 분석 대기와 뜻이 맞지 않는다). → 2026-12-01 P6-0: `503 ANALYSIS_IN_PROGRESS`(아래 "공개 오류 매핑").
  - **호출 중 데이터 변경 (D10)**: 응답을 받은 뒤 짧은 읽기 트랜잭션에서 세 버전(각각)·프로필 기준일·분석 대기를 다시 읽는다. 바뀌었으면 응답을 버리고 입력을 다시 읽어 **최대 1회** 재계산한다(HTTP Retry와 별개). 두 번째도 바뀌면 일시적 제공 불가. 재계산 때도 프로필 없음·관측 부족·분석 대기·입력 한도·장애 규칙을 그대로 적용한다. 장애로 폴백에 들어간 뒤에는 Python을 다시 부르지 않는다.
  - **폴백하지 않는 오류 (D8)**: `400`·`401`·그 밖의 `4xx`, 응답 계약 위반(형식·필드·버전·소수 자릿수·일평균 저장 범위·수집 비율 범위·`analytics_version` 20자 초과), 내부 설정 오류, 트랜잭션 안 호출은 `500 INTERNAL_ERROR`. 금액이 안전 정수 범위를 넘으면 `422 AMOUNT_OUT_OF_RANGE`(§2.3). 데이터 버전 변경·분석 대기·DB 조회 실패도 폴백 사유가 아니다.
  - **3단계 단순 평균 계산 (D1·D2)**: T = 기준 기간 적격 지출(`FIXED`·`VARIABLE`·`UNCLASSIFIED` 구분 없음) 중 이상 지출을 뺀 합, A = 적격 이상 지출 합, O = 관측 일수, D = 대상 월 실제 일수, C = 기준 기간 달력 일수. `predicted = ⌈T × D ÷ O⌉`, `long_term = ⌈T × 30.4375 ÷ O⌉`, 일평균 = T ÷ O(소수 2자리 HALF_UP), `coverage_ratio` = O ÷ C(소수 2자리 HALF_UP), `anomaly_total` = A. 중간값을 반올림하지 않고 SQL 집계 한 번으로 구한다. 일평균은 **고정비를 포함한 전체 지출 평균**이고 고정비 내역은 계산할 수 없다(고정비 합 없음, 빈 일정은 "고정비 없음"이 아님). 분석 버전·스냅샷 생성 시각은 만들지 않는다.
  - 최종 `503`(1~3단계 모두 불가)은 현재 구조에서 도달하지 않는다: 폴백 진입 뒤 프로필이 있고 관측 30일 이상이면 단순 평균은 항상 계산된다(0원 포함). 그 밖은 `422`·일시적 제공 불가·`500`으로 끝난다.
- **공개 오류 매핑 (2026-12-01 P6-0 결정 ① 사용자 승인)**: 예측이 필요한 공개 조회(예측·런웨이·런웨이 시뮬레이션·소득 시뮬레이션, API §5)는 내부 결과를 다음과 같이 바꾼다. 분석 대기와 데이터 변경은 서로 다른 상태로 표시한다.
  | 내부 결과 | 공개 응답 | 뜻 |
  |---|---|---|
  | `Unavailable(ANALYSIS_PENDING)` (D9) | `503 ANALYSIS_IN_PROGRESS` | 같은 사용자의 분류·이상 판정이 아직 끝나지 않음. 장애가 아니다 |
  | `Unavailable(DATA_CHANGED)` (D10), 런웨이 계열의 프로필 버전·기준일 불일치(아래 "공개 조회 정합성") | `409 DATA_CHANGED` | 계산 중 데이터가 바뀜. 다시 조회하면 된다 |
  | 1~3단계 모두 불가 (4단계) | 기존 `503 ANALYTICS_UNAVAILABLE` 유지 | 방어적 경로. 위 항목대로 현재 구조에서는 도달하지 않으며, 도달 경로가 구현·검증되었다고 보지 않는다 |
  - `Retry-After` 헤더는 보내지 않는다. 분석 완료 시각을 보장할 수 없기 때문이다. 클라이언트(P7) 재조회는 무한 반복하지 않고 횟수 상한과 지연을 둔다(API §5.0).
  - relay(`app.outbox.relay`)가 꺼진 환경(base·local·test 기본값)에서는 `PENDING` 분류·이상 판정 이벤트가 처리되지 않으므로 `503 ANALYSIS_IN_PROGRESS`가 계속될 수 있다. 개발·수동 검증 때 이 점을 확인한다(API §5.0).
- **공개 조회 정합성과 재시도 (2026-12-01 P6-0 승인)**
  - 예측 결과의 기준 시점은 `ForecastProvider`의 **마지막 정합성 확인 시점 T1**이다(ANALYTICS는 HTTP 뒤 재확인 읽기, 폴백은 폴백 읽기 트랜잭션). 결과는 T1 시점의 데이터와 일관되며, 응답 시점까지의 최신성은 보장하지 않는다.
  - 런웨이·런웨이 시뮬레이션·소득 시뮬레이션의 흐름: ① 활성 DB 트랜잭션 없이 `ForecastProvider` 호출 → ② 짧은 읽기 전용 트랜잭션에서 프로필 조회 → ③ 프로필 `version`과 결과의 현재 버전(`currentVersions.profile`) 비교 → ④ 프로필 `balance_as_of`와 결과의 요청 기준일 비교 → ⑤ 둘 다 같으면 계산 → 다르면 `409 DATA_CHANGED`. 서비스에 `@Transactional`을 두지 않는다.
  - 프로필 `version`은 프로필의 어떤 값이든 실제로 바뀔 때만 오르므로(§4, 같은 값 `PUT`은 버전 불변) 버전이 같으면 잔액·기준일·급여·목표 저축이 모두 같다.
  - `ForecastProvider` 반환 뒤에 생긴 원장·분류·이상 판정 변경, 새 이벤트, 정합성 상태 변경은 오류로 처리하지 않는다. T1 기준의 일관된 결과이며 이후 상태는 "더 새로운 데이터"다.
  - SNAPSHOT 폴백에서 스냅샷이 만들어진 버전(`dataVersions`)이 현재 버전보다 낮은 것은 허용된 `degraded` 상태다. 정합성 비교는 결과의 현재 버전(`currentVersions`)으로 하고 `dataVersions`로 하지 않는다.
  - 상위 서비스에서 `ForecastProvider`를 다시 부르는 추가 재시도는 두지 않는다. Provider 내부 재계산 최대 1회(D10)와 HTTP 재시도(§1.3)는 그대로이므로 공개 조회 1건당 HTTP는 **최대 4회**다. 기존 타임아웃·재시도 설정으로 계산한 최악 시간은 약 18초이며 **실측값이나 엄격한 상한이 아닌 추정치**다(DB·기타 처리 시간 별도). `AnalyticsClient`와 서킷 설정은 바꾸지 않는다.
## 2. 데이터 수집 및 전처리 (`TransactionIngestionAdapter`)
### 2.1 입력 소스
- `TransactionIngestionAdapter` 인터페이스 아래에 소스별 구현체를 둔다.
  - `KaggleSampleCsvAdapter`: `personal_transactions.csv`(DATASET.md의 D1) 전용 (`Date`, `Description`, `Amount`, `Transaction Type`, `Category`, `Account Name`). 금액은 USD로 보고 환율을 적용한다(USD는 원본에 통화 표기가 없어 미확인인 상태의 프로젝트 학습·평가 가정, DATASET §1·§2.8).
  - `DomesticCardCsvAdapter`: 국내 카드사 이용내역 CSV 1종 이상 (컬럼 매핑과 카테고리 매핑 테이블 포함)
    - **MVP 구현 형식 (2026-11-25 승인, D2)**: 실제 카드사의 공식 규격이 아니라 **이 프로젝트가 정의한 가상의 테스트용 표준 형식** `SOLO-CARD-V1`이다. 실제 카드사 형식은 구현체를 추가해 지원한다.
      - 헤더(순서·이름 고정): `이용일자,카드명,가맹점명,이용금액,업종,취소여부`
      - 인코딩: UTF-8, UTF-8 BOM, CP949. 판별 순서: BOM이 있으면 UTF-8 → 엄격한 UTF-8 디코딩 성공 시 UTF-8 → 엄격한 CP949 디코딩 성공 시 CP949 → 모두 실패하면 `400 INVALID_FILE_FORMAT`.
      - `이용일자`: `yyyy-MM-dd` 또는 `yyyy.MM.dd`. `카드명` → `account_name`, `가맹점명` → `description`, 금액은 원화 정수(천 단위 쉼표 허용, 앞에 `-` 허용, 0 불가).
      - `업종` → 표준 카테고리는 버전 관리하는 명시적 매핑표(`DomesticCategoryMapping` v1)로만 변환한다. 매핑표에 없는 업종은 추정하지 않고 행 실패(`UNKNOWN_CATEGORY`).
      - `취소여부`(`Y`/`N`, 대소문자 무시)와 금액 부호: `N` + 양수 → 일반 결제, `Y` + 음수 또는 양수 → 취소 행(금액은 절댓값), `N` + 음수 → 행 실패(`CANCEL_FLAG_CONFLICT`), 그 밖의 값 → 행 실패(`INVALID_CANCEL_FLAG`). 카드 이용내역이므로 모든 행은 `EXPENSE`다.
- DATASET.md의 D2·D3·D4는 서비스에 적재하지 않는다. Python 오프라인 분석에서만 사용한다(D2는 생성·수집 방식 미확인(데이터 특성상 합성 데이터일 가능성이 높다는 추정, DATASET §1·§2.2), D3는 통화 미확인·개인정보 포함, D4는 D1 중복).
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
- **시뮬레이션 잔액** (2026-12-01 P6-0 결정 ⑤ 사용자 승인, §3.D):
  | 대상 | 규칙 | 이유 |
  |---|---|---|
  | 런웨이 시뮬레이션 내부 잔액 | 반올림 없이 `BigDecimal`로 정확히 누적 (정수 금액 + 소수 2자리 일평균이라 항상 소수 2자리 이하) | 매일 원 단위로 올리면 60개월 동안 편향이 쌓인다(일평균 30,000.01원이면 약 1,808원) |
  | 응답의 원 단위 잔액(`minBalance`, `monthlyBalances[].endBalance`) | `DOWN` (0 방향 버림, `MoneyRounding.SIMULATED_BALANCE_DISPLAY`, AGENTS §3) | 표시 전용. 판정에 쓰지 않는다 |
  - 부족·소진·회복 판정과 최저 잔액 비교는 **반올림 전 내부 값**으로 한다. 내부 잔액이 −0.40원이면 부족이지만 표시값은 `0`이 될 수 있다(0원도 부족이므로 뜻은 맞다).
  - `long_term_monthly_expense`(올림)와 `runway_months`(소수 첫째 자리 버림) 규칙은 바뀌지 않는다.
  - **범위 검사**(G4): 입력 금액(필드별 하한·상한, API §1.2), 예측에서 받은 금액, 시뮬레이션의 **각 금액 반영 직후**(변동비 차감, 고정비 항목별 차감, 급여 가산)의 정확한 내부 잔액, 순현금흐름·환산 월급 등 계산 결과, 응답 값이 모두 `±(2^53 − 1)` 안이어야 한다. 표시 반올림 뒤의 값이 아니라 **정확한 값**으로 검사하므로 표시 반올림으로 범위 초과를 숨기지 않는다. 벗어나면 그 시점에서 계산을 멈추고 `422 AMOUNT_OUT_OF_RANGE`.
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
  1. 첫 문장으로 키를 위 만료 정책의 UPSERT(`INSERT ... ON CONFLICT (user_id, idem_key) DO UPDATE ... WHERE idempotency_keys.expires_at <= :now`)로 선점한다. 처음 보는 키는 INSERT, 만료된 키는 새 요청으로 바뀌어 1건이고, 만료되지 않은 같은 키가 있으면 0건이다. 같은 키로 동시에 들어온 다른 요청은 PostgreSQL이 앞 트랜잭션이 끝날 때까지 기다리게 한다(PostgreSQL 16에서 확인). (2026-12-01 문구 정리 R2: 동작은 2026-11-24 만료 정책 그대로, `IdempotencyStore.tryAcquire`)
  2. 선점 1건 → 비즈니스 데이터 저장(업로드는 `import_batches` 접수, 수동 등록은 거래 저장) → 응답을 키 행에 기록 → 커밋.
  3. 선점 0건(만료되지 않은 기존 키) → 롤백 후 기존 키 조회. 같은 요청이면 저장된 응답(같은 상태 코드)을 반환하고, 다른 요청이면 `409 IDEMPOTENCY_KEY_REUSED`.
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
2. 트랜잭션을 열고 **잠금 순서(§3.0)에 따라** ⓪ `import_batches` 행을 `FOR UPDATE`로 읽어 `claim_token`이 내 것인지 확인한다. 아니면 바로 롤백한다(선점을 잃음, 버전 변화 없음). ① 그다음 `users` 행을 `FOR NO KEY UPDATE`로 잠근다(§3.0 잠금 표, `UserRepository.lockForLedgerUpdate`, 2026-11-25 `FOR UPDATE`에서 변경, 2026-12-01 문구 정리 R1). 버전은 아직 올리지 않는다.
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
  - **접수 중 파일 보호** (2026-11-30 P5 5-8 보완 A): 업로드 요청은 파일을 만들기 전에 서버 이름을 예약하고(같은 JVM 메모리 예약 + 옆 파일 `{이름}.lock`의 OS 배타 잠금), 접수 트랜잭션이 커밋·롤백되고 자기 파일 정리까지 끝난 뒤에 푼다. 정리 배치는 예약된 파일을 경과 시간·DB 상태와 상관없이 건너뛰고, 예약이 없음을 확인한 보유권을 쥔 채로 소유 import를 다시 조회하고 지운다. 그래서 파일 쓰기·DB 등록이 하루 넘게 걸려도, 커밋과 정리가 겹쳐도 접수 중인 파일은 지워지지 않는다. 1일 기준은 접수가 끝났는데 import가 없는 파일(롤백 후 자기 삭제 실패, 서버 종료로 남은 파일)에만 적용된다. 잠금 없이 남은 `.lock` 파일은 보호 근거가 아니며 데이터 파일을 지울 때 함께 지운다(데이터 파일 없이 남은 `.lock`은 지우지 않는다). 검사 상한보다 파일이 많으면 이름순 목록을 실행 날짜로 정한 위치부터 돈다. 신뢰된 로컬 저장소만 지원 범위다(Windows의 확인·삭제 사이 경로 교체, 외부 프로세스의 잠금 파일 조작, 공유 파일시스템은 보장하지 않는다).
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
  4. 아웃박스에 파이프라인 시작 이벤트를 기록한다: 수정·삭제 모두 `ClassificationRequested`(§3.0. 삭제는 2026-11-26 P5 N1·D5로 변경: 삭제된 거래가 이웃 거래의 반복 결제 근거였을 수 있다). 페이로드에 바뀐 (카테고리, 날짜)(`affected`)와 분류 영향 키 (정규화 가맹점, 날짜)(`classification_affected`)를 수정 전·후(삭제는 삭제 전) 중 분류 대상이었던 쪽 모두 넣어 재분류(§3.A)·이상 판정(§3.C) 영향 범위를 계산하게 한다.
- 이미 만든 알림은 지우지 않는다. 알림이 가리키는 거래가 삭제됐으면 알림 조회 응답에 `transactionDeleted = true`를 준다.
  - 거래 현재 상태 (2026-12-03 P6-7d 개선 WU-D, 결정 D7): 알림 조회 응답의 `transactionState`는 연결 거래의 조회 시점 상태다 — 삭제(`deleted_at`) → `DELETED`, 아니면 취소 매칭(`exclusion_reason = REFUND_MATCHED`) → `REFUNDED`, 아니면 `ACTIVE`(우선순위 DELETED > REFUNDED > ACTIVE). 거래가 연결되지 않은 알림은 `null`. 알림 행·문구·payload는 생성 당시 기록이며 상태 변화로 수정·재생성하지 않는다(상태 열 없음). 이상 지출 알림의 공개 payload `category`는 저장 payload 값(생성 당시 카테고리, 없으면 `null`)이고 현재 거래 카테고리로 덮지 않는다(API §6).
  - 저장 데이터 정합성 오류 (2026-12-02 P6-5 사용자 승인): 이상 지출 알림인데 연결 거래가 없거나 다른 사용자의 거래에 연결된 행, 예산 초과 알림인데 거래가 연결된 행은 정상 생성 경로에서 생기지 않는 데이터 오류로 보고 알림 조회를 `500 INTERNAL_ERROR`로 끝낸다. 예산 초과 알림의 정상 `transactionDeleted = null`과 구분하고, 다른 사용자 거래의 정보·삭제 상태를 공개하지 않는다(API §6).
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
| `ClassificationRequested` | CLASSIFY | 새로 들어오거나 바뀐 거래 + 같은 정규화 가맹점의 그 달·이후 2개월 거래(§3.A 재분류 범위) | 분류가 바뀐 행이 있으면 `ledger_version` +1(이벤트당 1회) | `AnomalyCheckRequested` 기록(결과가 같거나 대상이 없어도). 대상 = 이 이벤트의 대상 + 분류가 바뀐 거래의 영향 범위(§3.C) |
| `AnomalyCheckRequested` | ANOMALY | 이벤트의 거래 + 영향 키의 재판정 범위(§3.C) + CSV면 그 import의 행 | 판정 필드(`is_anomaly`·`anomaly_reason`·`anomaly_score`)가 바뀐 행이 있으면 `analysis_version` +1(이벤트당 1회, 2026-11-26 P5 K1). `ledger_version`·프로필 버전은 그대로 | 새 이상 지출 알림을 `alerts`에 직접 INSERT, `ForecastRequested` 기록(결과가 같거나 대상이 없어도) |
| `ForecastRequested` | FORECAST | 사용자 | 없음 | 현재 상태 기준 이상 지출 알림 보강, 정상 예측이면 스냅샷 upsert·일일 예산 알림 확인. 다음 단계 없음 (2026-11-27 P5 5-6) |

- **다음 단계는 결과가 바뀌지 않았어도 항상 기록한다.** 그래서 한 변경에 대한 분석은 언제나 분류 → 이상 판정 → 예측 순서로 진행되고, 분류가 끝나기 전에 이상 판정이나 예측이 시작되지 않는다.
- v4.5는 CSV 적재 트랜잭션이 분류·이상 판정·스냅샷 이벤트를 한꺼번에 기록했다. 아웃박스 릴레이가 여러 개면 분류가 끝나기 전에 이상 판정과 예측이 돌아, 미분류 거래로 계산한 중간 결과가 먼저 저장될 수 있었다.
- **변경이 파이프라인을 시작하는 지점**
  | 변경 (원장·프로필 변경 트랜잭션) | 버전 | 기록하는 이벤트 |
  |---|---|---|
  | CSV 적재: 새 거래가 있거나, 환불 매칭이 생기거나, 수집 기간이 넓어졌을 때 | `ledger_version` +1 | `ClassificationRequested` (새 거래), 환불·수집 기간 변화의 영향 범위는 페이로드에 함께 넣어 다음 단계로 넘긴다 |
  | CSV 적재: 전부 중복이고 수집 기간도 그대로일 때 | 없음 | 없음 |
  | 수동 등록·수정 | `ledger_version` +1 | `ClassificationRequested` |
  | 수동 삭제 | `ledger_version` +1 | `ClassificationRequested` (이웃 거래 재분류 + 영향 범위, 2026-11-26 P5 N1. 그 전에 기록된 `AnomalyCheckRequested` 삭제 이벤트는 분류를 거치지 않는다) |
  | 사용자 분류 확정 | `ledger_version` +1 | `AnomalyCheckRequested` (영향 범위) |
  | 프로필 최초 생성, 실제 값이 바뀐 수정 | 프로필 `version` +1 | `ForecastRequested` |
  | 스냅샷 저장, 알림 생성, 알림 읽음 | 없음 | 없음 |
- "수집 기간이 넓어졌다" = 새 import의 `[period_start, period_end]`가 기존 수집 기간(SCHEMA §3의 합집합)에 다 들어가지 않는다. 관측 일수(§3.B)가 바뀌어 예측 입력이 달라진다.
- **무한 반복이 생기지 않는 이유**: 파이프라인은 세 단계 일직선이고 거꾸로 가지 않는다. 각 단계는 다음 단계 하나만 기록하고, `FORECAST`는 아무것도 기록하지 않는다. 버전 불일치 재시도는 단계마다 최대 5회다.
- 이상 판정 결과를 원장 버전과 분리한 이유: 판정 결과를 저장할 때마다 원장 버전이 오르면, 같은 원장으로 계산 중이던 다른 판정이 모두 버려지고 다시 예약되는 연쇄가 생긴다. 판정은 금액·분류(원장)만 근거로 하므로 원장 버전으로 검증하면 충분하다.
- 예측은 이상 지출을 평균에서 빼므로(§3.B) 이상 판정 결과에도 의존한다. 그래서 스냅샷은 `analysis_version`까지 확인한다.
- **같은 사용자의 이벤트는 되도록 하나씩 처리한다.** 릴레이는 선점할 때 같은 사용자의 유효한 `PROCESSING` 이벤트가 있으면 그 사용자의 이벤트를 건너뛴다(SCHEMA §7). 2026-11-26(P5 K1·K2)부터 처리 직전에 1건씩 선점하고 선점 트랜잭션을 전역 advisory lock으로 줄 세우므로 **같은 사용자의 유효한 `PROCESSING`은 최대 1건**이다. 다만 선점이 만료된 이전 작업자의 외부 작업은 계속 돌고 있을 수 있어(at-least-once), 외부 작업이 절대 겹치지 않는다는 뜻은 아니다. 결과 반영은 토큰 확인으로 한 번만 된다. 서로 다른 파이프라인 사이의 처리 순서는 여전히 **최선 노력**이다.
  - 버전 확인은 **오래된 결과가 최신 결과를 덮어쓰는 것**을 막는다. **앞 단계가 모두 끝났음**은 보장하지 않는다. 예: 프로필 수정으로 시작된 예측이, 다른 파이프라인의 분류가 아직 끝나지 않은 원장으로 계산될 수 있다. 이때 결과는 저장되지만(버전이 같음), 그 분류 파이프라인이 끝에서 예측을 다시 실행하므로 최종 상태는 맞다.
  - 남는 위험은 **중간 상태의 예산 알림**이다. 구현 후 동시성 통합 테스트(AGENTS.md §9.3)로 실제로 생기는지 확인한다.
  - **보강안 → 적용** (2026-11-27 P5 5-6 F4): `FORECAST` 단계를 시작할 때(prepare) 같은 사용자의 `ClassificationRequested`·`AnomalyCheckRequested`가 `PENDING`(`next_retry_at`이 미래여도) 또는 `PROCESSING`이면 HTTP 없이 건너뛰고 `PUBLISHED`로 끝낸다(retry_count를 쓰지 않음). 저장 때(apply)도 users 잠금을 잡은 뒤 같은 조건을 다시 확인해, 새로 생겼으면 결과를 버린다(스냅샷·예산 알림 없음). 그 파이프라인이 끝에서 `ForecastRequested`를 기록하므로 결과가 사라지지 않는다. FORECAST 이벤트와 `DEAD`는 조건에 넣지 않는다: DEAD를 넣으면 복구 전까지 예측이 영원히 막힌다. 그래서 **미해결 DEAD 분석 이벤트가 있으면 최신 예측이 그 분석을 반영한다고 보장하지 않으며**, 이미 복구된 DEAD와 미해결 DEAD는 지금 구조로 구분할 수 없다(5-8 복구 계보에서 보강, 분석 업무를 복구한 뒤 FORECAST까지 이어져야 한다).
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
- 스냅샷 upsert에는 2차 안전장치로 세 버전을 **각각** 비교하는 `WHERE EXCLUDED.ledger_version >= s.ledger_version AND EXCLUDED.analysis_version >= s.analysis_version AND EXCLUDED.profile_version >= s.profile_version`을 둔다(사전식 튜플 비교가 아님, 2026-11-27 P5 5-6 F5). 막히면 결과를 버리고 예산 알림도 만들지 않는다.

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
- **(PX, 2026-12-09 X0 반영, X1·X3~X7 구현 완료)** 계정·역할 트랜잭션(비밀번호 변경·재설정, 모든 기기 로그아웃, 이메일 인증, 계정 토큰 발급, 역할 변경)은 위 순서를 그대로 따른다. 역할 변경과 최초 관리자 지정만 ⓪ 앞에 역할 advisory 잠금 단계를 두고(⓪ 앞단계 → ① `users` `FOR NO KEY UPDATE` → ④ 감사 기록), 이 트랜잭션들은 `SET LOCAL lock_timeout`으로 CSV 적재 중 무제한 대기를 막는다(§10.5·§10.8, AGENTS §2). `token_version`은 위 분석 버전이 아니며 이벤트를 만들지 않는다(§10.1).

**프로필 등록 전** (회원가입 직후에는 `financial_profiles`가 없다)
| 기능 | 프로필이 없을 때 |
|---|---|
| CSV 업로드, 수동 등록·수정·삭제, 거래 목록 조회 | 허용 |
| 분류, 이상 판정 (거래 단위 분석) | 그대로 실행 (기준일과 무관) |
| 예측, 런웨이, 소득 시뮬레이션 조회 | `422 PROFILE_REQUIRED` — Vue는 프로필 입력 화면으로 안내 |
| `FORECAST` 단계 (스냅샷, 일일 예산 알림), 이상 지출 알림 생성 | 하지 않는다 (기준일이 없음). `ForecastRequested`는 할 일 없이 `PUBLISHED`로 처리 |
| 프로필 최초 등록 | 프로필 저장 트랜잭션에서 [`as_of_date` − 6일, `as_of_date`]의 기존 이상 지출 중 알림이 없는 것을 보강(끝나지 않은 분석 단계가 없을 때만, HTTP 없음) → `ForecastRequested` → 스냅샷 생성·예산 초과 알림 확인. 기준일(`balance_as_of`)을 바꿀 때도 같은 보강을 한다(과거·미래 모두, 기존 알림은 지우거나 바꾸지 않음). FORECAST 저장 단계도 현재 상태로 같은 보강을 한다(예측 결과와 무관) (2026-11-27 P5 5-6 F8·F10) |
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
- **분류 적격과 이력** (2026-11-26 P5 N6·D7): 적격 = 지출·일반 거래(취소 행 아님)·카드대금 아님·삭제 안 됨. 환불 매칭된 원거래(`REFUND_MATCHED`, 분류값 유지)도 적격이다. Analytics에 보내는 **대상**은 적격 거래 중 사용자 확정을 뺀 것이고, **이력**은 적격 거래 전체(사용자 확정·미분류 포함)다. 대상마다 같은 정규화 가맹점의 **그 달과 직전 2개월**(직전 2개월 1일 ~ 그 달 말일) 거래가 이력으로 필요하다(같은 달의 다른 거래 포함). 위 판정 규칙은 분류값·확정 여부를 보지 않으므로 사용자 확정 거래도 반복 근거가 된다.
- **재분류 범위** (2026-11-26 P5 Q7·D7): 판정이 같은 가맹점의 그 달·직전 2개월에만 의존하므로, (정규화 가맹점 d, 달 m)의 거래가 생기거나 바뀌거나 없어지면 **같은 d의 m, m+1, m+2 달 적격 거래**를 다시 분류한다(사용자 확정 제외, 연도 경계 포함). 수정은 변경 전·후 (d, m)을, 삭제는 삭제 전 (d, m)을 모두 본다. 분류 확정은 다른 거래의 판정 근거를 바꾸지 않으므로 재분류하지 않는다(`AnomalyCheckRequested` 유지). 정규화 값이 같은 description 변경은 이웃 분류에 영향이 없지만 원장 변경 이벤트는 그대로 기록한다. CSV는 그 import가 실제로 넣은 행(`import_id`)과 그 이웃이 대상이다. 영향 키가 없는 P2 형식 수동 이벤트는 `affected` 날짜의 달부터 3개월의 사용자 적격 거래를 가맹점과 관계없이 다시 분류한다.
- **결과 저장** (2026-11-26 P5 D3): 유형·사유·`billing_day` 중 하나라도 저장값과 다르면 그 행을 `WHERE version = :version AND is_user_overridden = FALSE`로 바꾸고 거래 `version` +1, 바뀐 행이 있으면 `ledger_version`을 이벤트당 1회 +1 한다. 같으면 바꾸지 않는다. `VARIABLE`이 아니게 되면 같은 UPDATE에서 `is_anomaly = false`, `anomaly_reason`·`anomaly_score = NULL`(§3.C). `analysis_version`·프로필 버전은 바꾸지 않는다(예측 스냅샷은 `ledger_version`으로 오래된 결과를 막는다). 저장 직전 `ledger_version`과 대상 거래의 version·적격·삭제·확정 여부가 prepare 때와 하나라도 다르면 결과 전체를 버리고 재예약한다(부분 저장 없음). 한 요청에 다 넣을 수 없으면 (가맹점, 대상 달) 단위로 나누고 각 대상의 창을 빠짐없이 넣으며, 창 하나가 요청 한도보다 크면 잘라내지 않고 실패로 처리한다.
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
  - Core가 PostgreSQL 다중 범위(`range_agg`, `datemultirange`)로 계산한다(SCHEMA §3). Analytics에는 계산된 `observed_days`와 `basis_calendar_days`를 보낸다(수집 기간 목록 필드는 없다, P4 C3·API §7.3).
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
- **재판정 대상 (영향 범위)** — 어떤 거래 X의 기준 분포는 "같은 카테고리, X 이전 12개월의 변동비 거래"다. 그래서 **(카테고리 c, 날짜 d)의 변동비 집합이 바뀌면**, c 카테고리에서 거래일이 **[d + 1일, upper(d)]**인 변동비 거래의 기준 분포가 바뀐다. upper(d)는 d가 월말이면 12개월 뒤 달의 말일, 아니면 d + 12개월이다(12개월 전 날짜의 말일 맞춤 A5와 정확히 맞는 경계, 2026-11-26 P5 K12). 예: 2019-02-28 → 2020-02-29(2020-02-29의 기준 분포는 2019-02-28부터), 2020-02-29 → 2021-02-28, 2019-01-30 → 2020-01-30. 같은 날짜의 다른 거래는 같은 날 제외 규칙 때문에 영향을 받지 않는다.
  - 기준 분포를 바꾸는 변경(모두 원장 변경, §3.0 표):
    | 변경 | 바뀐 (카테고리, 날짜) |
    |---|---|
    | CSV 적재 | 새로 들어간 변동비 행 각각 |
    | 수동 등록 / 삭제 | 그 거래 |
    | 수동 수정 | 수정 **전**과 **후**의 (카테고리, 거래일) 둘 다 |
    | 환불 매칭 (원거래 집계 제외) | 원거래 |
    | 분류 변경 (자동·사용자, `VARIABLE` ↔ `FIXED`/`UNCLASSIFIED`) | 그 거래 |
  - 원장 변경 트랜잭션(과 CLASSIFY)은 이벤트 페이로드에 **영향 키** `affected[{category, date}]`와 거래 id(`transaction_ids`)만 넣는다. ANOMALY 단계가 prepare 스냅샷에서 대상을 정한다(2026-11-26 P5 5-5): ① `transaction_ids` 중 지금 판정 대상인 거래 ② CSV면 그 import가 넣은 판정 대상 행(`user_id + import_id`, 이 행들의 (카테고리, 날짜)도 영향 키) ③ 영향 키마다 [d + 1일, upper(d)]의 같은 카테고리 판정 대상 거래. 영향 구간은 카테고리별로 겹치거나 맞닿으면 합치고, 떨어진 구간은 따로 둔다(사이 기간은 재판정하지 않는다). 대상 id는 중복 없이 한 번만 판정한다. 최근 7일 알림 범위로 재판정 범위를 줄이지 않는다.
  - 판정 대상과 기준 분포 적격: `tx_type = EXPENSE`, `entry_kind = NORMAL`, `is_excluded = false`(카드대금·삭제·취소 행·환불 매칭 원거래 제외), `expense_type = VARIABLE`. 사용자 확정 VARIABLE과 과거 이상 지출은 포함한다. 분류(§3.A)의 이력 적격(환불 원거래·FIXED·미분류 포함)과 다르다.
  - 이상 판정 결과 변경 자체는 기준 분포 선정에 쓰이지 않으므로(과거 이상치도 포함) 재판정 이벤트를 만들지 않는다.
  - v4.4의 "새 import의 시작일이 기존 최소 거래일보다 앞설 때만" 조건은 빠진 중간 기간(예: 1~6월 데이터에 3월분 추가)을 채우는 경우를 놓쳤다. 3월이 바뀌면 4~6월 거래의 기준 분포가 바뀌는데, 시작일(3월)이 최소 거래일(1월)보다 늦어 재판정하지 않았다.
- **판정 결과를 바로 정하는 경우** (Analytics 호출 없이 Core가 같은 트랜잭션에서 처리):
  - `expense_type`이 `VARIABLE`이 아니게 되면 `is_anomaly = false`, `anomaly_reason = NULL`.
  - 환불·삭제로 집계 제외되면 `is_anomaly = false`(§2.2, §2.7).
- 재판정으로 결과가 바뀌어도 이미 만든 알림은 지우지 않는다.
- **알림 범위**: 새로 이상 지출이 된 거래(이번 저장에서 `is_anomaly` false → true) 중 거래일이 **[`as_of_date` − 6일, `as_of_date`]**(양 끝 포함, 7개 달력 날짜, `as_of_date` = 프로필 `balance_as_of`, 오늘 날짜가 아님) 안인 것만 알림을 만든다. 프로필이 없으면 만들지 않는다. 점수만 바뀐 경우, 이상 → 정상, 표본 부족·분산 0·`BASELINE_TOO_LARGE`는 알림이 없다. 다시 이상이 되어도 거래당 1건이다(`uq_alert_anomaly_tx`, `ON CONFLICT DO NOTHING`). 메시지는 고정 문구 `이상 지출이 감지되었습니다: {category} {amount}원`이고 거래 설명은 넣지 않는다. `payload = {transaction_id, transacted_on, category, amount_krw, anomaly_score}`, `alert_date` = 거래일(2026-11-26 P5 K9). 프로필 기준일이 바뀔 때 기존 이상 지출의 알림을 다시 확인할지는 5-6에서 정한다(K10). 그보다 오래된 거래는 판정 결과만 저장한다. 2년치 과거 파일을 올렸을 때 알림이 수십 건 쏟아지는 것을 막기 위해서다.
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
  1. 앞 단계(분류 단계 저장, 사용자 분류 확정)가 아웃박스에 `AnomalyCheckRequested` 이벤트를 기록한다. 수동 삭제는 5-4부터 `ClassificationRequested`이고, 그 전에 기록된 삭제 이벤트(`trigger = MANUAL_DELETED`)는 레거시로 그대로 처리한다(빠진 이웃 재분류는 5-8에서 구현하지 않았고 보류 과제로 남아 있다, 2026-12-01 문구 정리 R3).
  2. **선점**: 릴레이(폴링, 5초 간격)가 polling 한 번에 최대 10건을 처리하되, **처리 직전에 1건씩** 짧은 트랜잭션으로 `PROCESSING`(`claim_token`, `locked_until = :now + 120초`, 시각은 앱 `Clock`)으로 바꾸고 커밋한다(2026-11-26 P5 K1). 선점 경쟁은 전역 advisory lock으로 막고, 긴 처리는 토큰 조건의 연장(최대 선점 시각 + 15분, 잠정값)으로 늘린다. 세부 SQL은 SCHEMA §7.
  3. **외부 호출**: 트랜잭션 밖에서 Analytics 탐지 API를 호출한다.
  4. **결과 저장**: 짧은 트랜잭션에서 잠금 순서(§3.0)대로 ⓪ 아웃박스 행의 `claim_token`을 `FOR UPDATE`로 확인하고(불일치면 바로 롤백) ① `users`를 잠가 버전을 비교한 뒤, `is_anomaly`, `anomaly_score`, `anomaly_reason`을 갱신한다. 대상 거래의 존재·소유·`version`·적격 여부를 다시 확인하고 하나라도 다르면 결과 전체를 버리고 재예약한다(부분 저장 없음). 판정 필드가 저장값과 다른 행만 쓰고(점수는 값 비교) 그 행의 `version` +1, `anomaly_checked_at = 저장 시각`. 같으면 쓰지 않는다: `anomaly_checked_at`은 마지막 실행 시각이 아니라 **마지막으로 판정 결과가 바뀐 시각**이다(2026-11-26 P5 K2). 거래를 바꾸는 모든 경로가 `users`를 먼저 같은 강도로 잠그므로 대상 거래 행은 `FOR UPDATE`로 다시 잠그지 않고 UPDATE 조건(`user_id`·`version`·적격)으로 다시 검사한다(P5 K8). 응답의 `sample_size`가 Core가 같은 스냅샷에서 센 기준 분포 건수와 다르면 계약 위반으로 즉시 `DEAD`(`CONTRACT_VIOLATION:ANOMALY_SAMPLE_MISMATCH`, 저장 0건, P5 K7). 같은 트랜잭션에서 알림 대상(§3.C 알림 범위, 프로필 있음)이면 `alerts`에 직접 INSERT하고(`uq_alert_anomaly_tx`가 중복을 막는다), `ForecastRequested`를 기록하고, 원래 이벤트를 `PUBLISHED`로 바꾼다.
  5. 별도의 알림 이벤트·컨슈머는 두지 않는다. 판정 저장과 알림 생성이 한 트랜잭션이라 판정이 버려지면 알림도 생기지 않는다.
- **복구**: 릴레이가 2~3단계에서 죽으면 이벤트는 `PROCESSING`으로 남고, 120초 후(`locked_until <= now`) 선점이 만료되어 다른 릴레이가 다시 가져간다. 다시 가져갈 때 실패 1회로 센다(`retry_count + 1`, 5회째면 처리하지 않고 `DEAD`·`LEASE_EXPIRED_LIMIT`, 2026-11-26 P5 K9). 처리 직전에 선점하므로 기다리기만 한 이벤트는 실패 횟수를 잃지 않는다.
- 전달 보장은 at-least-once다. Analytics 호출은 같은 이벤트에 대해 두 번 일어날 수 있지만(Analytics는 상태가 없어 문제없음), 결과 저장은 토큰 확인 때문에 한 번만 된다.
- 실패하면 `retry_count + 1`, 지수 백오프(n번째 실패 후 `min(10초 × 2^(n−1), 600초)`) 후 `PENDING`으로 돌린다. 5번째 실패에서 `DEAD`로 표시하고 운영 로그를 남긴다. 다시 해도 같은 결과인 오류(400, 응답 계약 위반, Core 호출 방법 오류, `FORECAST_OUT_OF_RANGE`, 재예약 한도 초과, 손상된 업무 페이로드 `PAYLOAD_INVALID`, 필요한 입력을 자르지 않고는 한도에 맞출 수 없는 `INPUT_TOO_LARGE`)는 즉시 `DEAD`다(앞의 둘은 2026-11-26 P5 K3, 분류·이상 판정 공통, 자동 복구 대상 아님). 대상 하나의 기준 분포가 5,000건을 넘는 것은 이벤트 실패가 아니라 그 거래의 판정 결과(`BASELINE_TOO_LARGE`)다. 재예약 한도 초과(`VERSION_MISMATCH_LIMIT`)는 장애가 아니므로 `retry_count`를 올리지 않는다(2026-11-26 P5 D2). **서킷 OPEN으로 HTTP를 보내지 않은 경우는 실패가 아니다**: 횟수를 그대로 두고 30초 + 지터 0~5초 뒤로 반납한다(실제 HTTP 실패 뒤 차단이면 그 실패로 1회). 오류 코드·메타데이터 규칙과 재예약·복구 메타데이터(`_relay`)는 SCHEMA §7 (2026-11-26 P5 Q4·Q5·Q6·K5·K7·K11).
- **DEAD 자동 복구** (2026-11-27 P5 5-8 M1~M5·N1·N2 사용자 승인, 상태 저장 SCHEMA §7.1 `outbox_recoveries`): relay의 재시도·`retry_count`·DEAD 전환은 그대로이고, 복구 스윕(10분)이 따로 처리한다. HTTP를 부르지 않고 이벤트만 만들며 실제 분석은 relay가 한다.
  - 대상: `last_error` 코드가 `autoRecoverable`이고 5-8 정책이 막지 않는 것. 연결 실패·타임아웃·5xx·DB 오류·재예약 한도·선점 만료 계열은 자동, `USAGE_NOT_CONFIGURED`는 필수 설정이 갖춰질 때까지 보류, `UNAUTHORIZED`·`autoRecoverable = false`·알 수 없는 코드는 수동(MANUAL). 같은 JVM의 서킷이 OPEN이면 보류한다(HTTP health 호출 없음, 다른 인스턴스 서킷은 모름). 보류는 시도 횟수를 쓰지 않는다.
  - **실제 실패 단계부터** 다시 한다: DEAD 이벤트와 같은 종류의 이벤트를 원래 업무 payload 그대로(현재 원장을 다시 읽는 처리기 계약, 영향 범위를 줄이지 않음) 만들고 `_relay.recovery`에 root·`recovery_of`·`attempt`를 넣는다. 후속 단계가 다시 DEAD여도 새 root를 만들지 않고 같은 root의 시도를 쓴다.
  - root당 자동 복구 최대 3회: 1차 = 최초 DEAD(`dead_at`, V5 전 DEAD는 최초 발견 시각) + 1시간, 2차 = 직전 실제 재실패 + 6시간, 3차 = + 24시간, 그 뒤 EXHAUSTED. 시도 증가와 복구 이벤트 INSERT는 한 트랜잭션(조건부 UPDATE)이다.
  - **원래 단계 복구와 후속 완료를 나눈다**: 최초 실패 단계가 실제로 결과를 반영하면 `root_recovered_at`(변경 0건도 성공, 후속 실패가 지우지 않음). 전체 종료는 체인의 FORECAST 결과로 정한다: 스냅샷 저장 = COMPLETED/SAVED, 프로필 없음·관측 부족(Python 422 포함) = COMPLETED/NOT_APPLICABLE(저장 성공이 아니다, root가 FORECAST면 `root_recovered_at`은 비어 있다), 분석 대기로 건너뛰거나 결과를 버림 = AWAITING_FORECAST. 결과 기록은 relay 저장 트랜잭션 안에서 업무 변경·후속 이벤트·PUBLISHED와 함께 커밋·롤백된다(선점을 잃으면 기록도 사라진다). 계보가 맞지 않으면(행 없음·활성 이벤트·attempt·`recovery_of`·단계 불일치) 저장 전체를 롤백하고 `RELAY_METADATA_INVALID:RECOVERY_LINEAGE_MISMATCH`로 끝낸다.
  - **AWAITING_FORECAST 종료**: 근거 = 지금 프로필의 대상 월·기준일과 같고, AWAITING이 된 뒤 만들어졌고, 5-7 폴백 유효성(V4 값·35일·미래 아님·버전 초과 없음·값 범위)을 통과하며, 세 버전이 각각 AWAITING 때 기록한 값 이상이면서 **지금 원장·분석·프로필 버전과 같은** 스냅샷(2026-11-30 5-8 보완: AWAITING 때 버전 이상이지만 지금 버전보다 오래된 스냅샷은 근거가 아니다). 근거가 있으면 COMPLETED/SUPERSEDED, 프로필·관측 조건이 없으면 NOT_APPLICABLE, 분석·예측 대기나 다른 미해결 분석이면 다음 확인으로 미룬다. 근거가 없으면 같은 root·attempt 계보의 확인용 FORECAST(`SAFETY_BATCH`·`RECOVERY_CONFIRMATION`)를 root당 최대 2회 만들고, 그 뒤에는 AWAITING으로 남겨 하루마다 근거만 확인한다(근거 없이 COMPLETED로 바꾸지 않는다, FORECAST 갱신 실패로 표시). 확인 요청 수(`forecast_requests`)는 root 전체 기준이며 새 attempt·재예약에서 초기화하지 않는다. 확인용 FORECAST 자체가 DEAD가 되면 같은 root 체인의 실패로 발견되어 기존 attempt 정책(최대 3, 1h·6h·24h)을 따른다. 요청 생성·활성 이벤트 변경·횟수 증가는 한 트랜잭션이다. 소진 뒤 AWAITING을 유지하는 뜻: 자동 재요청은 끝났고 FORECAST 갱신 실패(`forecastRefreshFailed`)로 표시된 채, 다른 경로(프로필 수정·원장 변경·안전 배치는 미완료 복구 행이 있으면 만들지 않음)로 생긴 근거 스냅샷을 24시간마다 확인해 SUPERSEDED로 끝낼 수 있다.
  - 수동 복구 기능·관리 API는 없다. MANUAL·EXHAUSTED는 사유와 함께 남고 운영 로그·`OutboxMonitor`에서 확인한다. 상태·attempt·DEAD를 UPDATE로 초기화하는 운영 SQL은 쓰지 않는다(원자성·감사·권한·중복 방지 계약은 별도 과제).
  - **스윕 항목 실패 처리** (2026-12-01 P5 최종 보완 A, 사용자 승인, 예방적 보완): 항목마다 짧은 트랜잭션이고, 실패하면 그 항목의 업무 반영은 모두 롤백된다(DEAD 이벤트의 relay 실패 기록과 별개다). 실패 종류는 예외 원인의 타입·SQLSTATE로만 나눈다. ① DB 전체 장애(연결 획득 실패, SQLSTATE 08xxx·57P01~57P03·53300)면 실행을 멈추고 추가 UPDATE를 하지 않는다. ② 일시적 경쟁(교착·직렬화·잠금 불가, 조건부 전이 0건)은 기록만 하고 다음 실행이 다시 본다. ③ 그 밖의 국소 오류는 오류로 기록하고, WAITING·AWAITING 행이면 별도의 짧은 트랜잭션(① users → ④ 복구 행)에서 **예정 시각만** `HOLD_DELAY`(10분) 뒤로 미룬다. 이 연기는 후보를 읽을 때와 상태·단계·attempt·확인 요청 수·실패·활성 이벤트·AWAITING 기준·예정 시각이 모두 같을 때만 적용되므로 다른 작업자의 시작·완료·수동 전환·더 늦은 예정 시각을 덮지 않는다. attempt·`forecast_requests`·사유·상태는 바꾸지 않으므로 3회·2회 한도와 대기(1h·6h·24h) 정책을 대신하지 않는다(실제 업무 실패는 여전히 DEAD → 체인 실패로만 attempt를 쓴다). 국소 오류가 계속되는 행은 10분마다 다시 시도되고 오류 로그로 남는다(MANUAL로 자동 전환하지 않는다). 발견 단계는 DEAD에 예정 시각이 없으므로 대신 이 JVM이 마지막으로 본 id 뒤부터 keyset으로 읽고 끝에서 앞으로 도는 순환을 쓴다(위치는 메모리, 재시작하면 앞에서부터). 로그에는 단계·root·이벤트 id·내부 사용자 id·예외 타입·SQLSTATE만 남긴다(메시지·payload 없음). 04:30 스냅샷 정리도 같은 순환과 전체 장애 중단을 쓴다. 모든 환경의 절대적 공정성을 보장하는 것은 아니다.
### D. 자산 런웨이 & 소진 시점 (Core)
**입력** (`financial_profiles`, SCHEMA.md §2):
- `current_balance`(≥ 0), `balance_as_of`(잔액 기준일)
- 급여: `pay_cycle`, `pay_amount`(회당 세후 급여, ≥ 0)
  - `MONTHLY`: 매월 `payday`(1~28)에 지급
  - `BIWEEKLY`: `pay_anchor_date`(실제 지급일 하나)부터 14일 간격으로 지급
    - (PX, 2026-12-09 X0 반영. 2026-12-14 X11 DONE(2026-12-14 로컬 커밋 `feat: PX X11 주급·일급·무소득 및 지급 일정 확장 (DONE)`, 해시는 `git log`)) `WEEKLY`·`DAILY`·`NONE`(X11)이 지원 값이 되었다. `IRREGULAR`(X12)도 지원 값이 되었다(X12 DONE(2026-12-14 로컬 커밋 `feat: PX X12 비정기 소득 및 소득 유형 전환 시뮬레이션 (DONE)`, 해시는 `git log`)). 계약은 §10.9이고, 이 절의 `MONTHLY`·`BIWEEKLY` 계약은 바뀌지 않는다.
    - (2026-12-01 P6-0 N8 사용자 승인) `pay_anchor_date`는 14일 주기의 **기준점**이다. 지급일은 `pay_anchor_date + 14 × n`일이며 `n`은 음수를 포함한 정수다. 즉 기준 지급일 이전 날짜에도 같은 간격을 적용한다(기준일보다 미래의 anchor도 같다). 이 날짜가 "그날부터 지급이 시작되는 계약 시작일"이라는 뜻은 아니다. 판정은 `floorMod(날짜 − pay_anchor_date, 14) = 0`처럼 음수 차이에서도 정확한 방식으로 한다. 실제로 반영하는 지급일은 시뮬레이션 기간 안의 날짜뿐이다.
- §3.B의 예측 결과(`fixed_schedule`, `variable_daily_average`)
  - (2026-12-01 P6-0 결정 ②·③) 단순 평균(`dailyAverageScope = TOTAL_EXPENSE`)이면 전체 지출 일평균만 매일 차감하고 고정비 일정은 차감하지 않는다(§1.4). 유효한 직전 달 스냅샷(§4)이면 그 스냅샷의 `long_term_monthly_expense`·`fixed_schedule`·일평균을 **참고값**으로 쓴다. 시작 잔액과 기준일은 항상 현재 프로필(또는 시뮬레이션 가정값)이다. 이전 스냅샷의 고정비가 현재 고정비를 정확히 반영한다고 보장하지 않으며, 같은 달 스냅샷도 결과 기준일(`dataAsOfDate`)이 현재 프로필 기준일과 다를 수 있다. 이 상태는 응답의 품질 객체(`degraded`·`snapshotMonth`·`dataAsOfDate`, API §5.0)로 표시한다.

**환산 월급** (`monthly_income`, 계산값이며 저장하지 않는다):
- `MONTHLY`: `pay_amount`
- `BIWEEKLY`: `pay_amount × 26 ÷ 12`, 원 단위 버림 (1년 26회 지급을 12개월로 나눔)
- D1의 급여는 2주 간격 "Biweekly Paycheck"이라 달마다 2~3회 들어온다(3회: 2018-03, 2018-08, 2019-03, 2019-08). `MONTHLY`만 지원하면 이 패턴을 표현할 수 없어서 `BIWEEKLY`를 추가했다.

**단일 기준: 일자별 시뮬레이션.** 개월 수를 포함한 모든 런웨이 수치는 이 시뮬레이션 결과에서 산출한다.

- 시작 잔액: `current_balance`. `balance_as_of` 이전(당일 포함)의 거래는 잔액에 이미 반영된 것으로 보고, **`balance_as_of` 다음 날부터** 하루씩 시뮬레이션한다.
- 시뮬레이션 기간: 최대 60개월.
  - (2026-12-01 P6-0 N6 사용자 승인) **`balance_as_of`가 속한 달을 포함한 60개 달력 월**이다. 계산 시작일 = `balance_as_of + 1일`, 계산 종료일 = (`balance_as_of`가 속한 달 + 59개월)의 말일(종료일 포함). `monthly_balances`는 정확히 60개다. 첫 달은 부분 월일 수 있고, 기준일이 말일이라 첫 달에 계산할 날이 없으면 그 달의 종료 잔액은 시작 잔액이다. "정확히 60개월이 지난 날짜(`balance_as_of + 60개월`)까지"와 다른 정의다(그 방식은 월별 행이 61개가 된다). 마지막 날의 부족·소진·회복도 판정한다.
- 하루 처리 순서 (보수적으로 지출을 먼저 반영. 2026-12-01 P6-0 N5 최종 확정으로 판정 단계를 급여 전·후로 나눠 다시 적음):
  1. 변동비 차감: `variable_daily_average`(`TOTAL_EXPENSE`이면 전체 지출 일평균)
  2. 고정비 차감: 그날이 `billing_day`인 `FIXED` 항목. `billing_day`가 그 달의 마지막 날보다 크면 마지막 날에 차감한다(예: 31일 결제 → 2월 28/29일).
  3. 급여 지급 전 판정: 1·2를 반영한 잔액이 `0 이하`이면 부족·소진. 처음 그런 날을 `first_non_positive_date`로 기록한다. 이 잔액으로 최저 잔액을 비교한다.
  4. 급여 가산: 그날이 지급일이면 `pay_amount` (`MONTHLY`는 `payday`, `BIWEEKLY`는 `pay_anchor_date + 14 × n`일)
  5. 하루 종료 판정: 4까지 반영한 잔액으로 회복(`0 초과`) 여부와 종료 잔액(말일이면 `monthly_balances[].end_balance`)을 정한다.
  - 부족이 생겨도 시뮬레이션은 기간 끝까지 계속한다(`CASH_SHORTAGE`의 회복일 계산).
  - 금액 반영(1의 차감, 2의 항목별 차감, 4의 가산)마다 정확한 내부 잔액으로 안전 정수 범위를 검사한다(§2.3).
- **판정 시점** (2026-12-01 P6-0 N5 사용자 승인. 위 3·5와 같은 규칙이다)
  | 시점 | 쓰는 잔액 | 판정 |
  |---|---|---|
  | 급여 지급 전 (위 3단계: 1·2 뒤, 4 전) | 그날 지출을 모두 뺀 잔액 | `0 이하`이면 부족·소진. 첫 날짜가 `first_non_positive_date`(= `shortage_date`·`depletion_date`). 최저 잔액 비교 |
  | 하루 종료 (위 5단계: 4 뒤) | 급여까지 반영한 잔액 | `0 초과`이면 회복 가능(`recovery_date`). 그 달의 말일이면 `monthly_balances[].end_balance` |
  - 같은 날 지출로 부족해진 뒤 급여로 회복할 수 있다. 그래서 첫 부족일과 첫 회복일은 같은 날짜일 수 있다.
  - 부족이 여러 번 생겨도 `shortage_date`는 최초 부족일, `recovery_date`는 최초 부족일 이후(같은 날 포함) 하루 끝 잔액이 처음 `0 초과`가 된 날이다.
  - `min_balance`는 전체 계산 기간의 최저 잔액이다. **시작 잔액도 비교에 포함**한다. 지출 직후 잔액만 비교하면 충분하다(하루 끝 잔액은 같은 날 지출 직후 잔액 이상).
  - 시작 잔액은 음수일 수 없다(입력 제약). 시작 잔액 0원도 부족 판정은 다음 날(계산 시작일) 계산부터 한다. 지출은 0 이상이므로 시작 잔액 0원이면 첫날 지출 직후 잔액이 `0 이하`가 되어 첫날 부족이다(급여·지출이 모두 0원이어도 같다).
  - 정확히 0원은 부족·소진이다(`0 이하`).
  - 금액은 §2.3 "시뮬레이션 잔액" 규칙대로 반올림 없이 누적하고, 판정은 내부 값으로 한다.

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
- **상태별 반환 값** (2026-12-01 P6-0 N7 사용자 승인. 위 상태표를 필드별로 풀어 쓴 것이며 새 상태값을 만들지 않는다)
  | 필드 | `SUSTAINABLE` | `CASH_SHORTAGE` | `DEPLETING` (기간 안 소진) | `DEPLETING` + `depletes_beyond_horizon` |
  |---|---|---|---|---|
  | `shortage_date` | null | 최초 0 이하일 | null | null |
  | `recovery_date` | null | 최초 회복일, 60개 달력 월 안에 회복하지 않으면 null | null | null |
  | `depletion_date`·`depletion_month` | null | null | 최초 0 이하일과 그 달 | null |
  | `runway_days`·`runway_months` | null | null | 값 있음 | null |
  | `depletes_beyond_horizon` | false | false | false | true |
  | `min_balance`·`monthly_balances` | 항상 반환 | 항상 반환 | 항상 반환 | 항상 반환 |
  - `net_cashflow ≥ 0`인데 60개 달력 월 안에 회복하지 않아도 상태는 상태표대로 `CASH_SHORTAGE`이고 `recovery_date = null`이다.
  - 계산 기간 밖의 실제 소진일을 추정하거나 확정값으로 주지 않는다(`depletes_beyond_horizon = true`만 표시).
  - **한계**: 상태는 장기 방향(`net_cashflow`)으로 정하고 날짜는 일자별 계산으로 정하므로 둘이 다른 인상을 줄 수 있다. 예: 장기 흑자지만 기간 안에 회복하지 않는 `CASH_SHORTAGE`, 장기 적자지만 시작 잔액이 커서 기간 안에 소진하지 않는 `DEPLETING`. 응답 문서에 이 차이를 적는다.
- **가정값 시뮬레이션 입력** (`POST /runway/simulations`, 2026-12-01 P6-0 결정 ⑥·N9 사용자 승인, 필드 목록은 API §5.3)
  - 바꿀 수 있는 값: `current_balance`, `pay_cycle`, `pay_amount`, `payday`, `pay_anchor_date`. `target_savings`는 이 계산(§3.D)에 쓰이지 않으므로 받지 않는다(소득 시뮬레이션 §3.E에서만 받는다). `balance_as_of`·사용자 식별자·버전 값도 받지 않는다.
  - 생략한 값은 저장된 프로필 값을 쓴다. 범위·주기 조합 검증은 프로필과 같다(§2.3, API §3).
  - `pay_cycle`을 바꾸면 새 주기에 필요한 값(`MONTHLY` → `payday`, `BIWEEKLY` → `pay_anchor_date`)이 필수이고 반대 주기의 저장값은 버린다. 반대 주기 필드에 null이 아닌 값을 보내면 `400`. 주기를 유지해도 같은 조합 규칙을 적용한다.
  - 가정값은 저장하지 않는다. 프로필·원장·분석 버전·이벤트·스냅샷·알림을 바꾸지 않는다.
### E. 소득 변화 시뮬레이션 (Core)
- **계약 변경 (2026-12-03 P6-7d 개선 WU-C, 결정 D8·D9 + 보완 7-A~7-E, 사용자 승인)**: 이전 "급여 인상 시 추가 가용 예산"(인상만 허용, `new_monthly_income ≤ 현재 환산 월급`이면 `400 INVALID_INCOME_INCREASE`, 증가량·추가 예산은 요청 월급 기준)을 소득 증가·유지·감소·중단을 모두 다루는 계산으로 바꾸고 공개 API를 `POST /api/v1/me/income-simulations`로 교체했다(API §5.4). `INVALID_INCOME_INCREASE`는 §6에서 삭제했다. 외부 소비자가 없는 P7 착수 전의 의도적 계약 개선이다. 이전 계약의 증거(P6-7d 수동 검증 기록)는 그대로 둔다. 설계 `docs/design/P6-7D_IMPROVEMENTS.md` §4.
- 입력: `requested_monthly_income` N(월 환산 금액, 0 ~ 999,999,999,999, 필수), `target_savings` S(생략 = `financial_profiles.target_savings`, 명시적 null = 0, 0 ~ 999,999,999,999). 0원은 소득 중단, 현재 이하는 유지·감소로 정상 입력이다.
- 회당 지급액 P: `MONTHLY`는 N, `BIWEEKLY`는 N = C이면 현재 회당 지급액 그대로, 그 밖은 ⌊N × 12 ÷ 26⌋(원 단위 버림) (2026-12-03 WU-C 보완, 사용자 승인). 유효 환산 월 소득 E = P에 기존 환산 규칙(§3.D 환산 월급, `BIWEEKLY` × 26 ÷ 12 버림)을 적용한 값. `MONTHLY`는 E = N, `BIWEEKLY`는 N − E가 0~2원. 현재 환산 월 소득 C도 현재 회당 급여에 같은 규칙을 적용한 값이다.
- **현금흐름·예산 판단은 모두 E 기준**이다(실제로 지급되는 금액과 런웨이가 같은 기준이 되게 하려고). 요청 N과 E를 모두 응답에 준다. L = `long_term_monthly_expense`.
  - `change_type`: E = C → UNCHANGED, E = 0 → STOPPED, E > C → INCREASE, 그 밖 DECREASE (이 순서. C = E = 0이면 UNCHANGED, N > 0이어도 역산·버림으로 E = 0이고 C > 0이면 STOPPED).
  - `income_change` = E − C, `current_net_cashflow` = C − L, `new_net_cashflow` = E − L
  - `existing_deficit` = max(0, L − C), `new_monthly_deficit` = max(0, L − E) (증가 구간에서는 이전 `remaining_deficit`와 같은 값. 이전 식 max(0, deficit_offset − income_delta)는 감소에 쓰면 틀리므로 쓰지 않는다)
  - `monthly_surplus_after_savings` = E − L − S (변경 후 전체 소득 기준 잉여·부족, 부호 있음)
  - `savings_shortfall` = max(0, S − max(0, E − L)), `savings_status`: S = 0 → NO_TARGET, E − L ≥ S → ACHIEVABLE, 그 밖 NOT_ACHIEVABLE. NO_TARGET은 재정 상태가 양호하다는 뜻이 아니며 월 적자·런웨이 위험은 따로 판단한다.
  - `extra_monthly_budget` = max(0, (E − C) − existing_deficit − S): 기존 소득 대비 증가분에서의 추가 소비 가능 금액(이전 식의 의미를 유지하고 N 대신 E). 유지·감소·중단이면 0. `extra_daily_budget` = ⌊extra_monthly_budget ÷ 대상 월 실제 일수⌋ (§3.B와 일수 기준 통일, 대상 월 = `balance_as_of`의 달).
  - `required_expense_reduction`: `to_break_even` = max(0, L − E), `to_meet_savings` = max(0, L + S − E). 목표 충족에 필요한 금액이며 실제 절감 가능액을 보장하지 않는다. `to_meet_savings` > L이면 지출 감소만으로는 충족할 수 없다.
- 변경 후 지급액으로 §3.D 시뮬레이션을 다시 실행해 `new_runway`(상태·부족·회복·소진 날짜·최저 잔액·60개 월별 잔액)를 반환한다. 같은 도메인 계산기(`RunwayCalculator`)와 지급 일정(`PaySchedule`, 기존 지급 주기·지급일·기준 지급일)을 재사용한다. 새 소득은 `balance_as_of` 다음 날부터 계산 기간 끝까지 계속 적용된다(중단 기간·재취업 시점 설정 없음). 목표 저축은 예산 필드에서만 쓰고 런웨이 잔액에서 빼지 않는다.
- **같은 소득 요청 (2026-12-03 WU-C 제한적 계약 보완, 사용자 승인)**: `BIWEEKLY`에서 N = C이면 역산하지 않고 현재 회당 지급액을 그대로 쓴다. 그래서 E = C → `UNCHANGED`, `incomeChange` 0, 새 런웨이는 현재 런웨이와 같다(예: 회당 1,000,000 → C 2,166,666 → 요청 2,166,666 → 회당 1,000,000·E 2,166,666). `UNCHANGED`를 강제하거나 허용 오차를 두지 않으며, N ≠ C이면 기존 역산 그대로다(요청 2,166,665 → 회당 999,999·E 2,166,664·`DECREASE`). `MONTHLY`·`change_type` 순서는 바뀌지 않는다. 보완 전에는 같은 금액 요청이 `DECREASE`가 될 수 있었다(설계 문서 §4.6).
- 금액 범위: 입력 범위를 벗어나면 `400 INVALID_REQUEST`(입력 검증), 계산 결과가 안전 정수 범위를 벗어나면 `422 AMOUNT_OUT_OF_RANGE`(§2.3).
- 저장하지 않는다. 프로필·원장·분석 버전·이벤트·스냅샷·알림을 바꾸지 않는다. 예측 품질 객체와 `stale_balance`는 응답 최상위에 한 번만 준다.
### F. 일일 예산 초과 알림 (Core)
- **일일 변동비 예산**: `daily_variable_budget` = `max(0, monthly_income(환산 월급) − fixed_monthly_total − target_savings) ÷ 대상 월 실제 일수`, 원 단위 버림.
- **발생 조건** (모두 만족):
  1. 날짜 d의 변동비 합계(`tx_type = EXPENSE`, `entry_kind = NORMAL`, `is_excluded = false`, `expense_type = VARIABLE`, 이상 지출 포함)가 `daily_variable_budget`을 **초과**한다.
  2. d가 **[`as_of_date` − 6일, `as_of_date`]** 안이다(과거 파일 업로드 시 알림 폭주 방지, §3.C와 같은 범위).
  3. `daily_variable_budget > 0`이다. 예산이 0이면(이미 적자) 매일 알림이 생기므로 만들지 않고, 런웨이 상태(`DEPLETING`)로 안내한다.
  4. 같은 사용자, 같은 d에 이미 알림이 없다(SCHEMA `uq_alert_budget_daily`).
- **확인 시점**: 파이프라인의 `FORECAST` 단계(§3.0)가 스냅샷을 저장하는 같은 트랜잭션에서, [`as_of_date` − 6일, `as_of_date`]의 날짜들을 확인한다. 스냅샷이 버전 불일치·분석 대기·upsert 방어로 버려지거나, 데이터 부족·Analytics 장애·범위 초과면 예산 알림도 만들지 않는다. 일일 합계가 예산과 **같으면** 만들지 않는다. 7일 범위가 이전 달에 걸쳐도 예산은 대상 월(`as_of_date`가 속한 달) 기준 한 값이다. `low_confidence`는 생성 금지 조건이 아니다.
- **구현 (2026-11-27 P5 5-6 F9)**: 일일 예산 계산은 순수 Java `DailyBudget`(환산 월급은 `PayCycle.monthlyIncome`)이고 P6 가용 예산·런웨이도 이 계산을 쓴다. 메시지는 고정 문구 `일일 예산을 초과했습니다: {date} 지출 {spent}원, 예산 {budget}원`(거래 설명 없음, 255자 이내), `transaction_id = NULL`, `created_at` = 앱 Clock.
- `alerts.alert_date = d`, `payload = {spent, budget, over}`.
- (PX X12, 2026-12-09 X0 반영, 2026-12-14 X12 DONE(2026-12-14 로컬 커밋 `feat: PX X12 비정기 소득 및 소득 유형 전환 시뮬레이션 (DONE)`, 해시는 `git log`). 알림 payload JSONB 키는 `budget_basis`, 알림 API 필드는 `payload.budgetBasis`) 소득 기준: `IRREGULAR`이고 예상 월평균이 입력되어 있으면 위 식의 환산 월급 자리에 예상 월평균을 쓰고 payload에 `budgetBasis = EXPECTED_INCOME`을 넣는다. 그 밖에는 `CONFIRMED`이며, `budgetBasis`가 없는 기존 알림은 `CONFIRMED`로 읽는다(§10.9).
### G. 소비 분석 조회 (Core, P7-B, 2026-12-18 A1~A10 사용자 승인, **DONE(2026-12-18 로컬 커밋 `feat: P7-B 소비 분석·일일 예산 조회 API 구현 및 검증 (DONE)`, 해시는 `git log`)**)
읽기 전용 조회 3개다. 새 테이블·컬럼·인덱스·마이그레이션 없음(V1~V16 그대로), Analytics 계약·분석 파이프라인·기존 API 계약 불변. 조회는 데이터·버전·Outbox를 바꾸지 않고 스냅샷·알림을 만들지 않는다. 사용자 ID는 인증 주체에서만 얻고 모든 SQL에 `user_id` 조건이 있다(AGENTS §5). 계약은 API §5.6~§5.8.

- **G1 소비 요약** (`GET /api/v1/me/spending/summary`, 예측을 쓰지 않음, 프로필 없어도 `200`)
  - **기간** `period`(필수): `THIS_MONTH` [이번 달 1일, 오늘], `LAST_MONTH` [지난달 1일, 지난달 말일], `LAST_3_MONTHS` [2개월 전 달 1일, 오늘], `LAST_6_MONTHS` [5개월 전 달 1일, 오늘]. "오늘"은 서버 `Clock`의 KST 날짜다(클라이언트 날짜를 받지 않음). 그 밖의 값·누락은 `400 INVALID_REQUEST`(field `period`).
  - **집계 포함 행** = `entry_kind = NORMAL` ∧ `is_excluded = false` ∧ `deleted_at IS NULL`. 이 조건만으로 카드대금 이체 양방향(`CARD_PAYMENT`)·환불 매칭 원거래(`REFUND_MATCHED`)·취소 행(`REFUND`, 항상 집계 제외)·삭제된 수동 거래(`MANUAL_DELETED`)가 빠진다(§2.2·§2.7, 새 규칙 없음). 거래 목록 기본값(`includeExcluded = false`)과 같은 행이다.
  - `totalSpent` = 집계 포함 지출 합계(고정·변동·미분류·이상 지출 모두 포함), `fixedSpent + variableSpent + unclassifiedSpent = totalSpent`(서버가 확인, 어긋나면 `500`), `anomalySpent`·`anomalyCount`는 그 안의 `is_anomaly = true`. `incomeTotal` = 집계 포함 수입 합계, `netAmount = incomeTotal − totalSpent`(음수 허용).
  - **카테고리**: 집계 포함 지출의 카테고리별 금액·건수·비중. 비중은 `totalSpent` 대비 백분율, 소수 둘째 자리 `DECIMAL_DISPLAY`(HALF_UP) 10진수 문자열이며 표시값이라 합이 100이 아닐 수 있다. 정렬은 금액 내림차순, 같으면 코드 오름차순.
  - **월별 추이**: 기간 종료일이 속한 달을 포함한 최근 **6개 달력 월**(항상 6개). 거래가 없는 달은 생략하지 않고 `0`, 종료일이 그 달 말일보다 앞이면(끝나지 않은 달) `partial = true`. 추이 범위는 [6개월 전 달 1일, 종료일]이라 **선택 기간 합계와 범위가 다르다**(예: `THIS_MONTH`여도 추이는 6개월). 추이 금액은 `totalSpent`와 같은 정의다.
  - **거래 목록과의 관계**: 이 요약은 **기간 전체 합계**이고 거래 목록의 검색어·카테고리·유형 필터를 반영하지 않는다(필터를 걸어도 KPI는 기간 합계). 거래 목록 필터는 바꾸지 않는다. 화면이 거래 목록에서 다른 날짜 범위를 고르게 하면 KPI와 목록의 기간이 달라지지 않도록 같은 `period`의 `from`·`to`를 목록 조회에 쓴다(P7 화면 규칙).
  - `observedDays`(완료된 CSV 수집 기간 ∪ 삭제되지 않은 수동 거래일, 기존 `LedgerQueries` 정의)·`periodDays`를 함께 준다. 관측 일수가 적어도 오류가 아니다.
  - 분석 상태는 차단하지 않고 알린다: `analysisPending`(분류·이상 판정 이벤트 대기·처리 중이면 고정·변동·미분류·이상 지출 값이 바뀔 수 있음), `analysisIntegrity`(`OK`·`UNRESOLVED`, §3.0 미해결 실패).
  - 합계가 안전 정수 범위(2^53 − 1)를 넘으면 `422 AMOUNT_OUT_OF_RANGE`.
  - 한 응답의 값은 한 DB 시점(읽기 전용 REPEATABLE READ 트랜잭션)에서 나온다.
- **G2 이상 지출 목록** (`GET /api/v1/me/spending/anomalies`)
  - 대상: G1 기간 안의 집계 포함 지출 중 `is_anomaly = true`(G1 `anomalyCount`와 같은 행). 커서 페이지네이션(API §1.6), 정렬 `(transacted_on, id)` 내림차순, `limit` 1~100(기본 20). 항목에 `description`을 넣어 상세 N+1 조회가 없다(거래 목록과 같은 소유권·설명 정책).
  - **평소 대비 증가 금액**: 탐지 때의 기준 평균은 저장하지 않으므로(§3.C) 지금 원장에서 **탐지와 같은 정의**(같은 사용자·같은 카테고리·판정 적격 행, 거래일 [X − 12개월(월말 보정), X − 1일], `AnomalyInputReader`의 조건·창을 그대로 재사용)로 다시 센다. 새 표본 규칙을 만들지 않는다.
  - 다시 센 표본이 판정 조건(10건 이상, 분산 > 0)을 만족하고, 같은 방법(표본표준편차 n − 1, 유효 숫자 50자리 제곱근, 소수 셋째 자리 HALF_UP)으로 계산한 점수가 **저장된 점수와 정확히 같고** 여전히 Z ≥ 2.5일 때만 `baselineStatus = AVAILABLE`이고 기준값을 준다. 평균 = Σx ÷ n(정확한 분수), 증가액 = 금액 − 평균(정확한 분수) → 표시만 `MoneyRounding.ANOMALY_EXCESS_DISPLAY`(0 방향 버림, 2026-12-18 A3 승인)로 원 단위. 평균 표시값은 `DECIMAL_DISPLAY` 소수 둘째 자리 문자열.
  - 신뢰를 보장할 수 없으면 기준값(`baselineAverage`·`excessAmount`·`baselineSize`)은 **`null`**이고 0으로 바꾸지 않는다: `ANALYSIS_PENDING`(분석 대기), `ANALYSIS_UNRESOLVED`(미해결 실패), `INSUFFICIENT_BASELINE`(지금 표본 < 10건 또는 분산 0), `BASELINE_CHANGED`(재계산 점수 ≠ 저장 점수, 판정 뒤 기준 분포 변경).
  - 사용자에게 Z-Score·표준편차 같은 기술 용어를 보이지 않는다(응답에 점수 없음).
  - 기준 분포 집계는 페이지 항목 수와 관계없이 SQL 1회(`unnest` + `LATERAL`, 기존 `idx_tx_user_category_date`).
- **G3 일일 예산** (`GET /api/v1/me/budget/daily`)
  - 새 공식 없이 §3.F 알림과 같은 계약을 보여 준다. 흐름은 런웨이와 같다(§3.0 "공개 조회 정합성"): 활성 트랜잭션 없이 예측 1회 → 프로필 버전·`balance_as_of` 재확인(다르면 `409 DATA_CHANGED`) → 예산 계산 → 짧은 읽기 트랜잭션에서 날짜별 변동비 합계. 예측 반환 뒤의 원장·분석 변경은 오류가 아니다(런웨이와 같음).
  - `dailyBudget` = `DailyBudget.daily`(예산 기준 소득 `BudgetIncome`, 예측 `fixed_monthly_total`, 프로필 `target_savings`, 대상 월). 고정비 내역이 없는 단순 평균 폴백이거나 요청 월이 아닌 직전 월 스냅샷이면 알림 계산과 같은 값을 보장할 수 없어 `null`(0이 아님).
  - `days`: [`analysisDate` − 6일, `analysisDate`] 7개 날짜 전부(지출 없는 날 `0`). 변동비 합계 조건은 §3.F 조건 1과 같다(이상 지출 포함, 미분류 제외). `remaining = dailyBudget − variableSpent`(음수 = 초과액), `exceeded` = `dailyBudget > 0 ∧ variableSpent > dailyBudget`(알림 조건 1·3과 같음, 같으면 `false`). `dailyBudget`이 `null`이면 둘 다 `null`.
  - `analysisDate`(= 프로필 `balance_as_of` = 분석 기준일)와 `today`(서버 KST)를 함께 준다. **둘이 다르면 화면에서 "오늘의 예산"이라고 표시하지 않는다**(예: "기준일 YYYY-MM-DD 예산").
  - **시점 차이 제한 (2026-12-18 사용자 승인, 런웨이와 같은 정책, 운영 코드 변경 없음):** 예산(예측의 `fixed_monthly_total`)은 예측을 만든 시점의 원장으로, 7일 변동비 사용액은 예측 반환 뒤 별도 읽기로 구한다. 두 값이 같은 시점의 데이터라고 보장하지 않는다. 그 사이 원장이 바뀌면 `exceeded`가 이미 만들어진 예산 초과 알림(§3.F, 예측 단계 저장 트랜잭션에서 같은 시점으로 판정)과 일시적으로 다를 수 있고, 다음 예측 단계가 다시 맞춘다. `analysisDate`(분석 기준일)가 현재 날짜(`today`)와 같다고 단정하지 않는다. 서로 다른 사용자·프로필 버전이 섞이지는 않는다(프로필 버전·기준일 재확인, 모든 조회에 `user_id` 조건).
  - 오류는 런웨이와 같다: `422 PROFILE_REQUIRED`·`INSUFFICIENT_TRANSACTION_DATA`·`AMOUNT_OUT_OF_RANGE`, `503 ANALYSIS_IN_PROGRESS`(Retry-After 없음), `409 DATA_CHANGED`. 폴백(`SNAPSHOT`·`SIMPLE_AVERAGE`)은 `200`이고 품질은 `forecast` 객체(API §5.0).
- **접근**: 세 API 모두 `/api/v1/me/**`라 이메일 인증 필요(`403 EMAIL_NOT_VERIFIED`)·점검 중 차단(`503`)·토큰 없음 `401`. 운영 엔드포인트 55 → 58(EMAIL_VERIFIED 18 → 21, 점검 중 인증 요청 차단 22 → 25).

## 4. `monthly_pattern_snapshots` 갱신 정책
- 갱신 시점: 분석 파이프라인의 **`FORECAST` 단계**(`ForecastRequested` 이벤트, §3.0). 이 단계는 다음 경우에 실행된다.
  1. 원장이 바뀐 뒤 분류 → 이상 판정 단계를 거쳐서 (CSV 적재, 수동 등록·수정·삭제, 사용자 분류 확정, 환불 매칭)
  2. 프로필이 처음 생성되거나 **어떤 값이든 실제로 바뀌었을 때**. 기준일이 바뀌면 대상 월이 바뀌고, 잔액·급여·목표 저축액이 바뀌면 런웨이·일일 예산·알림 판단이 바뀐다. 같은 값으로 다시 저장하면 버전도 이벤트도 생기지 않는다.
  3. 매일 04:00 KST 안전 배치 (놓친 갱신을 메우는 안전장치). 2026-11-27 P5 5-8 N5 사용자 승인으로 "그날 변경이 있었던 사용자"에서 **상태 기준**으로 바꿨다: 현재 대상 월 스냅샷이 없음·무효(V4 이전 NULL 포함)·세 버전 불일치·기준일 불일치·생성 후 28일 이상인 사용자. 다만 관측 30일 미만, 같은 사용자의 PENDING·PROCESSING 이벤트, 미완료 복구 행·아직 스윕되지 않은 DEAD(미해결 분석·FORECAST 실패를 안전 배치로 우회하지 않음), 같은 대상 월·기준일·세 버전의 `SAFETY_BATCH`를 최근 28일 안에 만든 경우는 만들지 않는다. 35일 폴백 유효기간은 그대로다. 놓친 실행을 다시 재생하지 않는다(다음 실행이 현재 상태로 판단). 후보는 실행 날짜로 정한 시작 user_id부터 keyset으로 한 바퀴 돌아(검사 2,000·생성 500 상한) 앞쪽 사용자가 계속 빠져도 뒤쪽이 굶지 않는다. SQL 열로는 최신·유효해 보이지만 고정비 일정 JSON·값 범위 등 5-7 선택기만 보는 규칙으로 무효인 스냅샷도 갱신 대상이다(2026-11-30 5-8 보완 B): 이런 사용자는 별도 재검증 후보로 검사 상한의 1/4(최소 1)까지 먼저 돌며 잠금 없이 5-7 선택기로 판정하고, 무효일 때만 위의 잠금·재확인 절차로 `SNAPSHOT_INVALID`를 만든다. 남은 검사 상한은 1차 후보가 쓰고 생성 상한은 합쳐서 지킨다. 같은 실행에서 먼저 이상 지출 알림 보강을 FORECAST 성공과 독립적으로 한다(분석 대기·미해결이면 하지 않음)
- 저장 내용: §3.B 응답 전체(V4부터 `long_term_monthly_expense`·`coverage_ratio` 포함, 2026-11-27 P5 5-6 F7), `as_of_date`, `generated_at`, `analytics_version`(20자 이하, 넘으면 계약 위반으로 즉시 DEAD, 자르지 않음). V4 전에 저장된 행은 두 값이 NULL이며 완전한 예측 결과로 보지 않는다(5-7 폴백이 구분). 반올림된 일평균으로 장기 값을 다시 계산하지 않는다.
- `generated_at` (F6): 실제로 Python 예측을 다시 실행해 정상 결과를 저장한 시각이다. 결과가 같아도 갱신한다(35일 유효성). HTTP 없이 건너뛴 경우·버린 경우·실패·데이터 부족·분석 대기에는 바꾸지 않는다. 데이터 부족·장애·범위 초과는 기존 스냅샷을 덮어쓰지 않는다. 같은 달 안에서 기준일이 바뀌면 같은 행을 최신 프로필 버전으로 갱신하고, 다른 달로 바뀌면(과거 포함) 그 달의 행을 새로 쓰며 다른 달의 행은 지우지 않는다.
- 유효 기간: 35일. 이보다 오래되면 폴백 2단계를 건너뛴다(§1.4).
- 예측 대상 월(`target_month` = `as_of_date`가 속한 달)마다 1건을 upsert하고, 12개월보다 오래된 행은 정리 배치로 삭제한다. 기준(2026-11-27 P5 5-8 M12·N4): 실제 현재 날짜가 아니라 **사용자의 현재 프로필 대상 월 − 12개월**보다 이전인 `target_month`만 지운다(정확히 12개월 전 달은 남으므로 과거·현재 월은 최대 13개, 미래 대상 월은 지우지 않아 전체 수가 항상 12개는 아니다). 현재·직전 월은 지워지지 않고, 프로필이 없는 사용자는 지우지 않는다. 과거 기준일 D1 데모 스냅샷을 오늘 날짜로 지우지 않는다. 04:30 KST, 사용자별 트랜잭션에서 프로필을 잠근 뒤 기준일을 다시 읽는다.
- 폴백은 **요청한 대상 월과 같은 스냅샷**을 먼저 쓴다. 없으면 직전 대상 월 스냅샷을 쓰고 응답에 `snapshot_month`를 표시한다. 가장 최근에 생성된 행을 무조건 쓰지 않는다. 과거 기준일로 다시 만든 스냅샷이 최신 생성일을 가질 수 있기 때문이다.
- **폴백 스냅샷 선택 세부** (2026-11-27 P5 5-7 D3~D6 사용자 승인)
  - 순서: 요청 대상 월의 유효한 행 → 정확히 1개월 전 대상 월의 유효한 행 → 3단계. 2개월 이상 이전·미래 대상 월은 쓰지 않는다. 같은 달 행이 있어도 쓸 수 없으면 직전 달을 확인한다.
  - 유효 조건: `generated_at` ≤ 지금(앱 Clock, 마이크로초)이고 지금 − `generated_at` ≤ 35일(정확히 35일 유효, 넘으면 제외, 미래 시각은 허용 오차 없이 제외). V4 두 값이 있음(NULL인 V4 이전 행은 제외하고 고치거나 추정하지 않음). 세 버전이 **각각** 지금 버전 이하(하나라도 크면 비정상으로 제외). 공개 필드가 계약 범위 안(금액·소수 자릿수·관측 일수·기준 개월 수·분석 버전 길이·고정비 일정 JSON). 어긋난 행은 보정하지 않고 그 행만 제외한다.
  - 지금보다 오래된 버전의 스냅샷은 장애·입력 한도 폴백에서 `degraded`로 제공할 수 있다. 세 버전 일치 여부·결과 대상 월 일치·결과 기준일 일치는 따로 표시하고, 35일 이내이거나 버전이 같다는 이유로 미해결 `DEAD` 분석까지 반영됐다고 보지 않는다. `low_confidence`는 저장값을 그대로 쓴다.
  - 직전 달 스냅샷의 `predicted_monthly_expense`는 그 달 일수 기준의 참고값이다. 요청 달 일수로 다시 계산하지 않고 요청 달의 예상 지출로 다루지 않는다(런웨이·일일 예산·대시보드에서 쓰는 범위는 P6에서 정한다).
  - (2026-12-01 P6-0 결정 ③ 사용자 승인) 공개 예측 응답에서 직전 달 스냅샷이면 요청 월 예상 지출(`predictedMonthlyExpense`)은 `null`이고, 그 스냅샷의 값은 결과 대상 월의 참고값(`resultPredictedMonthlyExpense`)으로만 준다(API §5.1). 런웨이·두 시뮬레이션은 유효한 직전 달 스냅샷의 장기 예상 지출·고정비 일정·일평균을 참고값으로 쓰고 `degraded`·`snapshotMonth`·`dataAsOfDate`를 함께 표시한다(§3.D). 선택 순서·35일 유효 기간·버전 검증은 바꾸지 않는다.
## 5. 주요 테이블
테이블 목록·역할·컬럼·제약·인덱스는 SCHEMA.md §1~10을 따른다.
- 모든 사용자 데이터 조회는 인증된 `user_id`로 범위를 제한한다. 다른 사용자의 리소스 ID로 접근하면 `404`를 반환한다(존재 여부 노출 방지).
- (PX, 2026-12-09 X0 반영, X1·X6·X7 구현 완료) 역할·이메일 인증 상태에 따른 거부는 `403`이고 소유권 위반은 계속 `404`다(§10.1). 관리자 API는 대상 리소스 id(`userId` 포함)를 경로로 받지만 행위자는 항상 인증 주체다. 관리자도 다른 사용자의 금융 데이터에 접근하지 않는다.
## 6. 에러 코드
| HTTP | 코드 | 상황 |
|---|---|---|
| 400 | `INVALID_FILE_FORMAT` | 지원하지 않는 CSV 형식 |
| 401 | `INVALID_CREDENTIALS` | 로그인 실패 (이메일이 없거나 비밀번호가 틀림, 둘을 구분하지 않음) |
| 409 | `EMAIL_ALREADY_EXISTS` | 회원가입 시 이미 있는 이메일 (대소문자 무시) |
| 413 | `FILE_TOO_LARGE` | 업로드 파일이 10MB 초과 (PY Y0, 2026-12-16 사용자 승인 명세, 미구현 → 2026-12-16 Y2 구현 완료) PY Y2 프로필 사진 2MB 초과도 이 코드다. 문구 "2MB 이하의 이미지 파일을 선택해 주세요."(2026-12-17 PY Y4 최종 사진 문구 3건, 사진 업로드에만 적용·CSV 용량 문구 그대로) (§11.3) |
| 400 | `INVALID_REQUEST` | 입력값 검증 실패 (payday 범위, `Idempotency-Key` 누락 등) |
| 401 | `UNAUTHORIZED` | 인증 없음 또는 토큰 만료 |
| 404 | `RESOURCE_NOT_FOUND` | 리소스가 없거나 다른 사용자의 리소스 (존재 여부를 구분하지 않음, AGENTS.md §5). 공통 문구 "요청한 정보를 찾을 수 없습니다."(경로 없음 포함. 2026-12-28 P7-11C1 사용자 승인, 이전 "리소스를 찾을 수 없습니다."). (2026-12-15 X13 오류 문구 개선, 사용자 승인) 기능별 문구: 공개·관리자 공지 상세 조회 "공지사항을 찾을 수 없습니다.", 거래 조회·수정·삭제·분류 확정 "거래 내역을 찾을 수 없습니다."(없음·다른 사용자·삭제됨 동일, 재삭제는 `204` 그대로), 업로드 상세 조회 "업로드 내역을 찾을 수 없습니다."(없음·다른 사용자 동일). 상태·코드·접근 조건은 그대로다. (2026-12-26 P7-10, 사용자 승인) 관리자 회원 확인과 역할 변경의 대상 사용자 없음은 "회원을 찾을 수 없습니다. 회원 번호를 확인해 주세요."다. 그 밖의 404(공지 변경·알림·점검 안내 등)는 공통 문구이고, 프로필 없음은 기존 F4 문구("등록된 재무 프로필이 없습니다.")다 |
| 409 | `IDEMPOTENCY_KEY_REUSED` | 같은 key로 다른 요청 |
| 409 | `CONCURRENT_MODIFICATION` | 낙관적 락 충돌 (`financial_profiles.version` 또는 `transactions.version` 불일치, 예: 두 탭에서 동시에 급여 수정). 클라이언트는 다시 조회한 뒤 재시도한다 |
| 409 | `TRANSACTION_NOT_EDITABLE` | CSV로 올린 거래를 수정·삭제하려 함 (§2.7) |
| 409 | `IMPORT_IN_PROGRESS` | 사용자의 다른 import가 처리 중 |
| 409 | `DATA_CHANGED` | 예측·런웨이·시뮬레이션 계산 중 데이터(세 버전·프로필 기준일)가 바뀌어 일관된 결과를 만들지 못함 (§1.4 공개 오류 매핑, 2026-12-01 추가). 클라이언트는 다시 조회한다 |
| 422 | `INSUFFICIENT_TRANSACTION_DATA` | 관측 일수 30일 미만. 문구 "분석을 하려면 최소 30일의 거래 데이터가 필요합니다."(2026-12-15 X13 변경, 이전 "분석에 필요한 거래 데이터가 부족합니다."). Core 관측 일수 판정·Analytics 422 변환 모두 같은 30일 조건이다(비동기 예측 단계의 건너뜀 사유는 HTTP 응답이 아님) |
| 422 | `PROFILE_REQUIRED` | 재무 프로필 등록 전에 예측·런웨이·소득 시뮬레이션을 요청함 (§3.0). 문구 "재무정보를 먼저 등록해 주세요."(2026-12-28 P7-11C1 사용자 승인, 이전 "재무 프로필을 먼저 등록하세요.") |
| 422 | `AMOUNT_OUT_OF_RANGE` | 합계·시뮬레이션 결과가 JavaScript 안전 정수 범위를 넘음 (§2.3) |
| 500 | `INTERNAL_ERROR` | 예상하지 못한 서버 오류. 메시지에 내부 정보를 담지 않고 `traceId`만 준다. 문구 "서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요."(2026-12-28 P7-11C1 사용자 승인). 처리 결과를 알 수 없는 변경 요청(회원 탈퇴, 권한 변경, 공지 게시·삭제, 점검 시작·종료 등)에서는 화면이 이 문구 대신 결과 확인 안내를 보여 준다 |
| 400 | `INVALID_TOKEN` | (PX X4·X5. X4 2026-12-10 구현·검증 완료. X5 2026-12-11 구현·검증 완료(DONE)) 재설정·이메일 인증 토큰이 없거나 만료·사용 완료·폐기·목적 불일치·형식 불일치. 어느 경우인지 구분하지 않는다. 문구 "링크가 만료되었거나 사용할 수 없습니다."(2026-12-28 P7-11C2 문구 변경, 상태·코드 그대로), `errors` 없음. 비어 있음·공백만·256자 초과는 이 코드가 아니라 `400 INVALID_REQUEST`(`token`)다 (§10.2·§10.4) |
| 400 | `CURRENT_PASSWORD_MISMATCH` | (PX X3, 2026-12-10 구현·검증 완료(unitTest·전체 integrationTest)) 비밀번호 변경의 현재 비밀번호가 틀림. 인증 실패가 아니므로 401이 아니다. 문구 "현재 비밀번호와 일치하지 않습니다. 다시 입력해 주세요."(2026-12-24 P7-9 보완 사용자 승인, 비밀번호 변경·탈퇴·현재 비밀번호 확인 공통. 이전 2026-12-17 PY Y4 문구는 "현재 비밀번호가 …") (§10.4) (PY Y0, 2026-12-16 사용자 승인 명세, 미구현 → 2026-12-16 Y3 구현 완료) PY Y3 회원 탈퇴의 현재 비밀번호 불일치도 이 코드·문구다 (§11.4) |
| 403 | `FORBIDDEN` | (PX X1·X7, X1 2026-12-10 구현, X7 관리자 API 2026-12-11 DONE, X8 공지 변경의 잠금 후 재확인 2026-12-11 DONE·로컬 커밋) 역할 부족(일반 사용자가 관리자 API 호출, 잠금 후 재확인에서 행위자 권한이 이미 회수됨). 소유권 위반은 404다 (§10.1). 문구: 관리자 API의 보안 규칙 거부와 잠금 후 서비스 재확인 거부는 "관리자 권한이 필요한 기능입니다."(2026-12-15 X13 변경), 그 밖의 거부는 공통 "이 기능을 사용할 권한이 없습니다." 그대로 |
| 403 | `EMAIL_NOT_VERIFIED` | (PX X6, 2026-12-11 DONE·로컬 커밋) 이메일 미인증 사용자가 금융 API를 호출 (§10.4) |
| 409 | `LAST_ADMIN_REQUIRED` | (PX X7, 2026-12-11 DONE, 문구 "관리자는 최소 1명 필요합니다. 다른 사용자에게 관리자 권한을 부여한 후 다시 시도해 주세요."(2026-12-15 X13 변경, 이전 "마지막 관리자의 권한은 회수할 수 없습니다. 다른 관리자를 먼저 지정해 주세요.")) 마지막 관리자의 권한을 회수하려 함 (§10.5) (PY Y0, 2026-12-16 사용자 승인 명세, 미구현 → 2026-12-16 Y3 구현 완료) PY Y3 마지막 관리자의 회원 탈퇴도 이 코드다. 기능별 문구 "관리자는 최소 1명 필요합니다. 다른 사용자에게 관리자 권한을 부여한 후 탈퇴해 주세요." (§11.4) |
| 400 | `TARGET_EMAIL_NOT_VERIFIED` | (PX X7, 2026-12-09 Q7 확정, 2026-12-11 DONE, 문구 "이메일 인증을 완료한 회원에게만 관리자 권한을 부여할 수 있습니다."(2026-12-28 P7-11C2 문구 변경)) 관리자 승격 대상 사용자의 이메일 인증이 끝나지 않음. 요청자 권한 부족(`403 FORBIDDEN`)·요청자 본인 미인증(`403 EMAIL_NOT_VERIFIED`)과 다르다. 입력 형식 오류가 아니므로 `INVALID_REQUEST`를 쓰지 않고 `errors`를 주지 않는다 (§10.5) |
| 409 | `NOTICE_PIN_LIMIT_EXCEEDED` | (PX X8, 2026-12-09 Q5 확정, 2026-12-11 DONE·로컬 커밋, 문구 "고정 공지는 최대 5개까지 게시할 수 있습니다. 다른 공지의 고정을 먼저 해제해 주세요.") 삭제되지 않은 `PUBLISHED` 고정 공지가 이미 5개인데 고정 공지를 하나 더 만들려 함(다른 행의 상태와 충돌. `LAST_ADMIN_REQUIRED`·`IMPORT_IN_PROGRESS`와 같은 409 분류) (§10.6) |
| 429 | `TOO_MANY_REQUESTS` | (PX X2, 2026-12-10 구현) 요청 횟수 제한(엔드포인트 전체·IP·이메일·사용자·overflow 버킷) 초과. `Retry-After` 포함. 재설정 요청의 계정 한도는 예외로 `202`를 유지한다 (§10.3) |
| 503 | `SERVICE_MAINTENANCE` | (PX X9, 2026-12-13 DONE·로컬 커밋) 실제 점검 모드 중 차단 대상 API. `expected_end_at`이 미래이면 `Retry-After` (§10.7) |
| 503 | `SERVICE_STATUS_UNAVAILABLE` | (PX X9, 2026-12-09 Q4 확정, 2026-12-13 DONE·로컬 커밋) 점검 상태를 확인할 수 없음(`UNKNOWN`)이라 차단 대상 API를 통과시키지 않음. `Retry-After: 30` (§10.7) |
| 503 | `RESOURCE_BUSY` | (PX X1·X3~X7, 2026-12-09 Q3 확정, 구현 완료) 계정·역할 변경이 같은 사용자의 CSV 적재 등으로 잠금을 5초 안에 얻지 못해 롤백됨. 아무것도 반영되지 않았다. `Retry-After: 5` (§10.8) |
| 503 | `ANALYTICS_UNAVAILABLE` | 폴백 단계까지 모두 실패 (데이터 부족은 `422`). 현재 구조에서는 도달하지 않는 방어적 경로다(§1.4) |
| 503 | `ANALYSIS_IN_PROGRESS` | 같은 사용자의 분류·이상 판정이 아직 끝나지 않아(`PENDING`·`PROCESSING`) 예측을 만들 수 없음. 장애가 아니다 (§1.4 공개 오류 매핑, 2026-12-01 추가). `Retry-After` 없음. 메시지 "거래 내역을 분석하고 있습니다."(2026-12-18 P7-B 사용자 확정, message만 변경·코드·상태·`Retry-After` 없음·판정·Relay 정책 그대로, 자동 표시 안내는 P7 화면이 준다. 이전 문구 "거래 분석이 아직 완료되지 않았습니다. 잠시 후 다시 조회해 주세요."는 2026-12-03 P6-7d 개선 D4: `PENDING`은 아직 시작 전일 수 있어 "진행 중" 대신 "아직 완료되지 않음". 코드·상태·판정은 그대로) |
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
- **P6 런웨이 계약** (2026-12-01 P6-0): 지출 직후·하루 끝 판정 시점(같은 날 부족·회복), 60개 달력 월(월별 잔액 60개, 기준일이 말일·윤년·월말), `BIWEEKLY` 기준 지급일 전후(과거·미래 anchor, 음수 차이), 정확한 누적과 표시 `DOWN`(−0.40원 → 0, 판정은 내부 값), 각 금액 반영 직후 안전 정수 검사, 회복 없음 `recovery_date = null`, 상태별 null 표, 유효 환산 월급이 현재와 같아지는 경계, 시뮬레이션의 DB 불변(버전·이벤트·스냅샷·알림).
- **fingerprint**: 같은 날 같은 카드·가맹점·금액의 결제와 환불이 둘 다 저장되는지, 취소 행이 원거래와 매칭되는지 테스트한다.
- **분류 오탐**: 식당에서 한 달에 한 번 비슷한 금액을 쓴 3개월 데이터가 `FIXED`가 되지 않는지 테스트한다.
- **오프라인 회귀 검증** (Kaggle D1, CI 제외): `analytics/training/eval_baseline.py`로 **v4 규칙**의 기준값을 다시 확인한다. 기준값(2026-11-24 과거 실행 기록): 이상 판정 17건(변동비 판정 326건 중 5.2%), $8,000·$9,200 공사비 탐지, 반복 감지 오탐 0건, 예측 MAPE 9.6%(18개월, 최대 오차 29.8%). 규칙을 바꾼 뒤 이 값보다 나빠지면 변경을 채택하지 않는다(DATASET.md §5). **현재 상태(2026-12-08):** 과거 도구와 결과 파일(`baseline_v4.json`)은 미확보다. 도구를 재구현해 인공 fixture로 검증했고 과거 도구와 같다고 검증되지 않았다. 평가 지표는 바꾸지 않았다(DATASET.md §2.9). 2026-12-08 실제 D1 회귀 평가 결과(재구현 도구 `reimpl-1`)는 DATASET.md §2.10이다. MAPE 판정은 반올림 전 정확한 값에서 소수 1자리로 **한 번만** 반올림한 값으로 하고, 4자리 표시값을 다시 반올림하지 않는다(이중 반올림 수정, 도구 `eval-baseline-reimpl-2`, 변경 전 엄격 기준 결과는 보고용으로 따로 출력, DATASET.md §2.11). 수정된 도구의 실제 재평가(1회, 계산값 동일)는 DATASET.md §2.12, 신규 회귀 비교 기준선(`analytics/data/processed/eval/baseline_rules-v4.1.json`, Git 제외, 과거 `baseline_v4.json` 복원 아님)과 비교 계약은 DATASET.md §2.14이다(2026-12-08). MAPE 통과 조건 (2026-12-08 사용자 승인 사후 조건 변경: 변경 전 "반올림 전 MAPE ≤ 9.6%", 변경 후 "MAPE를 소수 첫째 자리까지 ROUND_HALF_UP으로 반올림한 값 ≤ 9.6%". 사유: 과거 기록 정밀도가 소수 첫째 자리이고 과거 반올림 전 값이 없음. D1 기존 기록 재현 목적에만 적용하며 일반 예측 성능 기준이 아니다. DATASET §2.10). 2026-12-08 실제 D1 평가 결과는 DATASET.md §2.10.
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
- **PX (2026-12-09 X0 반영):** 계약은 §10. X0에서 확인 대기였던 Q1~Q8과 미확정 U1(엔드포인트 전체 요청 한도)은 2026-12-09 사용자 승인으로 모두 확정되었다(결정 기록 PLAN PX 절 "E.7").
- ~~REST API와 FastAPI DTO 계약~~ → **작성됨: `API.md`** (2026-11-24). 프론트엔드 Vue, Access 토큰만, 거래 수정·삭제 없음, 외부 camelCase / 내부 snake_case, 커서 페이지네이션. 이 문서(§3)의 필드명은 DB·내부 API 이름이고, 외부 이름은 API.md §8.1 매핑을 따른다.
- ~~ML 학습 범위~~ → **결정됨 (2026-11-24): 머신러닝 제외.** 분류·예측·이상 탐지는 이 문서의 규칙·통계 기준선으로만 구현한다. Analytics 서버는 학습 모델을 로딩하지 않는다(DATASET.md §3).
## 10. PX 백엔드 추가 확장 계약 (2026-12-09 X0 명세 반영, **X1~X12 DONE, X13~ 미구현**) → **2026-12-15 X13·X14까지 DONE**
> **상태:** 이 절은 PX(PLAN §3 "PX")의 기능 계약이다. **X1~X9는 구현됐고(DONE, X9는 2026-12-13 로컬 커밋), X10은 2026-12-14 로컬 커밋으로 DONE이며(동작 변화 없는 리팩터링, §10.9), X11은 2026-12-14 로컬 커밋으로 DONE이다. X12는 2026-12-14 로컬 커밋으로 DONE이며(커밋 전 소득 유형 전환 6×6 검증 보완), X13~X14는 아직 구현되지 않았다.** (2026-12-14 X12: 이전 문구 "X11~X14는 아직 구현되지 않았다"가 X11 DONE을 반영하지 못해 고쳤다) 구현되지 않은 X 단계의 계약은 그 단계 구현이 끝나기 전까지 §1~§9 계약과 현재 코드가 유효하다. 표기: **[확정]** 2026-12-09 사용자 승인 정책(R7~R24·D1~D16·S 방향). **[확정 Qn·U1]** X0에서 확정안으로 적었다가 2026-12-09 추가 승인으로 확정된 세부 계약(PLAN PX "E.7"). 2026-12-09 기준 PX 절에 확인 대기·미확정 항목은 없다. R·S·D 번호의 원래 정의와 결정 이력은 PLAN PX 절 "E"가 기준이다. DB는 SCHEMA §12, API는 API §9, 잠금·보안 규칙은 AGENTS §2·§5가 기준이다. (2026-12-29 P8-F 정리: X13·X14는 2026-12-15 DONE이다. 이 절의 기능은 모두 구현돼 있다.)
### 10.1 인증·인가 (X1, R7·R8·R15) [확정]
- **인증 순서** (인증이 필요한 모든 요청): ① JWT 서명·`exp` 검증(기존, 시각 허용 오차 0) → ② `sub` 양의 정수(기존) → ③ `ver` 클레임이 있고 0 이상의 정수 → ④ `users` PK를 **요청당 1회** 조회(잠금 없음, 캐시 없음): 행이 없거나 `token_version ≠ ver`이면 401 → ⑤ 조회한 `role`로 권한을 만들고 `email_verified_at`으로 인증 상태를 판단한다.
- **응답 구분**
  | 상황 | 응답 |
  |---|---|
  | 토큰 없음·위조·만료, `ver` 없음(PX 이전 발급 토큰 포함), `token_version` 불일치, 사용자 없음 | `401 UNAUTHORIZED` |
  | 관리자 API(`/api/v1/admin/**`)를 `ROLE_ADMIN`이 아닌 사용자가 호출 | `403 FORBIDDEN` |
  | 이메일 미인증 사용자가 금융 API 호출 (X6부터, §10.4) | `403 EMAIL_NOT_VERIFIED` |
  | 다른 사용자의 리소스·없는 리소스 | `404 RESOURCE_NOT_FOUND` (기존 유지, AGENTS §5) |
  | 인증 조회(④) 중 DB 오류 | `500 INTERNAL_ERROR`. 인증을 통과시키지 않고(fail-closed), 401·403·`INVALID_CREDENTIALS`로 바꾸지 않는다. 로그인 중 DB 오류도 `500`이다 |
- **판정 순서:** 401 → 점검 503(§10.7) → 403 → 404·업무 오류. 403과 404는 섞지 않는다. 403은 역할·이메일 인증 상태로만, 404는 소유권·존재 여부로만 쓴다.
- **동작 변경 (X1):** 지금은 `GET /api/v1/me`만 "사용자 없음 → 401"이다. X1부터는 모든 인증 API가 같다. `ver`가 없는 기존 JWT는 401이라 X1 적용 후 한 번 다시 로그인해야 한다(최대 60분 영향).
- **`token_version` 증가 조건:** 비밀번호 변경, 비밀번호 재설정, 모든 기기 로그아웃, 관리자 승격(최초 지정 포함), 관리자 권한 회수, 그 밖에 승인된 경로의 **실제** 역할 변경. 같은 역할로 바꾸는 요청(no-op)은 올리지 않는다. 재무 프로필·거래·분석 결과 변경, 이메일 인증 완료는 올리지 않는다(인증 상태는 요청마다 다시 읽는다).
- **분석 버전과 분리:** `token_version`은 `ledger_version`·`analysis_version`·프로필 `version`과 별개다. 올려도 Outbox 이벤트를 만들지 않고, §3.0 불변 조건("버전을 올리는 트랜잭션은 `FORECAST`까지 이벤트를 기록한다")의 대상이 아니다.
- **역할 변경과 JWT:** 역할 변경과 `token_version` 증가, 감사 기록은 한 트랜잭션이다(§10.5). 그래서 일반 사용자일 때 받은 JWT는 승격 뒤 401이 되고, 관리자 권한은 다시 로그인해 받은 새 토큰부터 쓴다. 회수된 관리자의 기존 토큰도 401이다.
- **로그인 경쟁 방지:** 로그인은 `id`·`password_hash`·`token_version`을 **한 번의 SELECT**로 읽고, 비밀번호 검증에 성공하면 그때 읽은 버전으로 `ver`를 넣는다. 검증 뒤 버전을 다시 읽지 않는다. `password_hash`를 바꾸는 모든 UPDATE는 **같은 문장에서** `token_version = token_version + 1`을 한다. 그래서 이전 비밀번호로 검증한 로그인이 새 버전의 토큰을 받는 경로가 없다.
- **한계:** 이미 인증을 통과해 실행 중인 요청은 토큰 무효화로 즉시 취소되지 않고 끝까지 처리된다. 민감한 관리자 쓰기(역할 변경)는 잠금을 얻은 뒤 행위자 권한을 다시 확인한다(§10.5).
- **관리자의 금융 데이터 접근 금지 (PX 고정 조건):** 관리자도 `/api/v1/me/**`에서는 자기 데이터만 본다. 다른 사용자의 거래·프로필·잔액·알림·분석 결과를 조회·수정하는 API, 대리 로그인, 다른 사용자 비밀번호 강제 초기화는 만들지 않는다.
### 10.2 계정 토큰과 메일 발송 (X2, R11·R17·R18, D3·D9)
- **토큰 [확정]:** CSPRNG(`SecureRandom`) 32바이트를 Base64URL(패딩 없음)로 만든다. DB에는 SHA-256 해시(소문자 16진 64자)만 저장한다. 목적(`purpose`)은 `EMAIL_VERIFICATION`(유효 24시간)과 `PASSWORD_RESET`(유효 15분)이다. 사용자·목적마다 미소비 토큰은 하나다(SCHEMA §12.2 부분 UNIQUE).
- **발급 [확정]:** ① `users` `FOR NO KEY UPDATE` → (요청 제한의 DB 조건 확인, §10.3) → ④ 같은 목적의 미소비 토큰 `revoked_at` 설정 → 새 행 INSERT → 커밋 → **커밋 후** 메일을 큐에 넣는다.
- **소비 [확정]:** ① `users` `FOR NO KEY UPDATE` → ④ `UPDATE ... SET used_at = :now WHERE token_hash = :h AND purpose = :p AND used_at IS NULL AND revoked_at IS NULL AND expires_at > :now`. 0건이면 롤백하고 `400 INVALID_TOKEN`. 만료·사용 완료·폐기·위조·목적 불일치를 구분하지 않는다. 동시 소비 요청은 하나만 성공한다.
- **원문 토큰 [확정]:** 메모리에만 있다. DB·로그·Outbox·감사 기록·오류 응답에 남기지 않는다. 링크는 설정값 `app.frontend.base-url` + 경로 + `#token=<원문>`(URL 프래그먼트)로만 만든다. 요청의 Host 헤더는 쓰지 않는다. 로컬은 HTTP라는 한계를 기록하고, 운영에는 HTTPS가 필수다.
- **발송 구조 [확정]:** 비즈니스 로직은 `AccountMailSender` 인터페이스에만 의존한다. 구현은 `spring-boot-starter-mail` 방향이다(D3. 실제 의존성 추가와 Mailpit 다운로드는 X2에서 별도 승인). 커밋 후 전용 실행기(작업자 1, 큐 상한 100)로 보낸다. SMTP 호출은 트랜잭션 밖이고 연결·읽기·쓰기 타임아웃은 각 5초다(2026-12-10 X2 사용자 확정). 발송 재시도는 하지 않는다. Outbox는 원문 토큰을 저장해야 하므로 쓰지 않는다.
- **운영 안전 [확정]:** 메일 구현이 설정되지 않으면 기동을 실패시킨다. 링크를 로그에 쓰는 개발용 구현은 만들지 않는다. 자동 테스트는 테스트 소스의 인메모리 캡처 구현만 쓴다. 실제 SMTP 수신 검증은 옵트인 GreenMail 검증(같은 테스트 JVM, 127.0.0.1, 동적 포트, Gradle `smtpVerification`, 별도 승인 실행)으로 한다(R18). GreenMail(`com.icegreen:greenmail:2.1.17` core)은 테스트 전용 도구로만 허용하고 운영 의존성으로 쓰지 않는다(S12). Docker·Testcontainers 금지와 테스트 DB 보호 정책은 그대로다. 실제 외부 SMTP는 별도 승인 후에만 쓴다. (2026-12-10 변경 이력(사용자 승인): Mailpit v1.34.1 ZIP은 공식 배포처에서 받아 체크섬 일치를 확인했으나, Windows Smart App Control이 서명 없는 `mailpit.exe` 실행을 막았다. Windows 보안 정책은 약화하지 않기로 결정했고(해제·우회 안 함), 실제 SMTP 검증 조건 삭제도 채택하지 않았다. 대신 같은 테스트 JVM 안의 GreenMail SMTP 서버로 실제 SMTP 검증을 대체한다. 기존 Mailpit 클래스는 상위 `@DynamicPropertySource`가 `app.mail.sender=smtp`를 `capture`로 덮어쓰는 문제가 있었다(실행 재현이 아니라 읽기 전용 소스 분석으로 발견). 실제 SMTP 검증 기준은 낮추지 않았다. 이전 문구: "수동 검증은 Mailpit을 쓴다(R18). GreenMail은 PX 범위에서 뺀다(S12)")
- **발송 실패 계약 [확정 Q1]**
  | 상황 | 토큰 상태 | 응답 | 기록 | 사용자 재시도 |
  |---|---|---|---|---|
  | 커밋 후 큐 등록 실패(큐 상한 100 포화 포함) | 커밋된 토큰은 만료·소비·폐기 전까지 그대로 둔다. 메일이 나가지 않았으므로 원문을 받은 사람은 없다 | 이미 정한 응답 유지(`202`·`201`·`204`) | WARN 로그(아래 형식) | 다시 요청한다(§10.3 한도 그대로). 재요청은 이전 토큰을 폐기하고 새 토큰을 발급한다 |
  | SMTP 실패·타임아웃 | 위와 같다. **SMTP 호출 실패가 미전달을 확정하지 않는다**: 메일 서버가 이미 받았을 수 있으므로 그 토큰이 쓰일 수 없다고 단정하지 않는다. 수신된 링크는 만료 전까지 정상 동작한다 | 위와 같다 | 위와 같다 | 위와 같다 |
  | 이전 토큰을 폐기하고 새 토큰을 발급했는데 새 메일이 실패 | 이전 토큰은 폐기, 새 토큰은 위 두 줄과 같다 | 위와 같다 | 위와 같다 | 다시 요청한다 |
  | 비밀번호 재설정 성공 안내 메일 실패(S7) | 재설정은 이미 커밋됐고 **롤백하지 않는다** | `204` 유지 | 위와 같다 | 없음 |
  | 서버 종료로 큐에 남은 발송이 사라짐 | 첫 줄과 같다 | — | 없음(메모리 큐 한계) | 다시 요청한다 |
  - 원문 토큰은 메일 본문을 만드는 동안 메모리에만 있고 영속 저장하지 않는다. 로그·Outbox·감사 기록에도 남기지 않는다. 자동 재발송은 하지 않는다. 발송 결과 컬럼(`mail_sent_at` 등)과 영속 메일 큐는 만들지 않는다.
  - **WARN 로그 형식:** 단계(`ENQUEUE`·`SEND`), 목적(`purpose` 또는 `RESET_SUCCESS_NOTICE`), 내부 `account_tokens.id`(성공 안내 메일은 없음), 예외 **클래스 이름**만 남긴다. 예외 메시지·스택 트레이스·원인 사슬의 메시지는 남기지 않는다(SMTP 예외 메시지에 수신 주소가 들어갈 수 있다). 실행기의 처리되지 않은 예외 처리기도 같은 규칙이고, 발송 예외를 요청 스레드나 전역 예외 처리기로 넘기지 않는다. 수신 이메일·토큰·링크·비밀번호는 어떤 수준의 로그에도 없다.
  - 메일 실패를 이유로 요청 제한 카운트를 초기화하거나 건너뛰지 않는다. 재요청에도 §10.3 한도와 DB 기준 한도(재설정 계정 1시간 3회, 인증 메일 60초 간격·1시간 3회)가 그대로 적용된다.
  - `202` 응답은 접수만 뜻하며 실제 발송·수신을 보장하지 않는다. 메일 장애는 로그인·비밀번호 변경·금융 기능을 막지 않는다. X6 이후 미인증 사용자의 금융 API가 막혀 있는 것은 의도된 동작이다.
### 10.3 요청 횟수 제한 (X2, R16, D2·D8)
- **개별 한도 [확정]** (2026-12-09 PX 보완 분석 §20 수치 복원, 수치 변경 없음)
  | 정책 | 키 | 한도 | 저장소 | 초과 시 |
  |---|---|---|---|---|
  | 로그인 | IP | 1분에 10회 | 메모리 | `429 TOO_MANY_REQUESTS` |
  | 로그인 실패 | 정규화 이메일 | 15분에 실패 5회 (실패만 센다) | 메모리 | `429`. 계정 잠금은 하지 않는다 |
  | 비밀번호 재설정 요청 | IP | 1시간에 5회 | 메모리 | `429` |
  | 비밀번호 재설정 요청 | 계정 | 1시간에 3회 | `account_tokens` 생성 건수 | **조용히 무시하고 `202` 유지**(계정 존재 비노출) |
  | 재설정 확인·이메일 인증 확인 | IP | 15분에 10회 | 메모리 | `429` |
  | 재설정 링크 확인(2026-12-28) | IP | 15분에 30회 | 메모리 | `429` |
  | 이메일 인증 메일 재요청 | 사용자 | 60초 간격, 1시간에 3회 | `account_tokens` 생성 건수 | `429` |
  | 비밀번호 변경의 현재 비밀번호 불일치 | 사용자 | 15분에 5회 (불일치만 센다) | 메모리 | `429` |
  - "재설정 확인·이메일 인증 확인"은 원 설계 표의 한 줄 그대로 **하나의 정책 단위**다. 두 확인 엔드포인트가 같은 IP 카운터를 함께 쓴다.
  - (X5, 2026-12-11 결정 3) 이메일 인증 메일 재요청의 사용자 한도는 회원가입 때 발급한 토큰과 사용·폐기·만료된 발급 이력을 모두 센다. 정확히 60초 뒤는 허용하고, 정확히 1시간 전 발급은 세지 않는다. 이미 인증된 사용자의 재요청(`204`)은 이 DB 한도를 확인하지 않지만 전체 한도(60/1분)에는 센다. 이메일 인증 확인은 X4 재설정 확인과 같은 `TOKEN_CONFIRM_IP` 버킷을 쓰고 새 IP 버킷을 만들지 않는다.
- **엔드포인트 전체 한도 [확정 U1]** (2026-12-09 사용자 결정. 운영 측정값이 아니라 **단일 인스턴스 기준 초기 설정값**이다. X13에서 요청당 사용자 조회 비용·요청 제한 처리 비용과 함께 적절성을 검토한다)
  | 엔드포인트 | 전체 한도 |
  |---|---|
  | `POST /api/v1/auth/login` | 1분에 120회 |
  | `POST /api/v1/auth/password-reset/request` | 1시간에 120회 |
  | `POST /api/v1/auth/password-reset/confirm` | 1분에 120회 |
  | `POST /api/v1/auth/password-reset/verification` (2026-12-28) | 1분에 120회 |
  | `POST /api/v1/auth/email-verification/confirm` | 1분에 120회 |
  | `POST /api/v1/auth/email-verification/request` | 1분에 60회 |
  | `PUT /api/v1/me/password` | 1분에 60회 |
  - 엔드포인트마다 별도 버킷 1개(키 없음, 고정 6개)다. 저장소 포화와 관계없이 **평소에도 항상** 적용한다. 초과하면 `429 TOO_MANY_REQUESTS`이고 재설정 요청도 예외 없이 `429`다(전체 한도는 계정과 무관하므로 존재를 드러내지 않는다).
  - (PY Y0, 2026-12-16 사용자 승인 명세, 미구현 → 2026-12-16 Y1~Y3 구현 완료, 2026-12-29 기준 엔드포인트 전체 버킷은 7개(P7-11B에서 재설정 링크 확인 추가)) PY는 엔드포인트 전체 버킷을 추가하지 않는다(고정 6개 유지, 2026-12-16 사용자 확정). 집계 기준 구분: ① 엔드포인트 전체 버킷(키 없음, 고정 6개)은 해당 엔드포인트의 모든 요청을 서비스 전체에서 하나로 센다 — PY는 추가하지 않는다. ② 사용자별 키 정책은 키(사용자 id)마다 따로 센다 — 사진 업로드 `PROFILE_IMAGE_UPLOAD_USER`(1시간 10회, 결과와 관계없는 시도 수, 예약·되돌림 없음)를 추가하고, 회원 탈퇴는 기존 `CURRENT_PASSWORD_MISMATCH_USER`(15분 불일치 5회, BCrypt 전 예약·일치 시 같은 창이면 되돌림)를 비밀번호 변경과 공유한다. 키 정책은 5 → 6개. ③ overflow 버킷은 키 저장소(10,000개) 포화 때 새 키를 대신 세는 키 정책별 공용 버킷이다 — 키 정책 수와 같이 5 → 6개. 탈퇴와 비밀번호 변경을 번갈아 호출해도 합계 5회를 넘을 수 없다. IP 한도는 추가하지 않고, 로그인·비밀번호 재설정 요청 제한은 바꾸지 않는다(§11.6).
  - (2026-12-24 P7-9 보완, 사용자 승인·구현) 현재 비밀번호 확인 API(§11.4)의 시도 한도 `PASSWORD_VERIFICATION_USER`(사용자별 15분 10회, 일치·불일치 모두 세고 되돌리지 않음)를 추가했다. 키 정책과 overflow 버킷은 6 → 7개다. 불일치는 비밀번호 변경·탈퇴와 같은 `CURRENT_PASSWORD_MISMATCH_USER`를 쓰므로 세 API를 번갈아 불러도 합계 15분 5회다. 엔드포인트 전체 버킷은 6개 그대로다.
  - (2026-12-26 P7-10 보완, 사용자 승인·구현·자동 검증 완료, 2026-12-27 실제 API 검증) 회원 확인 API(§10.5)의 한도 `ADMIN_USER_LOOKUP_USER`(관리자별 15분 20회)를 추가했다. 없는 회원 조회도 세고 되돌리지 않는다. 키 정책과 overflow 버킷은 7 → 8개, 엔드포인트 전체 버킷은 6개 그대로다.
  - (2026-12-28 사용자 승인, P7-11B 구현, P7-11 DONE, 실제 API 확인 범위는 HANDOFF §9.117) 재설정 링크 확인(§10.4)에 전체 1분 120회와 IP 15분 30회를 추가했다. 이메일 인증 확인과 함께 쓰는 `TOKEN_CONFIRM_IP`와 따로 세므로, 링크를 여러 번 열어도 최종 재설정의 한도가 줄지 않는다. 엔드포인트 전체 버킷은 6 → 7개, 키 정책과 overflow 버킷은 8 → 9개다.
  - 로그인 실패(이메일)·현재 비밀번호 불일치 한도는 실패 횟수 제한이며 전체 요청 횟수 제한과 별개로 센다.
- **검사 순서 [확정 U1]:** 한 요청에 적용되는 한도 중 **하나라도** 초과하면 그 계약대로 처리하고 뒤 단계로 가지 않는다.
  1. 기존 인증(인증 필요 엔드포인트, §10.1) → 점검 판정(§10.7).
  2. 엔드포인트 전체 한도 → 3. IP 한도(해당 엔드포인트만). 2·3은 요청 본문을 읽기 전에 한다.
  4. 요청 형식 검증(`400`).
  5. 이메일·사용자 키 한도(로그인 실패, 현재 비밀번호 불일치)의 **예약**(아래).
  6. 비용이 큰 작업: BCrypt 계산, DB 트랜잭션(DB 기준 한도 확인·토큰 발급은 `users` 잠금 안), 커밋 후 SMTP 큐 등록.
  7. 결과 반영: 로그인 성공·현재 비밀번호 일치면 5의 예약을 되돌리고, 실패·불일치면 그대로 둔다.
  - 앞 단계에서 통과하며 센 카운트는 뒤 단계에서 거부되어도 되돌리지 않는다(5의 예약만 예외).
- **창과 카운트 [확정 Q2]:** 메모리 한도는 고정 창이다. 창 시작 = 주입받은 `Clock`의 epoch 초를 창 길이로 내린 값(`floor(now / L) × L`)이고 창 끝은 시작 + L이다(제외). 카운트 갱신은 `ConcurrentHashMap.compute` 안에서 원자적으로 한다: 저장된 창이 지났으면 새 창 0부터 시작하고, 현재 카운트가 한도 미만이면 1 올리고 허용, 한도 이상이면 올리지 않고 거부한다. 그래서 동시 요청도 한 창에서 한도를 넘겨 허용되지 않는다.
  - 실패 횟수 한도(5)는 BCrypt 전에 같은 방식으로 1을 **예약**하고, 성공·일치로 끝나면 같은 창일 때만 1을 되돌린다(창이 바뀌었으면 되돌리지 않는다). 그래서 동시 로그인 시도도 한 창에서 실패 5회를 넘겨 BCrypt까지 가지 않는다.
  - 고정 창이라 창 경계 앞뒤로 최대 2배까지 몰릴 수 있다(한계).
- **`Retry-After` [확정 Q2·U1]:** 거부한 한도의 창 끝까지 남은 초를 올림한 값이고 최소 1이다. DB 기준 한도(인증 메일 재요청)는 다음 발급이 가능해지는 시각까지 남은 초(올림, 최소 1)다. 재설정 계정 한도는 `202`라 헤더가 없다. 재설정 요청의 잠금 대기 초과(§10.8 예외, 2026-12-10 확정)도 `202`라 헤더가 없다.
- **키 정규화 [확정]:** IP는 `getRemoteAddr()`를 `InetAddress`로 정규화하고 `X-Forwarded-For`는 믿지 않는다(`forward-headers-strategy` 기본값 유지). 이메일은 `trim` 후 `Locale.ROOT` 소문자.
- **계정 존재 비노출 [확정]:** 전체·IP·이메일 키 카운트는 계정이 있든 없든 같은 키로 똑같이 센다. 재설정의 계정 한도(DB)는 존재하는 계정에만 적용되지만 응답은 항상 같은 `202`다. DB 기준 한도 확인과 토큰 발급은 `users` 잠금 안의 같은 트랜잭션에서 한다. 인증된 사용자용 엔드포인트(비밀번호 변경, 인증 메일 재요청)는 기존 인증 계약 그대로다.
- **키 상한과 포화 [확정 Q2, D8]:**
  - 개별 키(IP·이메일·사용자)는 합쳐서 최대 10,000개다. 키 수는 별도 `AtomicInteger`로 관리한다.
  - **새 키 생성:** `compute`의 "키 없음" 분기 안에서만 compare-and-set 예약(10,000 미만일 때만 1 증가)을 한다. 같은 키를 동시에 만들려는 요청은 `compute`가 한 번에 하나씩 처리하므로 예약은 한 번만 일어난다. 예약 뒤 항목 생성이 예외로 끝나면 `finally`에서 예약을 되돌린다.
  - **만료 키 제거:** 창이 끝난 항목은 `compute`(또는 `remove(key, 기존 항목)`)로 지우고, 실제로 지운 경우에만 1 감소한다. 같은 항목을 두 번 지우거나 이미 다시 만들어진 항목을 지우지 않으므로 중복 차감이 없다. 조회 때와 주기 정리 때 같은 방식이다.
  - **포화:** 예약에 실패하면 만료 키를 정리하고 한 번 더 예약한다. 그래도 실패하면 새 일반 키를 만들지 않고 그 **정책 단위의 공용 overflow 버킷**으로 센다. overflow 버킷은 개별 키 정책마다 1개(로그인 IP, 로그인 실패 이메일, 재설정 요청 IP, 확인 IP, 현재 비밀번호 불일치 = 고정 5개)이고 기동 때 만들며, 한도·창·예약 규칙은 그 정책과 같다. overflow 버킷과 전체 한도 버킷(6개)은 10,000 상한 밖의 고정 항목이라 늘어나지 않는다. 전체 메모리 항목 수는 최대 10,000 + 11이다.
  - 이미 등록된 키는 포화 중에도 자기 카운트로 제한된다. 새 키가 개별 한도를 우회하지 못한다.
  - **한계:** 포화 중에는 같은 overflow 버킷을 쓰는 새 정상 사용자도 함께 제한될 수 있다.
- **한계 [확정]:** 메모리 카운터는 서버를 재시작하면 초기화되고 인스턴스마다 따로 센다. Redis나 새 요청 제한 테이블은 도입하지 않는다. 이번에 새 외부 인프라는 추가하지 않는다.
### 10.4 계정 기능 (X1·X3~X6, R10·R12~R14, S6·S7) [확정]
- **모든 기기 로그아웃 (X1, S6):** `token_version + 1`, `204`. 현재 토큰도 무효다.
- **비밀번호 변경 (X3, R10):** ① 트랜잭션 밖에서 현재 해시를 읽어 `currentPassword`를 확인한다(틀리면 `400 CURRENT_PASSWORD_MISMATCH`, §10.3 한도). ② 새 비밀번호가 현재와 같으면 `400 INVALID_REQUEST`(`newPassword`). ③ 트랜잭션 밖에서 새 해시를 계산한다. ④ 짧은 트랜잭션에서 `users` `FOR NO KEY UPDATE`(§10.8 잠금 대기 제한) → `password_hash`가 ①에서 읽은 값과 같을 때만 해시 갱신 + `token_version + 1`(다르면 `409 CONCURRENT_MODIFICATION`) → 미사용 `PASSWORD_RESET` 토큰 폐기. 성공하면 `204`이고 현재 토큰도 무효라 다시 로그인한다. 새 비밀번호 규칙은 회원가입과 같다(API §2.4).
- **비밀번호 재설정 (X4, R11·R13, S7):** 요청은 계정 존재 여부와 관계없이 항상 같은 `202`와 같은 본문이다. 확인은 트랜잭션 밖에서 새 해시를 계산한 뒤 §10.2 소비 절차로 토큰을 소비하고, 같은 트랜잭션에서 해시 갱신·`token_version + 1`·같은 목적의 다른 토큰 폐기·`email_verified_at`이 NULL이면 현재 시각으로 설정(R13: 재설정 토큰 소비 성공은 메일 소유 증명)을 한다. 성공하면 `204`, 커밋 후 성공 안내 메일(S7). 관리자 계정에도 같은 정책을 적용하고, 재설정 요청만으로 계정을 잠그지 않는다.
- **재설정 링크 확인 (2026-12-28 사용자 승인, P7-11B 구현, P7-11 DONE, 실제 API 확인 범위는 HANDOFF §9.117):** `POST /api/v1/auth/password-reset/verification`은 메일 링크의 토큰을 지금 쓸 수 있는지만 확인한다. 유효하면 `204`, 없음·만료·사용·폐기·목적 불일치는 구분 없이 `400 INVALID_TOKEN`이다. 재설정 확인과 같은 형식 검사와 읽기 전용 조회를 쓰며 잠금, 토큰 소비, 비밀번호 변경, 메일 발송, DB 변경이 없고 회원 정보를 주지 않는다. 이 결과는 재설정 확인의 검사를 대신하지 않는다. 확인한 뒤 만료·사용·폐기된 토큰은 최종 재설정에서 거부한다.
  - **X4 세부 (2026-12-10 사용자 확정, 구현·검증 완료, X4 DONE):**
    - 요청 본문 `email`은 `@NotBlank`·`@Email`·100자 이하(회원가입과 같음). 조회는 기존 로그인과 같은 대소문자 무시 조회이고 정규화 방식은 바꾸지 않는다. 메일은 저장된 주소로 보낸다.
    - 계정 한도(최근 1시간 `created_at > now − 1h` 발급 3건, 사용·폐기 토큰 포함)를 넘으면 발급·폐기 없이 같은 `202`이며 기존 유효 토큰은 그대로 쓸 수 있다. 발급하면 같은 목적의 이전 미사용 토큰을 폐기한다(활성 토큰 최대 1개).
    - 확인 본문 `token`이 null·빈 값·공백만·256자 초과면 `400 INVALID_REQUEST`(`token`). 그 밖에 쓸 수 없는 값은 모두 `400 INVALID_TOKEN`이고 이유를 구분하지 않는다. 발급될 수 없는 형식(43자 base64url이 아님)은 DB 조회·BCrypt 없이 거부할 수 있다. trim·정규화하지 않는다. 사전 조회에서 후보가 없으면 BCrypt를 계산하지 않는다.
    - 새 비밀번호가 기존과 같아도 허용한다(X3 같은 비밀번호 거부 규칙은 재설정에 적용하지 않음). 토큰을 소비하고 새 BCrypt 해시·`token_version + 1`·다른 재설정 토큰 폐기·성공 안내 메일은 그대로다.
    - 확인 트랜잭션: `lock_timeout` → 토큰 후보 조회 → `users` `FOR NO KEY UPDATE` → 조건부 소비 → 해시·`token_version + 1`·`email_verified_at = COALESCE(email_verified_at, now)` 갱신(정확히 1행이 아니면 롤백·`500`) → 다른 재설정 토큰 폐기 → 커밋 후 안내 메일. 이메일 인증 토큰은 바꾸지 않는다.
    - 재설정 요청의 잠금 대기 초과는 §10.8 예외에 따라 같은 `202`다. 확인은 `503 RESOURCE_BUSY`다.
- **서비스 표시 이름 (2026-12-10 사용자 확정):** 영문 `FinScope`, 한글 `핀스코프`, 부제 "Personal Finance Analytics", 한글 소개 "소비 패턴을 분석해 미래 재무 상태를 예측하는 서비스". 사용자에게 보이는 메일 제목·본문에 쓴다(예 `[FinScope] 비밀번호 재설정 안내`). 저장소·패키지·DB·설정 키 등 내부 식별자 `soloProject`·`soloproject`와 발신 주소 `no-reply@soloproject.test`는 바꾸지 않는다.
- **이메일 인증 (X5, R12):** 회원가입 트랜잭션에서 인증 토큰을 INSERT하고 커밋 후 발송한다(발송에 실패해도 가입은 성공, 가입 응답은 기존 그대로). 재요청은 **인증된 본인만** 할 수 있고(이메일 열거 방지), 이미 인증됐으면 `204` no-op, 아니면 `202`. 확인은 인증 없이 토큰으로 하며 성공하면 `email_verified_at`을 설정하고 `204`. X5에서는 아직 아무것도 막지 않는다.
  - **X5 세부 (2026-12-11 사용자 확정 결정 1~10, 구현·관련 통합·실제 SMTP 검증 완료, X5 DONE):**
    - **회원가입 (결정 5·6):** 기존 회원가입 트랜잭션에서 사용자 INSERT 뒤 새 사용자 자기 행을 `users` `FOR NO KEY UPDATE`로 잠그고 최초 인증 토큰을 발급한다(§10.2 발급 절차). 회원가입에는 새 `lock_timeout`을 두지 않고 기존 회원가입 계약(`201`·응답 필드·`409`)을 그대로 둔다. 토큰 INSERT가 실패하면 회원가입 전체를 롤백하고 공통 `500`이며 메일은 없다(`409`로 바꾸지 않음). 커밋 후 큐 등록·SMTP 실패는 `201`과 커밋된 사용자·토큰을 유지한다(§10.2 Q1).
    - **중복 이메일 문구 (2026-12-11 확정):** `409 EMAIL_ALREADY_EXISTS`의 응답 문구는 "이미 등록된 이메일입니다. 다른 이메일을 입력해 주세요."다(코드·상태는 그대로, 토큰·메일 없음).
    - **재요청 (결정 1·3):** 인증 → 전체 요청 제한 → 트랜잭션 시작 → `SET LOCAL lock_timeout` → `users` `FOR NO KEY UPDATE` → 이미 인증이면 `204`(본문 없음, 토큰·메일·DB 한도 확인 없음) → 사용자별 DB 한도 확인(거부하면 기존 토큰 그대로) → 같은 목적 기존 미소비 토큰 폐기·새 토큰 INSERT → 커밋 후 메일 → `202`. `202` 본문은 `{"message":"인증 메일 발송을 요청했습니다. 메일이 오지 않으면 스팸 메일함을 확인하거나 1분 후 다시 요청해 주세요. 인증 메일은 1시간 이내 최대 3회 발급할 수 있습니다."}`이다.
    - **사용자별 발급 한도 (결정 3):** 회원가입 때 발급한 토큰도 센다. 사용·폐기·만료된 발급 이력도 센다. 마지막 발급 후 60초가 지나야 하고(정확히 60초 뒤 허용), 최근 1시간(`created_at > now − 1h`, 정확히 1시간 전 발급은 세지 않음) 발급이 3건 미만이어야 한다. 거부는 `429 TOO_MANY_REQUESTS`이고 `Retry-After`는 다음 발급이 가능한 실제 시각까지 남은 초다: 걸린 제한들의 해제 시각(마지막 발급 + 60초, 최근 1시간 중 세 번째로 최근 발급 + 1시간) 중 늦은 것, 올림, 최소 1. 60·3600으로 고정하지 않는다.
    - **제한 안내 문구 (2026-12-11 확정):** 60초 간격 "1분 후 다시 요청해 주세요.", 1시간 한도 "1시간 이후 다시 요청해 주세요."(둘 다 걸리면 1시간 문구). 전역 요청 제한 문구와 X4 문구는 바꾸지 않는다. **구현 상태:** 1단계(2026-12-11)에는 `Retry-After`와 사용자 지정 문구를 함께 담는 `ApiException` 생성 경로가 없어 응답 문구가 공통 문구였다(이력). 같은 날 후속 승인(A안)으로 `ApiException.withRetryAfter(ErrorCode, String, long)`를 추가해 사용자별 발급 한도 `429`가 위 확정 문구를 응답 `message`로 준다(코드·상태·`Retry-After` 계산은 그대로, 기존 `withRetryAfter(ErrorCode, long)`·전역 처리기·공통 요청 제한 문구 불변). 단위 테스트로 확인, 통합 테스트 단언은 작성만(미실행).
    - **확인 (결정 2·4·7):** 본문 `token`이 null·빈 값·공백만·256자 초과면 `400 INVALID_REQUEST`(`token`), 그 밖의 형식 오류(43자 Base64URL이 아님, 앞뒤 공백 포함)는 DB 조회 없이 `400 INVALID_TOKEN`이다. 엄격 DTO라 알 수 없는 필드는 `400 INVALID_REQUEST`이고 trim·정규화하지 않는다. 트랜잭션: `lock_timeout` → 토큰 후보 조회 → `users` `FOR NO KEY UPDATE` → 조건부 소비 → `email_verified_at = COALESCE(email_verified_at, now)`(정확히 1행이 아니면 롤백·`500`) → 커밋 → `204`(본문 없음). 이미 인증된 사용자의 유효한 미사용 토큰도 `204`로 소비하고 기존 `email_verified_at`을 유지한다. `token_version`·비밀번호·재설정 토큰은 바꾸지 않고 새 JWT를 발급하지 않으며 기존 JWT는 그대로 유효하다. 인증 완료 안내 메일은 보내지 않는다(X4 재설정 성공 안내 메일은 그대로).
    - **메일 문구 (결정 8):** 제목 `[FinScope] 이메일 인증 안내`. 본문(일반 텍스트, UTF-8, 회원가입·재요청 같음): "안녕하세요. FinScope입니다." / 빈 줄 / "아래 링크를 눌러 이메일 주소 인증을 완료해 주세요." / 빈 줄 / `{app.frontend.base-url}/email-verification#token=<원문>` / 빈 줄 / "인증 링크는 발급 후 24시간 동안 유효하며 한 번만 사용할 수 있습니다." / "본인이 가입하지 않았다면 이 메일을 무시해 주세요." / 빈 줄 / "본 메일은 발신 전용입니다.". Host·Forwarded 헤더는 쓰지 않는다.
    - **X4와의 관계:** 재설정 확인과 이메일 인증 확인이 겹쳐도 둘 다 `204`이고, 먼저 설정된 `email_verified_at`이 유지되며 `token_version`은 재설정으로만 1 오른다. X4는 이메일 인증 토큰을 폐기하지 않고 X5는 재설정 토큰을 바꾸지 않는다.
    - **P7 프론트엔드 후속:** 재요청 `204` → "이미 인증된 이메일입니다.", 확인 `204` → "이메일 인증이 완료되었습니다.", `Retry-After` 기반 재요청 버튼 카운트다운, 중복 이메일 안내, 프래그먼트 토큰 처리(주소창에서 즉시 제거), 인증 화면 `Referrer-Policy: no-referrer`.
- **미인증 사용자 차단 (X6, R12 B안):** 로그인은 허용한다. 금융 API(`/api/v1/me/financial-profile`, `/api/v1/me/transactions/**`, `/api/v1/me/imports/**`, `/api/v1/me/forecast`, `/api/v1/me/runway/**`, `/api/v1/me/income-simulations`, `/api/v1/me/alerts/**`)는 `403 EMAIL_NOT_VERIFIED`다. `GET /api/v1/me`, 모든 기기 로그아웃, 비밀번호 변경, 인증 메일 재요청, `/api/v1/auth/**`, 공개 공지·점검·서비스 상태·카테고리 조회는 미인증이어도 허용한다. 운영 코드에 우회 스위치를 두지 않는다. 테스트는 **테스트 소스 전용** 공통 도우미로 인증 완료 사용자를 만든다.
- **X6 세부 (2026-12-11 사용자 확정 U1~U5, 구현·관련 통합·전체 회귀 검증 완료, X6 DONE):**
  - U1 응답: `403 EMAIL_NOT_VERIFIED`, 문구 "이메일 인증이 필요한 기능입니다. 인증을 완료한 후 이용해 주세요."(2026-12-17 PY Y4 최종 문구, 적용 범위 그대로). 공통 오류 형식 4필드(code·message·timestamp·traceId, `errors` 없음). 401(토큰 없음·위조·만료·`ver` 불일치·삭제된 사용자), 역할 거부 `403 FORBIDDEN`, 인증 조회 실패 `500`은 그대로다. 판정 순서는 401 → (X9 점검 503 자리) → 403 → 404.
  - U2 범위: `/api/v1/me/**`는 기본적으로 이메일 인증이 필요하다. JWT만 필요한 예외는 정확한 메서드·경로 3개 `GET /api/v1/me`, `POST /api/v1/me/logout-all`, `PUT /api/v1/me/password`뿐이다(넓은 접두사 예외 없음). 보호되는 금융 API 17개 조합은 API §9.1. `/api/v1/auth/**`의 기존 공개·인증 정책(인증 메일 재요청은 JWT 필요, 인증 확인은 공개)과 카테고리·헬스체크 공개는 그대로다. 없는 `/me` 하위 경로·지원하지 않는 메서드도 미인증이면 404·405 대신 403이다. 앞으로 금융이 아닌 `/me` API를 추가하면 예외 여부를 따로 결정한다.
  - (PY Y0, 2026-12-16 사용자 승인 명세, 미구현 → 2026-12-16 Y1~Y3 구현 완료, 2026-12-29 기준 예외는 P7-9의 현재 비밀번호 확인까지 8개) 이메일 인증 예외는 Y1~Y3에 걸쳐 3 → 7개가 된다: 기존 3개 + `PATCH /api/v1/me`(닉네임), `GET`·`DELETE /api/v1/me/profile-image`, `POST /api/v1/me/withdrawal`(C-2 확정). 사진 등록·변경(`PUT /api/v1/me/profile-image`)은 인증 필요다. 점검 중 허용 목록은 이 예외 목록과 **분리**된 독립 목록이며 기존 3개 그대로다(§10.7·§11.5). (Y1 DONE 2026-12-16: 이메일 인증 예외 3 → 4(`PATCH /api/v1/me` 추가), 점검 허용은 독립 상수 3개, 점검 시 인증 요청 차단 대상 17 → 18. Y2·Y3 예외는 미구현. Y2 DONE: 이메일 인증 예외 4 → 6(`GET`·`DELETE /api/v1/me/profile-image`), 점검 허용 3 그대로, 점검 시 인증 요청 차단 18 → 21)
  - 구현: 요청당 기존 `users` 1회 조회의 `email_verified_at`으로 판정한다(추가 DB 조회·캐시·잠금 없음, JWT 클레임 추가 없음, `token_version`·역할 권한 불변). 이메일 인증을 마치면 같은 JWT로 다음 요청부터 금융 API를 쓴다(재발급 없음). 운영 우회 스위치와 기존 사용자 일괄 인증은 없다(R14).
  - U3~U5: 금융 API 테스트는 테스트 소스 전용 도우미(TEST DB의 한 사용자 행만 갱신)로 인증 완료 사용자를 만들고, 인증 흐름 자체는 실제 확인 API로 검증한다. 금융 API 17개의 OpenAPI에 403을 명세한다. 옵트인 측정 클래스 7개는 준비 단계만 바꿨다(미실행).
- **기존 사용자 (R14):** V7 적용 시 기존 행의 `email_verified_at`은 NULL이다. 일괄 인증하지 않는다. X6 이후 기존 사용자는 메일 인증을 마쳐야 금융 API를 쓸 수 있다.
- **계정 존재 노출 한계:** 기존 회원가입이 `409 EMAIL_ALREADY_EXISTS`로 가입 여부를 이미 드러낸다(승인된 기존 계약, 유지). 재설정 요청의 비노출은 이 한계 안에서만 효과가 있다. 응답 시간도 INSERT 몇 ms만큼 완전히 같지는 않다.
### 10.5 관리자 지정·역할·감사 (X7, R9, D6·D7·D15, S3·S5) [확정]
- **최초 관리자 지정 명령:** 웹 서버가 아닌 보호된 명령(전용 메인 클래스 + Gradle 작업, 스케줄러 끔, `DatabaseGuardMode` 대상 검사 재사용)이다. 대상은 명령줄 인수 `-PadminBootstrap=<DB 이름>:<userId>`로만 받고 설정 파일·`.env*`·`gradle.properties`에 저장하지 않는다(D6).
  - 1회차 실행: 대상 사용자 id·가린 이메일(예 `d***@e***`)·가입 시각·인증 여부를 보여 주고 아무것도 바꾸지 않는다. 명시적인 확인 플래그를 붙여 다시 실행해야 적용한다.
  - 조건: 대상이 존재하고 이메일 인증 완료(D7·Q7, 미인증이면 변경 없이 0이 아닌 종료 코드), 관리자 0명일 때만 승격한다. 대상이 이미 유일한 관리자면 "이미 완료"로 변경 없이 종료 코드 0. 다른 관리자가 있으면 거부(0이 아닌 종료 코드)하고 추가 승격하지 않는다.
  - 승격은 아래 역할 변경과 같은 잠금·트랜잭션 절차를 거치고, 감사 기록은 `BOOTSTRAP_PROMOTE`(`actor_user_id = NULL`)다.
- **역할 변경 API** (`PUT /api/v1/admin/users/{userId}/role`): 트랜잭션 순서는 `SET LOCAL lock_timeout`(§10.8) → ⓐ 역할 변경 advisory 잠금(`pg_advisory_xact_lock(AdvisoryLockKeys.ROLE_CHANGE)`) → ① 대상 `users` `FOR NO KEY UPDATE`(없으면 `404`) → 행위자 역할을 일반 SELECT로 **다시 확인**(이미 회수됐으면 `403 FORBIDDEN`) → 같은 역할이면 no-op(`200`, 버전·감사 변화 없음) → 승격이면 대상 이메일 인증 확인(미인증이면 `400 TARGET_EMAIL_NOT_VERIFIED`, Q7 확정. 대상 상태 조건 불충족이며 요청자 권한 부족 `403`과 다르다) → 회수이면 남는 관리자 수 확인(0이 되면 `409 LAST_ADMIN_REQUIRED`) → 역할 UPDATE + `token_version + 1` → ④ 감사 INSERT. 하나라도 실패하면 전체 롤백한다: 역할·`token_version` 그대로, 감사 기록 없음, 마지막 관리자 보호 그대로. 자기 자신 회수는 마지막 관리자가 아니면 허용하고, 이후 자기 토큰은 401이다.
- 역할을 바꾸는 모든 경로(API, 최초 지정 명령)는 같은 advisory 잠금을 거친다. advisory 키는 한 클래스(`AdvisoryLockKeys`)에서 관리하고 키 중복 검사 테스트를 둔다. 기존 키 `OutboxRepository.CLAIM_LOCK_KEY`("P5RELAY") 값은 바꾸지 않는다(AGENTS §2).
- **대상 식별 (D15):** 관리자는 `userId`로 대상을 정한다. 대상 사용자가 자기 `GET /api/v1/me`의 `userId`를 전달하는 방식이다. 관리자용 이메일 검색 API는 만들지 않는다.
- **부여 전 회원 확인 (2026-12-26 P7-10 보완, 사용자 승인·구현·자동 검증 완료, 2026-12-27 실제 API 검증):** `GET /api/v1/admin/users/{userId}`. 관리자가 회원 번호 하나로 대상의 회원 번호·이메일·역할·이메일 인증 여부만 확인한다. 회원 목록·검색·관리 기능은 계속 두지 않는다.
  - 한도: 관리자마다 15분 고정 구간에 최대 20회. 구간은 첫 요청부터가 아니라 매시 0·15·30·45분에 새로 시작한다. 숫자 번호로 도착한 모든 시도를 결과와 관계없이 센다. 초과하면 조회하지 않고 `429 TOO_MANY_REQUESTS` + `Retry-After`다. 다른 관리자의 한도와 무관하다.
  - 없는 회원과 탈퇴 회원은 같은 `404 RESOURCE_NOT_FOUND`("회원을 찾을 수 없습니다. 회원 번호를 확인해 주세요.")다. 응답은 `Cache-Control: no-store`다.
  - DB를 바꾸지 않고 감사 기록도 만들지 않는다. 조회 기록은 서버 로그에 관리자 번호와 대상 번호만 남긴다(이메일·토큰·응답 본문 금지).
  - 확인 결과는 부여의 근거가 아니다. 위 역할 변경 API가 잠금 뒤 행위자 권한, 대상 존재·이메일 인증·현재 역할을 다시 검증하고, 바뀐 경우에만 대상 세션 무효화(`token_version` + 1)와 감사 기록 1건을 남긴다. 역할 변경 계약은 바뀌지 않았다.
  - 한계: 한도는 서버 메모리에 있어 재시작하면 초기화된다. 번호를 차례로 넣는 조회를 늦출 뿐 완전히 막지는 못한다.
- **관리자 목록:** `GET /api/v1/admin/admins`는 관리자들의 id·이메일·지정 시각만 준다. 일반 사용자 목록은 제공하지 않는다.
- **감사 기록 (S5):** 역할 변경, 최초 지정, 공지 변경, 점검 일정·점검 모드 변경, 비상 해제를 같은 트랜잭션에서 `admin_audit_logs`에 남긴다. `detail`에는 금액·비밀번호·토큰·이메일 원문·거래 설명을 넣지 않는다. 조회는 관리자 전용 커서 목록이다.
- **운영 요약 (S3):** 집계 5종만 준다: 전체 사용자 수, Outbox 상태별 건수, `DEAD` 건수, CSV 업로드 상태별 건수, 현재 점검 상태. 사용자별 금액·이메일·거래 정보는 넣지 않는다. 관리자 서비스는 거래·프로필·스냅샷·알림 리포지토리에 의존하지 않는다.
- **제외 (S2·S4·S8):** 계정 활성·비활성(보류), 관리자 수동 Outbox 복구 API(기존 후속 과제), 이메일 변경(보류).
- **X7 구현 (2026-12-11 결정 A~E 사용자 승인, 2026-12-11 DONE·로컬 커밋):**
  - A: 운영 요약 `serviceMode`는 X9 전까지 항상 `OFF`다(`ServiceModeReader` 인터페이스, 임시 구현 `NotYetAvailableServiceModeReader`, `service_mode` 테이블 조회 없음). X9에서 구현만 바꾼다.
  - B: 최초 지정 명령은 Gradle `adminBootstrap`(`-PadminBootstrap=<DB>:<userId>`, 적용은 같은 값의 `-PadminBootstrapConfirm`, 명령줄 값만) → 전용 메인 `AdminBootstrapMain`(웹 서버·Spring 컨텍스트·스케줄러 없음)이다. 지원 DB는 `soloproject`(DEVELOPMENT)·`soloproject_manual`(MANUAL)뿐이고 TEST는 자동 테스트가 명령 본체(`AdminBootstrapCommand`)를 직접 부를 때만 쓴다. 실제 연결의 DB·계정·슈퍼유저 여부·로컬 주소·포트를 `DatabaseTargetPolicy`로 확인하고, 대기 마이그레이션·검증 실패가 있으면 거부한다(migrate·clean 없음). 미리보기는 대상 id·가린 이메일(`d***@e***`)·가입 시각(KST)·인증 여부·현재 관리자 수와 예상 결과만 출력한다. 종료 코드: 0 승격·이미 유일한 관리자·미리보기 가능, 1 그 밖의 실패(전체 롤백), 2 인수 오류, 3 DB 대상 불일치, 4 마이그레이션 상태 불일치, 5 대상 없음, 6 대상 미인증, 7 다른 관리자 있음, 8 잠금 대기 초과(55P03). 미리보기는 확인 값을 붙였을 때의 코드를 그대로 돌려준다.
  - C: 감사 `detail`은 `{"fromRole","toRole","source"}`이고, 웹 요청(`source = API`)은 **서버가 직접 만든** 요청 ID일 때만 `requestId`를 더한다(2026-12-11 보안 보완, 사용자 승인). `X-Request-Id` 헤더 값이 형식(`^[A-Za-z0-9._:-]{1,100}$`)에 맞아 그대로 쓰인 요청은 UUID 형식이어도 감사 기록에 그 값을 남기지 않는다(키 생략, 다른 감사 항목은 그대로). 출처는 문자열 형식이 아니라 `RequestIdFilter`가 서버 생성 시 남기는 내부 요청 속성(`GENERATED_ATTRIBUTE`, 값 = 생성한 ID)과 현재 ID의 일치로만 판단하고, 확인할 수 없으면 저장하지 않는다. 최초 지정 명령은 요청 ID가 없어 `source = BOOTSTRAP_COMMAND`만 둔다. 이메일·비밀번호·토큰·금융 정보는 넣지 않는다.
    - 보완 경위: 커밋 전 검토에서 계정 토큰 원문(Base64URL 43자)과 허용 문자만으로 된 비밀번호가 헤더 형식 검사를 그대로 통과해 감사 기록에 영구 저장되고 감사 조회로 다른 관리자에게 보일 수 있음을 확인했다. 형식 검사(UUID 포함)는 클라이언트가 정한 값인지 서버가 만든 값인지를 구별하지 못하므로 출처 기반으로 바꿨다.
    - 유지되는 계약과 한계: 헤더 채택 규칙·응답 `X-Request-Id`·오류 응답 `traceId`·로그(MDC `traceId`)는 그대로라, 클라이언트가 보낸 값은 계속 응답 헤더와 일반 로그에 나타난다(X7 이전부터의 동작, 이번에 전역 계약을 바꾸지 않음. 별도 한계·후속 검토).
  - D: 역할 변경 API와 최초 지정 명령 모두 같은 트랜잭션 범위 잠금 `pg_advisory_xact_lock(AdvisoryLockKeys.ROLE_CHANGE)`(`0x50_58_52_4F_4C_45L`, "PXROLE" = 88340268272709)을 `SET LOCAL lock_timeout = '5s'` 직후에 잡는다. 두 경로는 같은 SQL 단계 클래스(`RoleChangeProcedure`)를 쓴다.
  - 관리자 목록의 `grantedAt`은 감사 기록이 없는 관리자(예: X7 이전에 DB로 지정된 관리자)면 `null`이고 값을 만들지 않는다. 목록 정렬은 `userId` 오름차순이다. 감사 목록은 limit 1~100(기본 50), 알림과 같은 커서 형식이고 `createdAt`은 KST 초 단위 표시다.
  - 관리자 API는 X7 시점에 점검 모드가 없으므로 X9의 점검 중 허용 규칙은 X9에서 다시 확인한다.
### 10.6 공지사항 (X8, R19) [확정]
- 상태 `DRAFT`·`PUBLISHED`, 소프트 삭제(`deleted_at`), 일반 텍스트만(HTML 미허용, 프론트엔드 `v-html` 금지), 제목 1~100자·본문 1~5,000자. 공지 유형(`MAINTENANCE` 등)은 두지 않는다(점검 안내는 §10.7).
- **노출 조건:** `status = PUBLISHED`, 삭제되지 않음, `publish_starts_at`이 NULL이거나 `≤ now`(시작 포함), `publish_ends_at`이 NULL이거나 `now <` 종료(종료 제외). 조건 밖이면 사용자 상세 조회는 `404`. 사용자 목록·상세는 로그인 없이 조회한다.
- `published_at`은 가장 최근 게시 동작 시각(재게시 때 갱신)이고, 노출 기간(`publish_starts_at`·`publish_ends_at`)과 다르다. 정렬 키 `sort_at = GREATEST(published_at, COALESCE(publish_starts_at, published_at))`를 게시·수정 때 저장한다. 최초 게시 시각은 저장하지 않는다(S11 제외).
- **목록:** 첫 페이지 응답에 고정 공지를 별도 `pinned` 배열로 준다(노출 조건을 만족하는 고정 공지, `sort_at` 내림차순, 최대 5개, 페이지 없음). 일반 목록은 고정이 아닌 공지만 `(sort_at DESC, id DESC)` 커서로 넘긴다.
- **고정 최대 5개 [확정 Q5]**
  - 셈 대상: `status = PUBLISHED`·`pinned = TRUE`·`deleted_at IS NULL`인 공지. 게시 기간(시작 전·종료 후)과 관계없이 센다. `DRAFT`(게시 취소로 돌아간 공지 포함)와 소프트 삭제된 공지는 세지 않는다.
  - 셈 대상이 하나 늘어나는 요청만 검사한다: `PUBLISHED` 공지를 `pinned = true`로 수정(PUT), `pinned = true`인 공지 게시(publish). 이미 5개이면 `409 NOTICE_PIN_LIMIT_EXCEEDED`로 거부하고 아무것도 바꾸지 않는다. 초안 작성·초안 수정은 고정 여부와 관계없이 허용한다(게시할 때 검사).
  - 기존 고정 공지를 자동으로 해제하지 않는다. 고정 해제·게시 취소·삭제는 개수를 줄이기만 하므로 상한을 깨지 않는다.
  - **동시성:** 공지 상태·고정·삭제를 바꾸는 모든 관리자 트랜잭션(PUT·publish·unpublish·DELETE)은 첫 잠금으로 `pg_advisory_xact_lock(AdvisoryLockKeys.NOTICE_PIN)`을 잡고 → 대상 `notices` 행 → 개수 확인(필요한 경우) → 갱신 → 감사 INSERT 순서다. 그래서 관리자 두 명이 동시에 6번째를 만들 수 없다. 공지 트랜잭션은 `users`를 잠그지 않고(감사 FK의 `FOR KEY SHARE`만), 키는 AGENTS §2 `AdvisoryLockKeys`에 등록한다. 짧은 공지 트랜잭션끼리만 기다리므로 §10.8 `lock_timeout`은 적용하지 않는다. (2026-12-11 D2로 첫 잠금 순서 보완: 아래 "X8 구현")
  - 여러 행의 개수 상한은 DB의 일반 CHECK 제약으로 보장할 수 없다. 이 상한은 위 잠금과 애플리케이션 검사로 보장하며, DB에는 셈을 돕는 인덱스만 둔다(SCHEMA §12.4).
  - 한계: 기간이 끝났지만 `PUBLISHED`로 남은 고정 공지도 자리를 차지한다. 관리자가 고정 해제나 게시 취소로 정리한다.
- **커서 한계:** 일반 keyset 커서이며 스냅샷 일관성을 보장하지 않는다. 조회 중 고정 변경·재게시·삭제·기간 변경이 있으면 공지가 중복되거나 빠질 수 있다. 클라이언트는 `id`로 중복을 지운다. 잘못되거나 변조된 커서는 `400`.
- 수정·삭제·게시·게시 취소·고정 변경은 모두 `If-Match` 필수(없으면 `400`, 다르면 `409 CONCURRENT_MODIFICATION`)이고 `version`이 오른다. 생성에 `Idempotency-Key`는 받지 않는다. 변경 이력은 감사 기록이 맡고, 공지에는 마지막 작성자·수정자만 둔다(FK `ON DELETE SET NULL`, SCHEMA §12 예외).
- **X8 구현 (2026-12-11 D1~D7 사용자 승인, 2026-12-11 DONE·로컬 커밋):**
  - D1: `AdvisoryLockKeys.NOTICE_PIN = 0x50_58_4E_50_49_4EL`("PXNPIN" = 88340201228622). `OUTBOX_CLAIM`·`ROLE_CHANGE` 값은 그대로다.
  - **D2 잠금 순서 보완(위 "동시성"의 "첫 잠금 NOTICE_PIN"을 바꾼다):** 근거 — 잠그지 않는 역할 재확인만으로는 확인 직후 역할 변경 트랜잭션이 권한을 회수하는 경쟁이 남는다(PLAN X8 기술 검증 항목). 모든 공지 변경 트랜잭션(생성 포함)은 ① `pg_advisory_xact_lock_shared(ROLE_CHANGE)` → ② `NOTICE_PIN` 배타 잠금(PUT·publish·unpublish·DELETE만, 생성은 고정 개수를 늘리지 않으므로 기존 확정대로 잡지 않음) → ③ 행위자 역할 재확인(일반 SELECT, 트랜잭션 격리 수준을 READ COMMITTED로 고정해 잠금을 얻은 뒤 시작한 문장이 그 전에 커밋된 회수를 본다. 관리자가 아니면 `403 FORBIDDEN`, 전체 롤백) → ④ 대상 `notices` 행 `FOR NO KEY UPDATE` → ⑤ 필요하면 고정 개수 → ⑥ 갱신 → ⑦ 감사 INSERT → 커밋 순서다. 역할 변경·최초 지정은 같은 키를 기존대로 배타로 잡으므로(X7 계약 불변) 둘이 줄을 선다: 공지 변경이 먼저 공유 잠금을 얻으면 공지 변경·감사가 커밋된 뒤 회수가 진행되고, 회수가 먼저 배타 잠금을 얻으면 뒤의 공지 변경은 최신 역할을 읽어 403이다. 공유끼리는 막지 않는다. `users` 행에 새 잠금은 없다(감사·작성자 FK의 `FOR KEY SHARE`만). 공유 → 배타 승격 없음. `lock_timeout`·`503`·자동 재시도는 두지 않고 교착은 기존 `DeadlockRetry` 규칙이다. 역할 변경 쪽은 기존 5초 `lock_timeout`이 그대로라 공지 트랜잭션이 공유 잠금을 오래 쥐면 역할 변경이 `503 RESOURCE_BUSY`가 될 수 있다(공지 트랜잭션은 짧은 SQL만 실행).
  - D3 감사 detail: `source`("API"), `requestId`(서버가 만든 값일 때만, X7 `serverGeneratedRequestId`), 생성 `toStatus`·`toPinned`·`version`, 수정 `changedFields`(필드 이름만)·고정이 바뀐 경우 `fromPinned`·`toPinned`·`version`, 게시·게시 취소 `fromStatus`·`toStatus`·`version`, 삭제 `fromStatus`·`version`. 제목·본문·노출 기간 원문, 이메일, 비밀번호, 토큰, 금융 데이터는 넣지 않는다. 감사 INSERT가 실패하면 공지 변경도 롤백된다.
  - D4 no-op(200, `version`·`updated_at`·`published_at`·`sort_at`·감사 모두 그대로): 같은 값 PUT, 이미 게시된 공지 publish, 초안 unpublish. no-op에도 `If-Match` 필수·버전 일치 검사를 한다. 게시 취소 후 다시 게시하면 실제 변경이므로 `published_at`·`sort_at`을 지금으로 갱신한다. 게시 취소는 `published_at`·`sort_at`을 지우지 않는다(초안은 `ck_notices_published` 대상 아님). 게시 중 공지의 PUT은 `published_at`을 바꾸지 않고 `sort_at`만 새 시작 시각으로 다시 계산한다.
  - D5 이미 삭제된 공지: 조회·수정·게시·게시 취소 `404`, 재삭제 `204`(버전·감사 변화 없음). 우선순위: `If-Match` 누락은 먼저 `400`(형식 검사), 그다음 잠금·권한 재확인, 없는 공지 `404`, **이미 삭제됨 → 버전과 관계없이 `204`**, 그 밖 버전 불일치 `409`. 근거 — 삭제가 `version`을 올리므로 성공한 삭제를 같은 `If-Match`로 재전송하면 항상 버전이 다르다(멱등 재전송이 409가 되지 않게). 거래 삭제(`TransactionService#delete`, 삭제 여부 → 버전 순서)와 같고 §10.6 확정 문구("없으면 400, 다르면 409")와 충돌하지 않는다(삭제되지 않은 공지에는 그대로 적용).
  - D6 입력: 제목 1~100자·본문 1~5,000자를 코드 포인트로 센다(DB `char_length`와 같은 기준, 경계 테스트로 확인). 공백만인 값 `400`(DB는 길이만 검사, API가 더 엄격). NUL 문자·짝 없는 서로게이트는 PostgreSQL UTF-8 텍스트로 저장할 수 없으므로 `400`. HTML 문자는 거부·변환 없이 일반 텍스트로 저장·반환하고 서버는 렌더링하지 않는다. 시각은 오프셋 포함 ISO-8601만 받고 초 미만은 버려 저장하며, 버린 값으로 `종료 > 시작`을 확인한다(DB `ck_notices_period`와 같은 비교). 연도 1970~9999 밖은 `400`(DB 범위 밖 값이 500이 되지 않게). `pinned` 생략·null은 false(PUT 전체 교체에서도 같음). 관리자 목록은 `id DESC` 커서(`{"k":[id]}`)이고 응답에 `status`·`version`·`createdBy`·`updatedBy`·`createdAt`을 포함한다. 공개 응답에는 상태·버전·작성자가 없다.
  - **P7 화면 의무:** 공지 제목·본문은 반드시 텍스트로 렌더링·이스케이프한다(`v-html`·`innerHTML` 금지, 마크다운·HTML 해석 금지). 서버는 HTML을 거르지 않으므로 화면이 유일한 방어선이다.
  - D7(X7 보완): `RoleChangeRequest`가 엄격 DTO 목록에서 빠져 있어 X7 역할 변경 API가 알 수 없는 필드를 무시하고 200으로 처리했다(설계 검토에서 발견, 보안 영향 낮음). X8에서 등록해 `400 INVALID_REQUEST`로 거부하고(역할·`token_version`·감사 불변), 운영 컨트롤러의 모든 `@RequestBody` 타입이 엄격 목록 또는 명세된 JsonNode 예외(소득 시뮬레이션·런웨이·거래 PATCH)인지 단위 테스트로 확인한다. 다른 누락은 없었다. X7 커밋은 고치지 않았다.
### 10.7 점검 안내와 실제 점검 모드 (X9, R20, D4·D10·D11·D12)
- **구분 [확정]:** 점검 안내(`maintenance_windows`, 예정 시작·종료·제목·내용, `SCHEDULED`·`CANCELLED`)는 조회용 데이터이고 요청을 막지 않는다. 실제 차단은 `service_mode` 단일 행의 `enabled`로만 한다. 예약 시각에 자동으로 차단하지 않는다.
- (PY Y0, 2026-12-16 사용자 승인 명세, 미구현 → 2026-12-16 Y1~Y3 구현 완료, 2026-12-29 기준 점검 중 차단되는 인증 요청은 26개) 점검 중 인증 요청 허용은 `GET /api/v1/me`, `POST /api/v1/me/logout-all`, `PUT /api/v1/me/password` 3개 그대로이며 이메일 인증 예외 목록과 독립 상수로 관리한다. PY 신규 API 5개(`PATCH /api/v1/me`, `GET`·`PUT`·`DELETE /api/v1/me/profile-image`, `POST /api/v1/me/withdrawal`)는 모두 점검 중 차단이다(차단 대상 17 → 22). 이메일 인증이 필요 없다는 이유로 점검 중 허용되지 않는다.
- **점검 안내 길이 [확정 Q6]:** 제목 1~100자, 본문 1~2,000자(일반 텍스트). 넘으면 `400 INVALID_REQUEST`(`field = body` 또는 `title`). API 검증은 DB `char_length`와 같은 기준인 유니코드 코드 포인트 수로 센다(Java `String.length()`의 UTF-16 단위가 아님). 공지(§10.6)의 길이 검증도 같은 기준이다. 제목·기간·상태 계약은 그대로다.
- **상태 판정 [확정]**
  | 상황 | 판정 상태 |
  |---|---|
  | DB 조회 성공 | 저장된 상태(`ON`·`OFF`) |
  | DB 조회 실패 + 마지막 정상 조회 후 **30초 이하** | 마지막으로 확인한 상태(Q4 확정) |
  | DB 조회 실패 + 마지막 정상 조회값 없음(기동 직후 등) 또는 마지막 정상 조회 후 30초 초과 | `UNKNOWN` |
  - `UNKNOWN`은 조회 실패 상태일 뿐 정상 `OFF`가 아니다. DB의 실제 점검 설정을 바꾸지 않는다(저장 값이 아님). `UNKNOWN`에서는 아래 접근표의 "차단" API를 통과시키지 않는다.
  - **캐시 [확정 Q4]:** 캐시는 (상태, 마지막 정상 조회 시각)이다. 마지막 정상 조회 후 3초 미만(TTL 3초)이면 DB를 조회하지 않고 캐시를 쓴다. 3초 이상이면 DB를 조회해 성공하면 캐시를 갱신하고, 실패하면 경과가 30초 이하일 때만 캐시 값을 쓰고 30초를 넘으면 `UNKNOWN`이다. 시각은 주입받은 `Clock` 기준이다. 동시에 여러 요청이 갱신해도 더 최근 정상 조회 시각을 가진 값만 남는다.
  - 같은 인스턴스에서는 점검 모드 변경이 커밋되면 커밋된 값을 그 시각의 정상 조회값으로 캐시에 넣어 바로 반영한다. 다른 인스턴스에는 최대 TTL(3초)만큼 늦게 반영된다. 서버가 다시 시작되면 캐시가 비어 첫 조회가 실패하면 `UNKNOWN`이다.
  - `expected_end_at`이 지나도 관리자가 실제로 해제하지 않았으면 `ON`으로 유지한다(자동 `OFF` 없음). 이때 `Retry-After`는 생략한다.
  - `UNKNOWN`은 기존 관리자 인증을 건너뛸 근거가 되지 않는다. 관리자 API와 비상 해제 명령은 기존 인증·권한·감사 계약 그대로다.
- **점검 중 접근표 [확정]** (§19.5 정정안 기준, D11. `ON`과 `UNKNOWN`에 같이 적용)
  | 허용 | 차단 |
  |---|---|
  | `GET /api/health`, `/error`, API 문서(켜져 있을 때), 로그인, 모든 기기 로그아웃, 비밀번호 변경, 비밀번호 재설정 요청·링크 확인·확인, 이메일 인증 요청·확인, `GET /api/v1/me`, 공개 공지 조회, 공개 점검 안내 조회, 서비스 상태 조회, `GET /api/v1/categories`(표준 카테고리 읽기 전용 조회, Q8 확정. 기존처럼 인증 불필요이며 사용자별 데이터가 없다. 카테고리를 바꾸는 API는 없고 만들지 않는다), 인가된 관리자 API(`/api/v1/admin/**`) | 회원가입, 금융 API 전체(재무 프로필·거래·CSV 업로드·예측·런웨이·시뮬레이션·알림), 그 밖의 `/api/v1/me/**` 사용자 업무 API |
  - 허용된 API에도 기존 인증·이메일 인증·권한 계약을 그대로 적용한다. 관리자 복구 경로도 인증·권한 검증을 건너뛰지 않는다.
  - 이미 처리 중인 요청과 트랜잭션은 끝까지 처리한다. Outbox relay·CSV 워커·유지보수 작업은 기존 정책대로 계속 실행한다(S10 제외: 점검 중 자동 일시정지 없음).
- **응답 [확정]**
  | 상태 | 차단 API 응답 |
  |---|---|
  | `ON` [확정] | `503 SERVICE_MAINTENANCE`. `expected_end_at`이 미래이면 `Retry-After` = 남은 초(올림, 최대 86,400). 값이 없거나 이미 지났으면 헤더를 생략한다 |
  | `UNKNOWN` [확정 Q4] | `503 SERVICE_STATUS_UNAVAILABLE`, `Retry-After: 30` |
  - 서비스 상태 조회(`GET /api/v1/service-status`)는 `ON`·`OFF`·`UNKNOWN`을 구분해 `200`으로 돌려준다(점검 중과 상태 조회 실패를 구분). `checkedAt`은 마지막 정상 조회 시각이고 정상 조회값이 없으면 `null`이다.
- **비상 해제 명령 [확정]:** 보호된 명령 `serviceModeOff`(최초 관리자 지정 명령과 같은 보호: 명령줄 인수, DB 대상 검사, 확인 플래그)로 `service_mode.enabled = false`로 바꾸고 감사 기록 `SERVICE_MODE_EMERGENCY_OFF`(`actor_user_id = NULL`)를 같은 트랜잭션에 남긴다.
- **X9 구현 (2026-12-13 사용자 승인 E1~E9, 구현·전체 검증 완료, DONE·로컬 커밋):**
  - E1 잠금: 웹 관리자 점검 변경(점검 모드 PUT, 점검 안내 생성·수정·취소)은 `ROLE_CHANGE` 공유 잠금(`pg_advisory_xact_lock_shared`) → 행위자 역할 재확인(READ COMMITTED 일반 SELECT, 아니면 `403 FORBIDDEN`) → 대상 행 `FOR NO KEY UPDATE` → 버전·상태 확인 → 변경 → 감사 INSERT → 커밋. `users` 행 잠금·`NOTICE_PIN`·새 `lock_timeout`·`503`·자동 재시도는 없다(교착은 기존 `DeadlockRetry`). 역할 변경의 `ROLE_CHANGE` 배타 잠금과 X8 순서는 그대로다.
  - E2 점검 모드 PUT: 전체 교체. 같은 값이면 no-op `200`(version·`updatedAt`·감사 불변, `If-Match`는 no-op에도 검사). 감사 action은 결과 상태(`SERVICE_MODE_ON`·`SERVICE_MODE_OFF`, ON 중 문구·종료 예정만 바꿔도 `SERVICE_MODE_ON`). `detail` 키는 `source`(`API`)·서버 생성 `requestId`·`fromEnabled`·`toEnabled`·`changedFields`·`version`뿐이고 문구 원문은 없다.
  - E3 입력: `message`는 null 허용, 아니면 1~500 코드 포인트, 공백만·NUL·짝 없는 서로게이트는 `400`. `expectedEndAt`은 과거도 허용하고 초 단위로 버리며 자동 `OFF`는 없다. 점검 안내 제목 1~100·본문 1~2,000 코드 포인트, 종료 > 시작(초 단위 버림 뒤 비교). Java 검증과 DB 제약은 같은 기준이다.
  - E4 테스트 초기화: 공통 TRUNCATE 뒤 테스트 전용 코드가 기본 `OFF` 행을 `INSERT … ON CONFLICT DO NOTHING`으로 되돌리고 상태 캐시를 비운다. 운영 코드는 행을 자동 생성하지 않으며 행이 없으면 `UNKNOWN`(관리자 조회는 `500`). 새 파괴적 경로는 없다(8개 그대로).
  - E5 공개 상태: `message`·`expectedEndAt`은 `ON`일 때만 주고 `OFF`·`UNKNOWN`은 `null`이다. 관리자 id·오류 세부는 주지 않는다. `UNKNOWN`도 `200`.
  - E6 점검 안내: 조회용이며 차단과 무관하다. 취소는 종료 상태(재취소 `200` no-op, 취소된 안내 PUT `409 CONCURRENT_MODIFICATION`). 버전이 있는 변경은 `If-Match` 필수이고 버전 확인을 먼저 한다. 삭제 API 없음. 관리자 목록은 `id` 내림차순 커서, 공개 조회는 끝나지 않은 `SCHEDULED`만 시작 시각 순(`current`·`upcoming`). 예약 시각 자동 전환 없음.
  - E7 비상 해제: Gradle `serviceModeOff`(`-PserviceModeOff=<DB>`, `-PserviceModeOffConfirm=<DB>`가 정확히 같을 때만 적용, 확인값이 없으면 미리보기). DEVELOPMENT·MANUAL만, 실제 연결 대상(DB·계정·서버 127.0.0.1:5432·비슈퍼유저) 검사, 대기 마이그레이션이 있으면 중단, migrate·clean·스키마 변경·Spring 컨텍스트 없음, 다른 JavaExec·Test와 같은 실행 그래프 거부. 행 잠금은 `lock_timeout 5s`. `ON` → `OFF`와 감사 `SERVICE_MODE_EMERGENCY_OFF`(`actor_user_id = NULL`, `requestId` 없음, `detail` 키 `source`(`EMERGENCY_COMMAND`)·`fromEnabled`·`toEnabled`·`changedFields`·`version`)를 한 트랜잭션에 남긴다. 문구·종료 예정은 그대로 둔다. 종료 코드: 0 적용·미리보기·이미 `OFF`, 1 기타 실패, 2 인수·환경 변수 오류, 3 DB 대상 검사 실패, 4 대기 마이그레이션, 5 행 없음, 8 잠금 대기 초과(`55P03`). 실제 Gradle 명령은 개발·수동 DB에서 실행하지 않았고 명령 본체만 TEST DB에서 검증했다.
  - E8 캐시: TTL 3초, 정상값 30초 이하 사용, 초과·이력 없음은 `UNKNOWN`. 조회 쿼리 타임아웃 1초(요청 전체가 1초 안에 끝난다는 보장은 아님), 갱신은 단일 실행. 정상 조회 시각 = 조회 시작 시각, 더 높은 version이 이기고 같은 version은 더 늦은 시각만 바꾼다. 실패는 시각을 갱신하지 않는다. 같은 인스턴스는 커밋 후 커밋된 값을 넣고, 롤백이면 캐시를 바꾸지 않는다. 다른 인스턴스의 "최대 3초 늦은 반영"은 DB 조회가 정상일 때의 TTL 정책이다. DB 조회가 실패하는 동안에는 최신 상태가 반영되지 않고 마지막 정상값(30초까지) 또는 `UNKNOWN`이 쓰인다. 조회 타임아웃 1초는 쿼리 실행 제한이며 연결 획득 대기·네트워크를 포함한 요청 전체 시간의 상한이 아니다.
  - 차단 대상: `POST /api/v1/auth/signup`과 `GET /api/v1/me`·`POST /api/v1/me/logout-all`·`PUT /api/v1/me/password`를 뺀 `/api/v1/me/**`. 판정 순서는 잘못된 JWT `401` → JWT가 필요한 경로의 인증 없음 `401` → 점검 `503` → 역할·이메일 `403` → 소유권 `404`. 점검 필터는 인증 뒤·인가 앞에 있고, 차단 대상이 아닌 요청은 상태를 조회하지 않는다.
  - 운영 엔드포인트 41 → 50(PUBLIC 9 → 11, ADMIN 11 → 18). `GET /api/v1/admin/ops/summary`의 `serviceMode`는 이제 실제 판정 상태(`ON`·`OFF`·`UNKNOWN`)다(X7 구현 A의 임시 `OFF` 대체).
- **한계:** 서버가 꺼졌거나 DB가 장애면 점검 응답을 보장하지 못한다. 실제 스키마 점검은 서버를 내리고 한다(프론트엔드는 네트워크 오류를 점검·장애 화면으로 안내).
### 10.8 CSV 적재 중 사용자 행 잠금 대기 (D13)
- **사실:** CSV 적재는 단일 트랜잭션 동안 그 사용자의 `users` 행을 `FOR NO KEY UPDATE`로 잡는다(§3.0). 같은 사용자의 아래 PX 트랜잭션은 적재가 끝날 때까지 기다릴 수 있다. 요청당 인증 조회와 로그인은 잠금 없는 읽기라 기다리지 않는다.
- 대상: 비밀번호 변경, 비밀번호 재설정 확인, 모든 기기 로그아웃, 이메일 인증 확인, 토큰 발급(재설정·인증 메일 요청), 관리자 역할 변경·최초 지정.
  - (PY Y0, 2026-12-16 사용자 승인 명세, 미구현 → 2026-12-16 Y1~Y3 구현 완료) 닉네임 변경, 프로필 사진 등록·변경·삭제, 회원 탈퇴도 대상이다(C9, §11). 같은 `lock_timeout 5s`·`55P03` → `503 RESOURCE_BUSY`·자동 재시도 없음 규칙이다.
- **무제한 대기 방지 [확정 Q3]:**
  - 위 트랜잭션은 **첫 문장으로 `SET LOCAL lock_timeout = '5s'`**를 실행한다. 그 트랜잭션 안의 모든 잠금 대기(역할 advisory 잠금 포함)에 적용되고, 트랜잭션이 끝나면 풀린다. DB 전체 기본값과 기존 CSV 적재·분석 저장·프로필 트랜잭션 설정은 바꾸지 않는다.
  - 시간이 지나면(SQLSTATE `55P03`) 트랜잭션 전체를 롤백한다. 토큰 소비·해시 갱신·`token_version` 증가·감사 기록이 함께 되돌아가므로 일부만 반영되는 일이 없다. 재설정 토큰도 소비되지 않은 채 남아 다시 쓸 수 있다.
  - 응답은 `503 RESOURCE_BUSY`, `Retry-After: 5`. 성공하지 않은 요청을 성공으로 응답하지 않는다. 서버는 자동으로 재시도하지 않는다(기존 `DeadlockRetry`는 `40P01`만 1회 재시도하며 `55P03`은 재시도하지 않는다. 이 규칙은 그대로). 사용자가 다시 시도한다.
  - **이메일 인증 재요청·확인 (X5, 2026-12-11):** 둘 다 기본 규칙대로 `503 RESOURCE_BUSY`·`Retry-After: 5`다. 아래 재설정 요청의 `202` 흡수 예외는 적용하지 않는다(재요청은 인증된 본인만 하므로 계정 존재 비노출 대상이 아니다). 회원가입의 최초 토큰 발급에는 `lock_timeout`을 새로 두지 않는다(결정 5).
  - **예외: 비밀번호 재설정 요청 (2026-12-10 사용자 확정):** 계정 존재 비노출을 위해 `55P03`(→ `RESOURCE_BUSY`)이면 트랜잭션 전체를 롤백하고(토큰 발급·이전 토큰 폐기 없음, 메일 없음) 평소와 같은 `202`·같은 본문을 주며 `Retry-After`를 주지 않는다. 민감정보 없는 WARN 로그 1건만 남기고 자동 재시도하지 않는다. `55P03`이 아닌 오류(`500`·다른 `503`)는 바꾸지 않는다. 재설정 확인·비밀번호 변경·모든 기기 로그아웃은 그대로 `503 RESOURCE_BUSY`다. `40P01`의 기존 1회 재시도는 그대로다.
  - `lock_timeout` 5초는 **잠금 대기 하나하나의 제한**이다. 한 트랜잭션이 잠금 두 개(역할 advisory 잠금과 `users` 행)를 차례로 기다리면 각각 최대 5초이며, 전체 HTTP 요청의 총 실행 시간 5초를 보장하지 않는다(BCrypt·SMTP 큐 등록·다른 처리 시간은 별도).
  - `503 RESOURCE_BUSY`로 바꾸는 것은 위 PX 트랜잭션에서 원인 사슬의 SQLSTATE가 `55P03`인 경우뿐이다. 다른 SQL 오류(`40P01`은 기존 `DeadlockRetry`, 제약 위반·연결 실패 등)는 기존 규칙대로이고 `RESOURCE_BUSY`로 바꾸지 않는다. 반대로 `55P03`을 일반 `500`으로 뭉개지 않는다.
  - 기존 AGENTS §2 잠금 순서(⓪→①→④)와 충돌하지 않는다. 기존 CSV 적재에는 영향이 없다(적재 쪽은 기다리지 않음).
### 10.9 소득 유형 확장 (X10~X12, R21~R24, D5, S1)
- **기존 계약 유지 [확정]:** `MONTHLY`·`BIWEEKLY`의 필드·검증·F14 문구·환산식(§3.D)·지급 일정·소득 시뮬레이션 역산과 "N = C이면 기존 회당 지급액 유지" 규칙·0원 허용은 바꾸지 않는다. D1 런웨이 시나리오 5개(BIWEEKLY 2·MONTHLY 3)와 월말 잔액 300개가 회귀 기준이다.
- **X10 동작 불변 리팩터링 [확정]:** "`MONTHLY`가 아니면 `BIWEEKLY`"로 처리하는 모든 분기(`PayCycle.monthlyIncome`, `PaySchedule`, `ProfileService.validate`, `RunwayAssumptions`, `IncomeSimulation`)를 모든 값을 빠짐없이 다루는 `switch`와 유형별 지급 일정 모델로 바꾼다. 유형을 하나 빠뜨리면 컴파일 오류가 나야 한다. DB에서 읽은 값을 코드가 모르면(`PayCycle.valueOf` 실패) 다른 유형으로 계산하지 않고 계약 위반 오류로 처리한다. X10은 새 유형을 추가하지 않으며 기존 테스트와 D1 옵트인 16/16 결과가 같아야 한다.
  - (2026-12-14 X10 DONE·로컬 커밋. 계약 변경 없음) 다섯 분기는 `default` 없는 switch 식이다. `PaySchedule`은 공개 구조(record·`monthly`·`biweekly`·`withPayAmount`)를 유지하고 내부 `sealed` 규칙(`Monthly`·`Biweekly`)이 필드 조합과 지급일 판정을 맡는다. JDBC로 DB 값을 읽는 두 경로(`RunwayProfileReader`·`ForecastInputReader`)는 `PayCycle.fromDatabase` 한 함수로 변환한다(JPA 엔티티 경로는 아래처럼 별도). 모르는 값은 기존과 같은 `IllegalArgumentException`으로 실패하므로 API `500 INTERNAL_ERROR`와 Outbox `UNEXPECTED_ERROR` 처리는 그대로이고, 오류 문구에 저장된 값을 넣지 않는다. 요청 문자열 허용 목록·오류 문구·필드 순서, 환산·역환산·지급일·반올림 계약은 바뀌지 않았다. JPA 엔티티(`FinancialProfile`의 `@Enumerated`) 읽기 경로는 X10 범위가 아니어서 그대로 두었다.
- **X11 구현 (2026-12-14, U1~U7 사용자 승인, 상태: X11 DONE(2026-12-14 로컬 커밋 `feat: PX X11 주급·일급·무소득 및 지급 일정 확장 (DONE)`, 해시는 `git log`))**
  - 새 유형 `WEEKLY`·`DAILY`·`NONE`과 필드 `workDays`를 위 표대로 구현했다. 환산 월 소득은 **계산용 환산값**이고 실제 런웨이 지급은 지급 일정(WEEKLY anchor + 7n, DAILY 근무 요일 당일)으로 반영하므로 달마다 4·5회(주급), 근무 요일 수만큼(일급) 지급이 달라진다. DAILY는 공휴일을 제외하지 않는다(한계).
  - `work_days` 비트마스크: 월 = 1, 화 = 2, 수 = 4, 목 = 8, 금 = 16, 토 = 32, 일 = 64(1~127). API 입력은 대문자 `MON`~`SUN` 정확 일치만 받고(소문자·자동 대문자 변환·중복 제거 없음), 응답은 월→일 순서다. 같은 요일 집합을 다른 순서로 보내면 같은 값(`sameValues`)이라 버전·`ETag`·Outbox가 바뀌지 않는다.
  - `NONE`: `payAmount`는 0만 허용(`400`, `field = payAmount`, reason `must be 0 when payCycle is NONE`), 환산 월 소득 0, 지급 이벤트 없음, 일일 예산 0(예산 초과 알림 없음), 런웨이는 그대로 계산한다(유입 0).
  - 소득 시뮬레이션(§5.4)은 X11에서 **현재 유형만** 다룬다(유형 전환 필드는 X12). WEEKLY·DAILY는 위 역산과 N = C 규칙, `NONE`은 N = 0이면 `UNCHANGED`(E = 0), N > 0이면 `400`(`field = payCycle`, reason `must be provided when current payCycle is NONE and requestedMonthlyIncome is greater than 0`, 문구 "정기 소득 유형을 먼저 등록해 주세요."). (X12에서 문구를 "변경할 소득 유형을 함께 입력해 주세요."로 바꿨다. reason·`field`는 그대로, 아래 X12 구현)
  - (2026-12-14 X11 최종 커밋 승인) 위 NONE 소득 시뮬레이션 reason은 X11에서 "금융 프로필의 소득 유형을 먼저 등록해야 한다"는 뜻이다. X11의 소득 시뮬레이션 요청에는 유형 전환 필드가 없으므로 P7 화면은 존재하지 않는 요청 필드 입력을 안내하지 않고 프로필 수정으로 안내한다. X12에서 유형 전환 필드를 구현할 때 이 reason·`field` 계약을 다시 검토한다.
  - 런웨이 가정 시뮬레이션(§5.3)은 새 유형과 `workDays`를 받는다. `NONE`으로 바꾸면 저장된 회당 금액을 물려받지 않고 0으로 계산하며(0이 아닌 `payAmount`는 `400`), 새 유형이 허용하지 않는 저장 필드는 물려받지 않는다. 저장값은 바뀌지 않는다.
  - 오류 순서(U7): 필수 필드 → 비워야 할 필드(`payday` → `payAnchorDate` → `workDays`) → `NONE`의 `payAmount` → 미래 `balanceAsOf`. `MONTHLY`·`BIWEEKLY`의 기존 순서·F14 문구는 그대로다.
  - `payCycle` 허용 밖 값의 `message`만 다섯 유형 안내로 바뀌었고 `code`·`field`·`reason`(`must be MONTHLY or BIWEEKLY`)은 **호환용으로 그대로**다. 이 reason은 실제 허용 값을 나열하지 않으므로 P7 화면은 선택지·안내에 쓰지 않는다(P8 API 계약 정리 후보).
  - 구조: `PayCycle`·`PaySchedule`·`ProfileService.validate`·`RunwayAssumptions`·`IncomeSimulation`의 `default` 없는 switch와 `sealed` 규칙(`Monthly`·`EveryNDays`(14·7일)·`Daily`·`None`)을 넓혔다. 다른 유형으로 대체 계산하는 분기는 없다.
- **X12 구현 (2026-12-14, V1~V7 사용자 승인, 상태: X12 DONE(2026-12-14 로컬 커밋 `feat: PX X12 비정기 소득 및 소득 유형 전환 시뮬레이션 (DONE)`, 해시는 `git log`). 커밋 전 소득 유형 전환 6×6 검증을 15/36에서 36/36으로 보완했다)**
  - `IRREGULAR`: `payAmount`는 0만 허용(`400`, `field = payAmount`, reason `must be 0 when payCycle is IRREGULAR`), 일정 필드(`payday`·`payAnchorDate`·`workDays`)는 모두 null, `expectedMonthlyIncome`은 선택(0~999,999,999,999). 확정 월 소득 0, 지급 이벤트 없음. `default` 없는 switch와 `sealed` 규칙 `Irregular`에 명시적으로 넣었고 `NONE`으로 대체 계산하지 않는다. 예상 소득 자동 추정(S9)·예정 수입 일정은 만들지 않는다.
  - `expectedMonthlyIncome`: null(미입력)과 0(0원 명시)은 다른 저장값이고 `sameValues`에 들어간다. null ↔ 0, 다른 값으로의 변경은 버전·`ETag`·`ForecastRequested`를 바꾸고, 같은 값 `PUT`은 바꾸지 않는다. 다른 다섯 유형에 null이 아닌 값을 보내면 `400`(reason `must be null when payCycle is {유형}`).
  - 오류 순서: 필수 필드 → 비워야 할 필드(`payday` → `payAnchorDate` → `workDays` → `expectedMonthlyIncome`) → `NONE`·`IRREGULAR`의 `payAmount` → 미래 `balanceAsOf`. `payCycle` 허용 밖 값의 `message`는 여섯 유형 안내("… 정기 소득 없음, 비정기 소득 중 하나를 선택해 주세요.")이고 reason `must be MONTHLY or BIWEEKLY`는 호환용으로 그대로다.
  - 예산 근거: `IRREGULAR`이고 예상 소득 X가 있으면(0 포함) 일일 예산 식의 환산 월 소득 자리에 X를 쓰고 알림 payload에 `budget_basis = EXPECTED_INCOME`, 그 밖에는 `CONFIRMED`를 저장한다(기존 예산 식·반올림 그대로). X가 null이면 확정 0이라 예산 0 → 알림 없음. 키가 없는 기존 알림은 `CONFIRMED`로 읽고 다시 쓰지 않는다(알림 API `payload.budgetBasis`, 알 수 없는 저장값은 저장 데이터 오류).
  - 런웨이 조회(§5.2)·가정 시뮬레이션(§5.3) 응답에 `incomeBasis`(항상 `CONFIRMED`)·`expectedMonthlyIncome`·`expectedNetCashflow`(= X − L, X가 null이거나 다른 유형이면 null)를 더했다. 상태·날짜·월말 잔액은 확정 소득만 쓰므로 같은 데이터의 `NONE`과 결과가 같다. 소득 시뮬레이션의 `newRunway`에는 이 세 필드를 넣지 않는다(V7).
  - 런웨이 가정의 `expectedMonthlyIncome`(V6): `IRREGULAR` 유지 + 생략 → 저장값, 명시 null → 미입력, 0 → 0원. `IRREGULAR`로 바꾸면 보낸 값만 쓰고(없으면 null, 임의로 만들지 않음) 저장된 회당 금액도 물려받지 않는다(0). 다른 유형으로 바꾸면 물려받지 않는다. 대상이 다른 유형인데 null이 아닌 값 → `400`. 형식·범위 오류 reason `must be an integer between 0 and 999999999999`.
  - 소득 시뮬레이션 유형 전환(V1~V5): 선택 필드 `payCycle`·`payday`·`payAnchorDate`·`workDays`는 §5.3과 같은 병합 규칙(전환 시 필수 필드, 허용되지 않는 저장 필드 미상속, 명시 null)을 따른다. 회당 금액 P는 저장된 금액을 그대로 쓰지 않고 대상 유형의 역산으로 구한다. 대상 `IRREGULAR`은 E = 0(확정)·지급 이벤트 없음이고 응답 `expectedMonthlyIncome` = N(그 밖에는 null). 요청에 `expectedMonthlyIncome`·`payAmount` 필드는 없다(알 수 없는 필드 `400`).
  - 같은 일정(V2, N = C이면 기존 회당 금액 유지의 조건): 같은 유형이고 `MONTHLY`는 같은 `payday`, `BIWEEKLY`는 anchor 차이를 14로 `floorMod`한 값이 0, `WEEKLY`는 7로 0, `DAILY`는 같은 요일 집합, `NONE`·`IRREGULAR`은 항상 같다. 유형이 다르면 항상 다르다. 이 판정은 소득 시뮬레이션 전용이며 프로필 `PUT`의 `sameValues`·버전·`ETag`·Outbox에는 쓰지 않는다.
  - V4: 현재 `NONE`·`IRREGULAR`, N > 0, `payCycle` 없음 → `400`(`field = payCycle`). reason은 `NONE`이면 기존 그대로, `IRREGULAR`이면 `must be provided when current payCycle is IRREGULAR and requestedMonthlyIncome is greater than 0`. 문구는 두 유형 모두 "변경할 소득 유형을 함께 입력해 주세요."로 바꿨다(X11 "정기 소득 유형을 먼저 등록해 주세요."에서의 **의도적 계약 변경**: X12부터 같은 요청에 `payCycle`을 보낼 수 있다). V5: 대상 `NONE`이고 N > 0 → `400`(`field = requestedMonthlyIncome`, reason `must be 0 when payCycle is NONE`).
  - 독립 검증 예(공식 계산값): `MONTHLY` 3,000,000 → `WEEKLY` P 692,307·E 2,999,997, → `BIWEEKLY` P 1,384,615·E 2,999,999, → `DAILY` 월~금 P 138,461·E 2,999,988, → 월·수·금 P 230,769·E 2,999,997. `WEEKLY` 100,000(C 433,333): anchor 7일 이동은 같은 일정(P 유지), 1일 이동 P 99,999·E 433,329, → `BIWEEKLY` P 199,999·E 433,331. 확정 런웨이 사례 L 30,438: 예상 순현금흐름 −30,438/969,562, `DEPLETING` 2024-05-10.
  - DB: V13(SCHEMA §12.7). V1~V12는 바뀌지 않았다.
- **유형별 계약 [확정]**
  | 유형 | 필수 | 반드시 NULL | `pay_amount` | 지급일 | 환산 월 소득(원 단위 버림) | 소득 시뮬레이션 회당 금액 P (N = 요청 월 소득) |
  |---|---|---|---|---|---|---|
  | `MONTHLY` | `payday` | `pay_anchor_date`·`work_days`·`expected_monthly_income` | 0 이상 | 매월 `payday`(1~28) | P | N |
  | `BIWEEKLY` | `pay_anchor_date` | `payday`·`work_days`·`expected_monthly_income` | 0 이상 | anchor + 14n | ⌊P × 26 ÷ 12⌋ | ⌊N × 12 ÷ 26⌋ |
  | `WEEKLY` (X11) | `pay_anchor_date` | `payday`·`work_days`·`expected_monthly_income` | 0 이상 | anchor + 7n (`floorMod(날짜 − anchor, 7) = 0`, n은 음수 포함) | ⌊P × 52 ÷ 12⌋ | ⌊N × 12 ÷ 52⌋ |
  | `DAILY` (X11) | `work_days` | `payday`·`pay_anchor_date`·`expected_monthly_income` | 0 이상(일급) | `work_days`의 요일마다 당일 지급 | ⌊P × k × 52 ÷ 12⌋ (k = 근무 요일 수) | ⌊N × 12 ÷ (52 × k)⌋ |
  | `NONE` (X11) | — | 일정 필드 전부·`expected_monthly_income` | 반드시 0 | 없음 | 0 | 해당 없음(아래) |
  | `IRREGULAR` (X12) | — (`expected_monthly_income` 선택) | 일정 필드 전부 | 반드시 0 | 없음(확정 지급 없음) | 확정 0 | 해당 없음(아래) |
  - `work_days`는 API에서 `["MON",…,"SUN"]` 요일 목록(1~7개, 중복·빈 목록은 `400`, 응답은 월→일 순서)이고 DB에서는 비트마스크(월 = 1, 화 = 2, …, 일 = 64, 1~127)다. 공휴일 자동 제외와 불규칙 근무는 표현하지 않는다(한계).
  - 주 단위로 정산받으면 `WEEKLY`(주 합계), 월 단위로 정산받으면 `MONTHLY`(월 합계)를 고르도록 안내한다(근무 주기와 지급 주기를 따로 저장하지 않는다).
  - `NONE`은 정기 소득과 예상 소득이 모두 없다는 뜻이다. 기존 `MONTHLY` 0원 프로필은 자동 변환하지 않고 그대로 둔다(S1, 계산 결과는 같다).
- **확정 소득과 예상 소득 분리 (R23 B+E) [확정]**
  - 런웨이 일자별 계산·상태·날짜·`changeType`은 **확정 소득만** 쓴다. `IRREGULAR`의 예상 월평균은 미래 입금으로 만들지 않는다.
  - `expected_monthly_income`(IRREGULAR만): NULL = 예상 소득 미입력, 0 = 사용자가 예상 소득 0원을 명시.
  - 일일 변동비 예산(§3.F)과 예산 초과 알림의 소득 기준: `IRREGULAR`이고 `expected_monthly_income`이 NULL이 아니면 그 값(`budgetBasis = EXPECTED_INCOME`, 0원이어도 같다), 그 밖에는 환산 월 소득(`budgetBasis = CONFIRMED`). 기존 알림처럼 payload에 `budgetBasis`가 없으면 `CONFIRMED`로 읽는다.
  - 런웨이 응답은 `incomeBasis = CONFIRMED`(항상), `expectedMonthlyIncome`(값이 없으면 null), `expectedNetCashflow` = 예상 월평균 − `long_term_monthly_expense`(예상값이 null이면 null, 참고값이며 일자별 시뮬레이션 없음)를 추가로 준다.
  - **한계:** `NONE`과 예상값이 없는 `IRREGULAR`은 예산이 0이라 예산 초과 알림이 생기지 않는다(§3.F 규칙 3). 런웨이 상태(`DEPLETING` 등)로 안내한다.
- **소득 유형 전환 시뮬레이션 (R24) [확정]**
  - 런웨이 가정 시뮬레이션(§3.D, API §5.3)은 새 유형과 `workDays`를 받는다. 새 유형으로 바꾸면 그 유형의 필수 필드가 필요하고 다른 유형의 필드에 null이 아닌 값을 보내면 `400`(기존 조합 규칙과 같은 방식).
  - 소득 시뮬레이션(§3.E, API §5.4)은 선택 필드 `payCycle`·`payday`·`payAnchorDate`·`workDays`를 받는다(생략하면 현재 유형·일정, 기존 요청은 그대로 동작).
  - "N = C이면 기존 회당 지급액 유지" 규칙은 **대상 유형과 일정이 현재와 같을 때만** 적용한다(기존 `BIWEEKLY` 규칙을 `WEEKLY`·`DAILY`에도 같은 방식으로 적용). 유형이나 일정이 바뀌면 위 표의 역산을 쓴다.
  - 현재 유형에 지급 일정이 없는데(`NONE`·`IRREGULAR`) N > 0이고 `payCycle`이 없으면 `400 INVALID_REQUEST`(`field = payCycle`). 대상이 `NONE`이면 N은 0이어야 한다(아니면 `400`, `field = requestedMonthlyIncome`). 대상이 `IRREGULAR`이면 E = 0(확정)이고 N은 `expectedMonthlyIncome` 참고값으로만 돌려준다.
  - `changeType`은 지금처럼 유효 확정 월 소득 E와 현재 확정 월 소득 C를 비교한다. 데이터는 바꾸지 않는다.
- **오류 문구:** `MONTHLY`·`BIWEEKLY`의 F14 조합 문구는 그대로다. 새 유형은 새 조합 문구를 쓰며 `code`·`reason` 규칙은 기존과 같다(`message`는 API §1.5에 따라 바뀔 수 있는 설명 문구). X11까지는 `IRREGULAR`이 지원하지 않는 값이었고, X12 구현(2026-12-14)으로 지원 값이 되었다(표시 이름 "비정기 소득").
- **변경 없음:** Python Analytics(고정비·변동비 분류, 이상 지출, 월 지출 예측) 계약, 프로필 버전·`ETag`·같은 값 `PUT` 최적화, 프로필 값 변경 시 `ForecastRequested` 기록(유형 변경은 값 변경이다).
### 10.10 적용 순서와 하위 호환 [확정]
- DB가 허용하는 소득 유형과 코드가 처리하는 유형은 항상 같아야 한다. V12는 X11 코드와, V13은 X12 코드와 **같은 빌드·같은 커밋**으로 나가며, 마이그레이션이 적용된 DB에서는 그 빌드 이상만 기동한다. V12/V13을 나눈 이유가 이것이다(D16).
- 기존 API 필드는 지우거나 이름을 바꾸지 않는다. 새 응답 필드는 추가형이고 값이 없으면 `null`이다.
- 동작이 바뀌는 점(문서화 대상): `ver` 없는 기존 JWT 401(X1), 삭제된 사용자 토큰은 모든 API 401(X1), 미인증 사용자 금융 API 403(X6), 역할 변경 후 기존 토큰 401(X7), 점검 모드 중 차단 API 503(X9).
## 11. PY 계정 프로필·회원 탈퇴 확장 (2026-12-16 Y0 최종 명세, **Y1 DONE, Y2 DONE, Y3 DONE(2026-12-16 로컬 커밋 `feat: PY Y3 회원 탈퇴 및 탈퇴 경쟁 검증 (DONE)`, 해시는 `git log`), Y4 DONE(2026-12-17 로컬 커밋 `test: PY Y4 통합 회귀·수동 검증 및 오류 문구 최종 확정 (DONE)`, 해시는 `git log`)**)
> **상태:** 2026-12-16 사용자 1·2·3차 승인 정책을 반영한 Y0 최종 명세다. Y0는 이 명세를 담은 로컬 커밋 `docs: PY Y0 계정 프로필·회원 탈퇴 명세 확정 (DONE)`으로 DONE이다(해시는 `git log`). 구현·마이그레이션은 하지 않았고 Y1~Y3 구현 전까지 §1~§10 계약과 현재 코드가 유효하다. 상세 설계·결정 28개 분류·경쟁 시나리오 25개·테스트 수치는 `docs/design/PY_ACCOUNT_PROFILE_WITHDRAWAL_DESIGN.md`(v3)가 근거다. API는 API §10, DB는 SCHEMA §13, 잠금·테스트는 AGENTS §2·§5·§9.7이 기준이다. 표기: **[별도 승인]** 실행·운영 승인 필요. 표기가 없으면 확정이다(2026-12-16 3차 결정으로 미확정 항목 없음).
### 11.1 단계와 유지 정책
- 순서: Y0 → Y1 닉네임 → Y2 프로필 사진 → Y3 회원 탈퇴 → Y4 통합 회귀·수동 검증 → P7-B → P7. PX(X0~X14) DONE과 커밋은 그대로다. P7-D 기존 목업 수정은 프론트 설계 단계로 넘긴다.
- 선택 정보: 회원가입 필수 입력은 이메일·비밀번호 그대로이고 닉네임·프로필 사진은 선택이다. 닉네임·사진 등록 여부는 금융 서비스 이용 조건(이메일 인증 게이트 등)과 무관하다. 닉네임이 `NULL`이면 계정 메뉴는 이메일을, 사진이 `NULL`이면 기본 사용자 아이콘을 표시하며 기본 아이콘은 프론트엔드가 처리한다(서버는 기본 이미지를 저장·제공하지 않는다). 사진 등록·변경은 이메일 인증 완료 후에만 가능하다.
- 유지: 이메일 변경 미지원(S8), 계정 활성·비활성 보류(S2), 관리자의 다른 사용자 데이터 접근·대리 작업·강제 탈퇴 금지(§10.1), 이메일·`userId` 기반 로그인·식별·권한 판정, 판정 순서 401 → 503 → 403 → 404. 새 오류 코드 없음.
### 11.2 닉네임 (Y1)
> **Y1 상태: Y1 DONE(2026-12-16 로컬 커밋 `feat: PY Y1 닉네임 및 내 정보 수정 API 구현 (DONE)`, 해시는 `git log`).** 아래 정책을 바꾸지 않고 구현했다(V14, 회원가입 선택 입력, `GET /api/v1/me` `nickname`·`ETag`, `PATCH /api/v1/me`, 관리자 목록 `nickname`, 이메일 인증 예외 4개·점검 허용 3개 독립 목록). 새 오류 코드·예약어·문구 변경 없음. 기존 확정 정책 유지(2026-12-16 사용자 확인): 처리 순서상 길이가 예약어보다 먼저라 12자를 넘는 값은 길이 사유로 거부된다. 설계 §10.1 거부 예시 `finscope_admin`(14자)·`administrator`(13자)도 길이 사유(`must be between 2 and 12 characters`)로 거부되며, 예약어 `administrator`는 13자라 예약어 사유로 나오는 경우가 없다(목록 9개 그대로, 토큰 규칙은 단위 테스트로 확인). 검증 기록은 AGENTS §9.7.
- 회원가입 선택 입력, 기존 사용자 `NULL`, 내 정보에서 등록·수정·비우기. 2~12자(코드 포인트), 한글 완성형·영문·숫자·`_`·`-`, 내부 공백 불허, 중복 허용, 예약어 적용, 표시용.
- 정규화·검증 순서: 문자열 또는 `null` → NFC → 앞뒤 공백 제거(`strip`) → 빈 값이면 `NULL` → 내부 공백 → 길이 → 허용 문자 → 예약어.
- 예약어(9개): `관리자`, `운영자`, `시스템`, `핀스코프`, `FinScope`, `admin`, `administrator`, `system`, `operator`(영문 대소문자 무시). 비교: `_`·`-`·숫자·문자 종류(라틴↔한글) 경계로 토큰을 나눠 영문 예약어·`시스템`·`핀스코프`(서비스명)는 토큰과 **완전히 같을 때**, `관리자`·`운영자`는 한글 토큰 안에 **포함될 때** 차단한다(`badminton`·`cooperator`·`시스템공학도`·`핀스코프팬`은 허용, `핀스코프`·`핀스코프_01`은 차단).
- 입력 계약: 회원가입은 누락·`null`·빈 값 모두 미등록. `PATCH /api/v1/me`는 필드 누락 `400`, 명시적 `null`·정리 후 빈 문자열은 비우기(`NULL`).
- 미등록 표시: 계정 메뉴는 이메일, 내 정보는 등록 안내(프론트 규칙).
- 관리자 목록(`GET /api/v1/admin/admins`)에 보조 정보로 노출. 권한 식별·판정에 쓰지 않는다. 사용자 검색·전체 목록 API는 추가하지 않는다.
- 동시 수정: `users.profile_version` + 기존 `ETag`·`If-Match`. `profile_version`은 닉네임·사진이 실제로 바뀔 때만 +1이고 `token_version`·분석 버전·재무 프로필 `version`과 별개, Outbox 없음, §3.0 불변 조건 대상 아님, `token_version` 불변.
### 11.3 프로필 사진 (Y2)
> **Y2 DONE(2026-12-16 로컬 커밋 `feat: PY Y2 프로필 사진 등록·변경·삭제 및 고아 파일 정리 (DONE)`, 해시는 `git log`).** V15는 `soloproject_test`에만 적용. 구현 결정: 재인코딩 JPEG 품질 0.85(JDK 기본 0.75는 256px 아바타에서 블록이 보여 올림), 투명 영역은 흰 배경, EXIF 회전 정보는 적용하지 않음(메타데이터와 함께 버림 — 휴대폰 세로 사진이 눕혀 보일 수 있음, 알려진 한계), 가운데 정사각형 영역만 디코딩(큰 사진은 2의 거듭제곱 서브샘플링으로 메모리 제한), 디코딩 경고(잘린 파일)는 "읽을 수 없음". 저장 폴더: 개발 `APP_PROFILE_IMAGE_STORAGE_DIR`(기본 `storage/profile-images`), TEST `build/test-profile-images/<무작위>`, MANUAL `MANUAL_PROFILE_IMAGE_STORAGE_DIR`(필수, 저장소 밖·CSV 폴더와 겹치지 않음). 고아 정리는 유지보수 작업 03:40(`app.maintenance.enabled` 기본 false 그대로, TEST는 작업을 직접 호출). (2026-12-16 Y2 보완 A안, 사용자 승인: Y0 별도 승인 정책과 구현 일치) 사진 고아 파일 자동 정리는 유지보수 스위치 `app.maintenance.enabled`와 전용 스위치 `app.profile-image.cleanup.enabled`(환경 변수 `APP_PROFILE_IMAGE_CLEANUP_ENABLED`)가 **둘 다** true일 때만 실행된다(둘 다 base·local·test 기본 false, 설정 누락은 꺼짐). 유지보수만 켜면 기존 유지보수 작업은 그대로 돌고 사진 정리 일정(03:40)은 등록만 되고 아무것도 넣지 않는다. 전용 스위치는 자동 고아 정리만 제어하며 사진 변경·삭제 뒤 이전 파일 삭제와 롤백 시 새 파일 삭제는 바꾸지 않는다. `bootRunManual`은 두 스위치 중 하나라도 켜져 있으면(비어 있거나 `false`가 아니면) 시작 전에 실패하고 명령줄 `--app.profile-image.cleanup.enabled=false`로 항상 끈다. 개발·MANUAL 자동 정리 활성화·실행은 계속 별도 승인이다.
- 로컬 파일, JPEG·PNG, 2MB, 64~4096px, 256×256 JPEG 재인코딩, 중앙 크롭, 메타데이터 제거, 서버 생성 파일명, 미등록·삭제 시 기본 아이콘, 외부 스토리지 없음. 실제 시그니처·디코더로 형식을 판정하고 해상도는 전체 디코딩 전에 헤더로 확인한다.
- 미등록 조회는 `204`. 키가 있는데 파일이 없거나 읽을 수 없으면 `500`(`204`·`401`·`503`과 구분).
- 업로드 제한: 사용자당 1시간 10회(§11.6), 본문 해석·디코딩 전에 적용.
- 일관성: 새 파일은 트랜잭션 밖에서 쓰고, 짧은 트랜잭션에서 키를 바꾸고, 커밋 후 이전 파일을 지운다. 롤백이면 새 파일을 즉시 지우고, 커밋 결과가 불확실하면 지우지 않는다. DB가 참조하지 않는 서버 형식 파일은 고아다.
- 고아 정리 작업: 유예 시간(기본 1일)·서버 내부 예약 목록·삭제 직전 DB 재확인·이름 형식·일반 파일을 모두 만족할 때만 지운다. 서버 내부 예약 목록은 **단일 서버 환경**을 전제로 하며 다중 서버에서 같은 안전성을 보장하지 않는다. 설계·테스트는 PY 범위이고, 개발·MANUAL 자동 실행은 [별도 승인]이다. 그 전까지 즉시 삭제에 실패한 파일의 정리는 보장되지 않는다.
- 접근: 인증 주체 자신의 사진만, 경로에 사용자 id 없음, `Cache-Control: no-store`·`nosniff`, 저장 키·경로는 응답에 없음.
### 11.4 회원 탈퇴 (Y3)
- `POST /api/v1/me/withdrawal` `{"currentPassword":"..."}` → `204`. 기존 JWT 재사용·재전송은 `401`. DB 물리 삭제, 유예기간 없음, 미인증 허용, 점검 중 차단, 같은 이메일 즉시 재가입, 금융 데이터·사진·업로드 원본 삭제, 마지막 관리자 `409 LAST_ADMIN_REQUIRED`(다른 관리자가 있으면 허용), 공지·점검 안내 보존(작성자 SET NULL), 기존 감사 보존(행위자 SET NULL). 탈퇴 안내 메일은 보내지 않는다.
- 데이터: 사용자 데이터는 기존 `ON DELETE CASCADE`(SCHEMA §13.3). 최종 대상은 Y3 구현 전 TEST DB `pg_constraint`로 다시 확인한다.
- 처리 순서: 실패 예약(§11.6, 초과면 `429`·`Retry-After`, 조회·BCrypt 안 함) → 트랜잭션 밖에서 해시·`token_version`을 한 SELECT로 읽고(행 없음 `401`) JWT `ver` 확인(다르면 `401`; 두 `401`은 예약을 되돌리지 않는다) → BCrypt(불일치 `400 CURRENT_PASSWORD_MISMATCH`·예약 유지, 일치면 같은 창일 때 되돌림) → 트랜잭션(`DeadlockRetry`): `lock_timeout 5s` → `ROLE_CHANGE` 배타 → ⓪ 사용자의 `import_batches`·`outbox_events`·`idempotency_keys` 행 `FOR UPDATE` → ① `users` `FOR NO KEY UPDATE` → `token_version`(401)·해시(409)·마지막 관리자(409) 재확인 → 파일 목록 수집 → `ACCOUNT_WITHDRAWAL` 감사 INSERT → `DELETE FROM users` → 커밋 후 파일 삭제(실패해도 `204`).
- 감사: 모든 탈퇴에 `ACCOUNT_WITHDRAWAL` 1건(`actor_user_id = NULL`, `target_type = USER`, `target_id` = 삭제된 id, detail은 `source`·`role`·`userCreatedAt`·서버 생성 `requestId`만). 이메일·닉네임·비밀번호·토큰·사진 키·금융 원문 금지. 삭제와 같은 트랜잭션이라 실패한 탈퇴는 감사가 남지 않는다. V16에서 action CHECK에 추가. 보존: 기존 감사 보존 방식(삭제 경로·보존 기간 규정 없음)을 유지하고 PY에서 삭제 배치·보존 기간 정책을 추가하지 않는다. 이는 운영 환경의 영구 보존 정책 확정이 아니며, 개인정보 보호·회원 탈퇴·감사·백업 보존 정책은 P8에서 함께 검토한다.
- 경쟁: CSV 적재 중 `503 RESOURCE_BUSY`, Relay·CSV 워커 늦은 저장은 ⓪ 선점 확인에서 롤백, 탈퇴 뒤 데이터 재생성은 FK가 막는다. 탈퇴 뒤 진행 중 요청의 SQLSTATE `23503`은 ① HTTP 인증 요청 ② 위반 FK가 `users(id)` 참조 허용 목록 ③ 실패 트랜잭션 종료 뒤 새 조회로 인증 주체 행 없음 — 모두일 때만 `401`, 그 밖은 `500`. 자동 재시도는 `DeadlockRetry`(40P01 1회)뿐이다. 경쟁 시나리오 25개는 Y3 통합 테스트로 확인한다.
- (2026-12-16 Y3 문서 정정, 사용자 승인) 위 처리 순서는 설계 §5.6·§7.1·기존 비밀번호 변경(`PasswordChangeService`)과 Y3 구현에 맞춰 "실패 예약 → 사용자 조회 → BCrypt"로 고쳤다. 이전 문구("조회 → 예약 → BCrypt")는 순서 서술 불일치였고 정책(공유 카운터·BCrypt 전 예약·일치 시 되돌림·`Retry-After`·오류 판정 순서)은 바뀌지 않는다. 오래된 `ver`는 요청마다 인증 필터(SPEC §10.1)가 먼저 `401`로 거부하므로 서비스 안의 `ver` 확인은 인증 뒤 경쟁 구간에만 해당한다.
- [별도 승인] 백업 보존 기간, 복원 후 탈퇴 재적용 명령. 로그나 DB 안 감사 기록만으로는 재등장 방지를 보장하지 못하므로 복원 전 현재 DB에서 탈퇴 목록(id·`userCreatedAt`·탈퇴 시각, 체크섬)을 꺼내 두고, 복원 후 서비스 재개 전 id와 가입 시각이 모두 같은 사용자만 다시 삭제하는 절차를 검토했다(설계 §8.5).
- **현재 비밀번호 확인 (2026-12-24 P7-9 보완, 사용자 승인·구현)**: `POST /api/v1/me/password-verification` `{"currentPassword":"..."}` → 일치 `204`, 불일치 `400 CURRENT_PASSWORD_MISMATCH`. 탈퇴 화면이 마지막 확인을 보여 주기 전에 쓴다. 대상은 JWT의 본인뿐이고 이메일 인증 예외·점검 중 차단이다.
  - 순서: 시도 한도 1 증가 → 불일치 한도 1 예약 → 해시·`token_version` 한 번 조회(행 없음·`ver` 불일치 `401`) → BCrypt. 한도를 넘으면 조회와 BCrypt를 하지 않고 `429`·`Retry-After`다. 일치하면 같은 창일 때만 불일치 예약을 되돌린다. 시도 한도는 되돌리지 않는다.
  - 부수 효과 없음: DB·토큰·세션·감사 기록·파일을 바꾸지 않는다. 바뀌는 것은 메모리 요청 제한 카운터뿐이다.
  - 이 확인은 탈퇴 권한을 만들지 않는다. 탈퇴 요청은 비밀번호·토큰 버전·마지막 관리자를 처음부터 다시 확인하므로, 확인 뒤 비밀번호가 바뀌거나 세션이 무효가 되면 탈퇴는 거부된다.
### 11.5 이메일 인증·점검 접근
| 엔드포인트 | 이메일 인증 | 점검 중 |
|---|---|---|
| `GET /api/v1/me`, `POST /api/v1/me/logout-all`, `PUT /api/v1/me/password` | 예외(기존) | 허용(기존) |
| `PATCH /api/v1/me`, `GET`·`DELETE /api/v1/me/profile-image`, `POST /api/v1/me/withdrawal`, `POST /api/v1/me/password-verification`(2026-12-24) | 예외 | 차단 |
| `PUT /api/v1/me/profile-image` | 필요 | 차단 |
| 기존 금융 API 17개 | 필요 | 차단 |
- 이메일 인증 예외 8개(2026-12-24 현재 비밀번호 확인 추가로 7 → 8)와 점검 허용 3개는 독립 목록이다. 운영 엔드포인트는 58 → 59, 점검 중 인증 요청 차단은 25 → 26이다.
- (2026-12-26 P7-10 보완) 회원 확인 API(§10.5) 추가로 운영 엔드포인트는 59 → 60, 관리자용은 18 → 19다. 이메일 인증 예외 8개, 점검 허용 3개, 점검 중 인증 요청 차단 26개는 그대로다.
- (2026-12-28 P7-11B) 재설정 링크 확인 API(§10.4) 추가로 운영 엔드포인트는 60 → 61, 공개는 11 → 12다. 이메일 인증 예외 8개, 점검 허용 3개, 점검 중 인증 요청 차단 26개는 그대로다.
### 11.6 요청 제한
- 사진 업로드: 사용자 키 `PROFILE_IMAGE_UPLOAD_USER` 1시간 10회. 인증·점검·이메일 인증을 통과한 `PUT` 시도를 결과와 관계없이 센다(예약·되돌림 없음). 멀티파트 해석 전 전용 필터에서 적용하고 같은 필터가 `Content-Length` 초과를 본문 없이 `413`으로 거부한다. 초과 `429` + `Retry-After`(§10.3 계산).
- 회원 탈퇴: 현재 비밀번호 불일치 사용자 15분 5회를 비밀번호 변경과 **공유**한다(같은 `CURRENT_PASSWORD_MISMATCH_USER` 키, 두 기능 합계 5회). 실패 예약(BCrypt 전)·일치 시 같은 창이면 되돌림·초과 시 `429`·`Retry-After`(창 끝까지 남은 초 올림, 최소 1) 계약은 그대로다. 두 기능을 번갈아 호출해도 우회할 수 없음을 Y3 통합 테스트로 확인한다. IP 한도는 두지 않고 로그인·비밀번호 재설정 요청 제한은 바꾸지 않는다.
- 현재 비밀번호 확인(2026-12-24): 사용자 15분 10회(시도 전체)와 위 불일치 한도(세 기능 합계 15분 5회)를 함께 적용한다(§11.4).
- 엔드포인트 전체 버킷은 추가하지 않는다(고정 6개). 전체 버킷·사용자 키 정책·overflow 버킷의 집계 기준은 §10.3 PY 주석.
### 11.7 하위 호환
- `GET /api/v1/me`·`GET /api/v1/admin/admins`는 필드·헤더 추가만 한다(§10.10). 회원가입 응답(3필드)·`409`·점검 차단은 그대로다.
