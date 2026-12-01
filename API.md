# API.md — REST API 및 DTO 계약

> 관련 문서: `SPEC.md`(기능), `SCHEMA.md`(DB), `AGENTS.md`(개발 규칙), `DATASET.md`(데이터).
> 이 문서는 **API 엔드포인트, 요청·응답 필드, DTO 모양, 필드 이름 매핑**의 기준이다. 기능 정책은 SPEC, DB는 SCHEMA가 기준이다(AGENTS.md §0).
> 이 문서는 **계약을 먼저 쓰고 구현이 따르는(contract-first)** 문서다. 구현 후 springdoc·FastAPI가 만든 OpenAPI와 비교한다(§8).
## 0. 결정 사항 (2026-11-24)

| # | 항목 | 결정 | 근거 |
|---|---|---|---|
| 1 | 프론트엔드 | **Vue로 만든다** | CORS 설정 필요(§1.4) |
| 2 | 인증 | **Access 토큰만** 사용 (Refresh 토큰 없음) | 개인 프로젝트 범위. 한계는 §2.3 |
| 3 | 거래 수정·삭제 | **CSV 거래는 불가, 수동 등록 거래만 수정·소프트 삭제** (2026-11-24 변경) | CSV는 원본 파일이 기준이라 바꾸지 않는다. 수동 거래는 사용자가 입력한 데이터라 오타를 고칠 수 있어야 한다. 분류 확정(§4.4)은 원장 편집이 아니라 분석 라벨 수정이라 모든 지출에 허용한다 |
| 4 | 필드 이름 | 외부 API는 `camelCase`, 내부 Analytics API는 `snake_case`, 시스템 간 명시적 매핑 | AGENTS.md §1.3 |
| 5 | 페이지네이션 | **커서 방식** | offset 방식보다 안정적인 페이지 이동과 인덱스 기반 조회 성능을 제공한다. 세부 보장 범위는 §1.6을 따른다 |

나머지는 저장소에 있는 각 문서의 현재 내용을 따른다(이 문서에 버전 번호를 적지 않는다). 각 영역의 기준 문서는 AGENTS.md §0 표를 따른다.
## 1. 공통 규칙
### 1.1 주소와 형식
- 외부 API 기본 경로: `/api/v1`. 내부 Analytics API: `/internal/v1`(§7).
- 사용자 데이터는 **`/api/v1/me/...`** 경로로만 접근한다. 경로·쿼리·본문에 `userId`를 받지 않는다(AGENTS.md §5).
- 요청·응답 본문: `application/json; charset=UTF-8`. 파일 업로드만 `multipart/form-data`.
- 모든 응답에 `X-Request-Id` 헤더를 준다. 요청에 있으면 그 값을 쓰고, 없으면 서버가 만든다. 에러 응답의 `traceId`와 같은 값이다.
### 1.2 값 표현
| 종류 | 표현 | 예 |
|---|---|---|
| 원 단위 금액 | JSON 정수 (원) | `2925113` |
| 소수가 있는 값 (일평균, 개월 수, 점수, 환율) | **10진수 문자열** | `"30814.13"`, `"3.5"`, `"1345"` |
| 날짜 | ISO 8601 날짜 | `"2019-10-01"` |
| 연월 | `YYYY-MM` | `"2019-10"` |
| 일시 | ISO 8601, KST 오프셋 | `"2026-11-24T15:31:00+09:00"` |
| 상태값·종류 | 대문자 문자열 enum | `"FIXED"`, `"CASH_SHORTAGE"` |
| 값 없음 | 필드를 생략하지 않고 `null` | `"depletionDate": null` |

- 금액이 정수인 이유: 원화는 소수가 없다.
- **JavaScript 안전 정수 범위**: JSON 숫자는 Vue에서 `Number`로 읽히고, `Number.MAX_SAFE_INTEGER`(2^53 − 1, 약 9천조)까지만 정확하다.
  - 입력 금액 상한은 모든 필드 공통 **999,999,999,999원(약 1조)**. 합계·시뮬레이션 결과는 따로 검사해 범위를 넘으면 `422 AMOUNT_OUT_OF_RANGE`(SPEC §2.3). 최솟값은 필드마다 다르다:
    | 필드 | 최솟값 | 이유 |
    |---|---:|---|
    | 거래 금액 (`amount`, 수동 등록·수정, CSV 행) | 1원 | 0원 거래는 의미가 없다. 방향은 `txType`이 나타낸다 |
    | `currentBalance` | 0원 | 잔액이 없는 사용자 |
    | `payAmount` | 0원 | 급여가 없는 사용자(무직, 퇴사 시나리오) |
    | `targetSavings` | 0원 | 저축 목표가 없는 사용자 |
    | 런웨이 시뮬레이션의 `currentBalance`·`payAmount` | 0원 | 프로필과 같다 |
    | 급여 시뮬레이션의 `newMonthlyIncome` | 현재 환산 월급 + 1원 | 인상분이 0 이하면 `400 INVALID_INCOME_INCREASE` |
    | 급여 시뮬레이션의 `targetSavings` | 0원 | 프로필과 같다 |
  - 시뮬레이션 잔액은 음수가 될 수 있다(`minBalance`). 계산값이 `±(2^53 − 1)`을 벗어나면 응답하지 않고 `422 AMOUNT_OUT_OF_RANGE`를 준다.
  - ID: `BIGINT IDENTITY`는 1부터 하나씩 늘어 실제로 2^53에 닿지 않는다. 그래도 서버는 응답 직렬화 시 2^53 − 1을 넘는 정수가 있으면 오류로 기록한다.
- 소수 값을 문자열로 주는 이유: JSON 숫자는 받는 쪽에서 float로 읽혀 오차가 생긴다. Vue는 화면 표시만 하고 계산하지 않는다.
### 1.3 공통 헤더
| 헤더 | 방향 | 용도 |
|---|---|---|
| `Authorization: Bearer <token>` | 요청 | 인증 (§2) |
| `Idempotency-Key` | 요청 | 업로드·수동 등록에 필수. UUID 권장, 최대 100자. 유효기간 24시간: 그 안의 같은 요청은 저장된 응답, 다른 요청은 `409 IDEMPOTENCY_KEY_REUSED`. 24시간이 지난 키는 신규 키로 처리된다 (SPEC §2.4) |
| `If-Match` | 요청 | 낙관적 락. 조회 때 받은 `ETag` 값을 그대로 보낸다 |
| `ETag` | 응답 | 리소스 버전. 형식 `"<version>"` (예: `"3"`) |
| `X-Request-Id` | 요청·응답 | 요청 추적 |
### 1.4 CORS (Vue 프론트엔드)
- 허용 출처: 환경 변수 `APP_CORS_ALLOWED_ORIGINS` (개발 기본값 `http://localhost:5173`). `*`은 쓰지 않는다.
- 허용 메서드: `GET, POST, PUT, PATCH, DELETE, OPTIONS`
- 허용 요청 헤더: `Authorization, Content-Type, Idempotency-Key, If-Match, X-Request-Id`
- 노출 응답 헤더: `ETag, X-Request-Id, Location`
- 쿠키를 쓰지 않으므로 `allowCredentials = false`.
### 1.5 에러 응답
모든 에러는 AGENTS.md §7의 형식이다. 코드는 SPEC §6 표에 있는 것만 쓴다.
```json
{
  "code": "INVALID_REQUEST",
  "message": "payday는 1에서 28 사이여야 합니다.",
  "timestamp": "2026-11-24T15:31:00+09:00",
  "traceId": "c0a8012e-7f3d-4b8e-9b1a-2f6d1e0c9a11",
  "errors": [{"field":"payday","reason":"must be between 1 and 28"}]
}
```
- `errors[].field`는 요청 필드 이름(camelCase)이다. 입력 검증 실패일 때만 포함한다.
- **역할 구분 (2026-11-25 명시):** `code`와 `errors[].field`·`reason`은 **기계 판독용 계약**이고 값이 바뀌지 않는다. `message`는 사용자에게 보여 줄 수 있는 **설명 문구**이며 개선을 위해 바뀔 수 있다. 클라이언트(Vue, P7)는 `message` 문자열로 오류를 판별하지 않고 `code`(+ `field`·`reason`)로 분기한다. `traceId`는 개발자·문의용 식별자로 화면에는 보조 정보로만 표시한다.
- `500` 응답의 `message`는 항상 고정 문구다. 내부 예외 메시지·SQL·스택 트레이스·파일 저장 경로는 어떤 응답에도 담지 않는다.
### 1.6 커서 페이지네이션
목록 API는 모두 같은 방식이다.

**요청 쿼리**
| 이름 | 기본값 | 설명 |
|---|---|---|
| `limit` | 50 | 1~100. 범위 밖이면 `400 INVALID_REQUEST` |
| `cursor` | 없음 | 이전 응답의 `nextCursor`. 첫 페이지는 생략 |

**응답 본문**
```json
{"items":[],"nextCursor":"eyJrIjpbIjIwMTktMDktMjIiLDc5N119","hasNext":true}
```
- 커서는 **마지막 항목의 정렬 키**를 JSON으로 만든 뒤 base64url로 인코딩한 불투명 문자열이다. 클라이언트는 해석하지 않는다.
  - 거래: `(transactedOn, id)` 내림차순 → `{"k":["2019-09-22",797]}`
  - 업로드·알림: `(createdAt, id)` 내림차순
- 다음 페이지 쿼리(거래 예):
  ```sql
  SELECT ... FROM transactions
   WHERE user_id = :userId
     AND (transacted_on, id) < (:lastTransactedOn, :lastId)
     -- + 필터 조건
   ORDER BY transacted_on DESC, id DESC
   LIMIT :limit + 1;
  ```
  `limit + 1`건을 읽어 한 건이 더 있으면 `hasNext = true`. 인덱스는 SCHEMA §5 `idx_tx_user_date (user_id, transacted_on DESC, id DESC)`.
- 커서에는 필터가 들어가지 않는다. 다음 페이지를 요청할 때도 **같은 필터를 다시 보낸다**. 필터를 바꾸면 커서 없이 첫 페이지부터 조회한다.
- 커서를 해석할 수 없으면 `400 INVALID_REQUEST`(`errors[].field = "cursor"`). 커서를 조작해도 쿼리에 `user_id` 조건이 있어 다른 사용자의 데이터는 보이지 않으므로 서명하지 않는다.
- offset을 쓰지 않는 이유: 조회 중에 새 거래가 적재되면 offset 방식은 같은 행을 두 번 보여주거나 건너뛴다. 뒤 페이지로 갈수록 느려지기도 한다.
- **커서 방식이 보장하는 것과 못 하는 것**
  - 보장: 조회 중에 다른 행이 추가돼도 **이미 본 행이 다시 나오지 않는다**. 각 페이지는 정렬 키로 이어지기 때문이다.
  - 못 함: 조회 도중 수동 거래의 **거래일이 바뀌면**(§4.4 수정) 그 행은 한 번 더 보이거나 빠질 수 있고, 아직 보지 않은 위치에 새 행이 끼어들면 그 행은 뒤 페이지에 나온다. 삭제된 행은 다음 페이지부터 빠진다.
  - 전체를 정확히 다시 보려면 커서 없이 처음부터 조회한다. Vue는 수정·삭제 후 목록을 처음부터 다시 불러온다.
## 2. 인증
### 2.1 방식
- **JWT Access 토큰만** 쓴다. 서명 `HS256`, 비밀키는 환경 변수 `APP_JWT_SECRET`(32바이트 이상).
- 유효 기간 **60분**. 클레임: `sub`(사용자 ID), `iat`, `exp`. 이메일 등 개인정보는 넣지 않는다.
- 서버는 토큰을 저장하지 않는다(stateless).
- 비밀번호는 BCrypt(cost 10)로 저장한다.
### 2.2 Vue에서의 토큰 보관
- 토큰은 **메모리(Pinia store)에 두고 `sessionStorage`에 복사**한다. 새로고침해도 유지되고, 탭을 닫으면 지워진다.
- 모든 API 요청에 `Authorization: Bearer <token>`을 붙인다(axios interceptor).
- `401` 응답을 받으면 토큰을 지우고 로그인 화면으로 보낸다. 만료 직전 자동 갱신은 없다.
- XSS로 토큰이 탈취될 수 있으므로: 사용자 데이터(거래 설명 등)를 `v-html`로 출력하지 않는다. 배포 시 `Content-Security-Policy` 헤더를 둔다.
### 2.3 Access 토큰만 쓸 때의 한계 (README에 명시)
- 로그아웃은 클라이언트가 토큰을 버리는 것이다. 이미 발급된 토큰은 만료(최대 60분)까지 서버가 막을 수 없다.
- 60분이 지나면 작업 중이라도 다시 로그인해야 한다.
- 확장할 때는 Refresh 토큰(재발급 시 교체)과 `refresh_tokens` 테이블을 추가한다.
### 2.4 엔드포인트
#### `POST /api/v1/auth/signup` — 회원가입 (인증 불필요)
```json
{"email":"demo@example.com","password":"Passw0rd!demo"}
```
- 검증: `email` 형식·최대 100자, `password`는 8자 이상이고 **UTF-8로 72바이트 이하**.
  - BCrypt는 72바이트를 넘는 부분을 조용히 버린다. 한글은 한 글자가 3바이트라 "64자 이하"만 검사하면 한글 25자 이후는 비밀번호에 반영되지 않는다. 그래서 글자 수가 아니라 바이트 수로 막는다.
- `201 Created`, `Location: /api/v1/me`
```json
{"userId":1,"email":"demo@example.com","createdAt":"2026-11-24T15:31:00+09:00"}
```
- 이미 있는 이메일(대소문자 무시): `409 EMAIL_ALREADY_EXISTS`
#### `POST /api/v1/auth/login` — 로그인 (인증 불필요)
```json
{"email":"demo@example.com","password":"Passw0rd!demo"}
```
- `200 OK`
```json
{"accessToken":"eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.sig","tokenType":"Bearer","expiresIn":3600}
```
- 이메일이 없거나 비밀번호가 틀리면 둘 다 `401 INVALID_CREDENTIALS` (어느 쪽이 틀렸는지 알려주지 않는다).
#### `GET /api/v1/me` — 내 정보
```json
{"userId":1,"email":"demo@example.com","createdAt":"2026-11-24T15:31:00+09:00"}
```
## 3. 재무 프로필
#### `GET /api/v1/me/financial-profile`
- `200 OK`, `ETag: "3"`
```json
{
  "currentBalance": 5000000,
  "balanceAsOf": "2019-10-01",
  "payCycle": "BIWEEKLY",
  "payAmount": 2690000,
  "payday": null,
  "payAnchorDate": "2019-09-27",
  "targetSavings": 0,
  "monthlyIncome": 5828333,
  "staleBalance": true,
  "updatedAt": "2026-11-24T15:31:00+09:00"
}
```
- `monthlyIncome`은 저장값이 아니라 환산 월급 계산값이다(SPEC §3.D).
- `staleBalance`: `balanceAsOf`가 오늘보다 35일 넘게 지났으면 `true` (SPEC §3.0).
- 프로필이 아직 없으면 `404 RESOURCE_NOT_FOUND`(프로필 리소스 자체가 없음). Vue는 이때 프로필 입력 화면을 보여준다.
#### `PUT /api/v1/me/financial-profile` — 생성 또는 전체 교체
```json
{
  "currentBalance": 5000000,
  "balanceAsOf": "2019-10-01",
  "payCycle": "BIWEEKLY",
  "payAmount": 2690000,
  "payday": null,
  "payAnchorDate": "2019-09-27",
  "targetSavings": 0
}
```
- 프로필이 없을 때: `If-Match` 없이 보내면 생성, `201 Created`.
- 프로필이 있을 때: **`If-Match` 필수**. 없으면 `400 INVALID_REQUEST`, 버전이 다르면 `409 CONCURRENT_MODIFICATION`(SPEC §6). 성공하면 `200 OK`와 새 `ETag`.
- 검증: SCHEMA §2 제약과 같다. `MONTHLY`면 `payday`(1~28) 필수·`payAnchorDate`는 `null`, `BIWEEKLY`면 반대. `balanceAsOf`는 오늘(KST)보다 미래일 수 없다.
- 프로필을 처음 만들거나 **어떤 값이든 실제로 바뀌면** 프로필 `version`이 오르고 아웃박스에 `ForecastRequested` 이벤트를 기록한다. 이 이벤트로 스냅샷을 다시 만들고 알림을 확인한다(SPEC §3.0, §4). 모든 값이 같은 `PUT`은 버전·`ETag`·이벤트가 바뀌지 않는다.
- 응답 본문은 `GET`과 같다.
## 4. 업로드와 거래
### 4.1 `POST /api/v1/me/imports` — CSV 업로드 접수
- 헤더: `Idempotency-Key` 필수.
- 본문 `multipart/form-data`:
  | 파트 | 필수 | 설명 |
  |---|---|---|
  | `file` | O | CSV, 10MB 이하 |
  | `sourceType` | O | `KAGGLE_SAMPLE` \| `DOMESTIC_CARD` |
  | `exchangeRate` | `KAGGLE_SAMPLE`이면 O | 10진수 문자열, 예 `"1345"` |
- `202 Accepted`, `Location: /api/v1/me/imports/12`
```json
{"importId":12,"status":"PENDING","duplicateOf":null}
```
- 이미 `COMPLETED`된 같은 파일이면 새로 접수하지 않고 `200 OK`와 `{"importId": 7, "status": "COMPLETED", "duplicateOf": 7}`.
- 에러: `400 INVALID_FILE_FORMAT`(헤더·인코딩 불일치), `413 FILE_TOO_LARGE`, `409 IMPORT_IN_PROGRESS`, `409 IDEMPOTENCY_KEY_REUSED`.
- 멱등성 키의 `request_hash`는 파일 SHA-256 + `sourceType` + `exchangeRate`로 계산한다. `exchangeRate`는 끝자리 0을 뗀 값으로 비교한다(`"1345"`와 `"1345.00"`은 같다).
- 검증(2026-11-25): `exchangeRate`는 0보다 크고 정수부 8자리·소수 4자리 이하(`NUMERIC(12,4)`), `DOMESTIC_CARD`에 보내면 `400 INVALID_REQUEST`. 확장자가 `.csv`가 아니거나 빈 파일, 인코딩·헤더 불일치는 `400 INVALID_FILE_FORMAT`.
- **오류 `message` (2026-11-25 개선, 사용자 승인).** 상태·`code`·`field`·`reason`은 개선 전과 같고 `message`만 분기별로 다르다. 검사 순서도 그대로다(`sourceType` → `exchangeRate` → `file` 누락 → 크기 → 확장자·빈 파일 → 파일 이름 길이 → 인코딩·헤더·CSV 구조). `Idempotency-Key`는 컨트롤러에서 가장 먼저 검사한다.

  | 상황 | HTTP · `code` | `errors[].field` / `reason` (변경 없음) | `message` |
  |---|---|---|---|
  | `Idempotency-Key` 없음·공백 | 400 `INVALID_REQUEST` | `Idempotency-Key` / `required header is missing` | 요청 식별 정보가 누락되었습니다. 다시 시도해 주세요. |
  | `Idempotency-Key` 100자 초과 | 400 `INVALID_REQUEST` | `Idempotency-Key` / `must be at most 100 characters` | 요청 식별 정보가 올바르지 않습니다. 다시 시도해 주세요. |
  | `sourceType` 없음·지원 안 함 | 400 `INVALID_REQUEST` | `sourceType` / `must be KAGGLE_SAMPLE or DOMESTIC_CARD` | 지원하지 않는 데이터 유형입니다. KAGGLE_SAMPLE 또는 DOMESTIC_CARD 중에서 선택해 주세요. |
  | `DOMESTIC_CARD`에 환율 | 400 `INVALID_REQUEST` | `exchangeRate` / `must be empty for KRW files` | 국내 카드 데이터는 원화이므로 환율을 입력할 수 없습니다. |
  | `KAGGLE_SAMPLE`에 환율 없음 | 400 `INVALID_REQUEST` | `exchangeRate` / `required for KAGGLE_SAMPLE` | 원화 환산에 필요한 환율을 입력해 주세요. |
  | 환율 형식·범위 오류(0 이하, 문자, 정수 9자리 이상, 소수 5자리 이상, 지수 표기) | 400 `INVALID_REQUEST` | `exchangeRate` / `must be a positive decimal with up to 8 integer and 4 fraction digits` | 환율은 0보다 큰 숫자로, 정수 8자리·소수 4자리 이내로 입력해 주세요. |
  | `file` 파트 없음 | 400 `INVALID_REQUEST` | `file` / `required part is missing` | 업로드할 CSV 파일을 선택해 주세요. |
  | 파일 이름 255자 초과 | 400 `INVALID_REQUEST` | `file` / `file name must be at most 255 characters` | 파일 이름은 255자 이하여야 합니다. |
  | 10MB(10,485,760바이트) 초과 | 413 `FILE_TOO_LARGE` | — | CSV 파일은 최대 10MB까지 업로드할 수 있습니다. |
  | 확장자가 `.csv`가 아님(이름 없음 포함) | 400 `INVALID_FILE_FORMAT` | — | CSV(.csv) 파일만 업로드할 수 있습니다. |
  | `.csv`지만 0바이트 | 400 `INVALID_FILE_FORMAT` | — | 빈 파일은 업로드할 수 없습니다. |
  | UTF-8(BOM 포함)·CP949 어느 쪽으로도 읽을 수 없음 | 400 `INVALID_FILE_FORMAT` | — | 지원하지 않는 파일 인코딩입니다. UTF-8 또는 CP949 형식을 확인해 주세요. |
  | 첫 줄이 선택한 유형의 헤더와 다름 | 400 `INVALID_FILE_FORMAT` | — | 선택한 데이터 유형과 CSV 파일의 형식이 일치하지 않습니다. |
  | 빈 줄만 있어 헤더가 없음 | 400 `INVALID_FILE_FORMAT` | — | CSV 파일에 헤더(첫 줄)가 없습니다. |
  | CSV 구조 오류(닫히지 않은 따옴표 등 파서 오류) | 400 `INVALID_FILE_FORMAT` | — | CSV 파일의 구조가 올바르지 않습니다. |
  | 같은 키·다른 요청 | 409 `IDEMPOTENCY_KEY_REUSED` | — | 이전 요청과 다른 내용입니다. 새로운 요청으로 다시 시도해 주세요. |
  | 같은 사용자의 업로드가 `PENDING`/`PROCESSING` | 409 `IMPORT_IN_PROGRESS` | — | 현재 다른 CSV 파일을 처리하고 있습니다. 완료 후 다시 시도해 주세요. |

  - 헤더 불일치 문구는 "유형을 잘못 골랐다"와 "지원하지 않는 형식의 파일"을 구분하지 않는다. 서버가 실제로 아는 것은 헤더가 다르다는 사실뿐이기 때문이다.
  - P2 수동 등록(`POST /api/v1/me/transactions`)의 `Idempotency-Key` 누락·재사용 문구는 이번에 바꾸지 않았다(기존 "입력값이 올바르지 않습니다." / "같은 Idempotency-Key로 다른 요청을 보냈습니다."). 통일은 P7에서 별도 승인 후 검토한다.
  - Swagger UI는 필수 헤더가 비어 있으면 요청을 보내지 않는다. 헤더 누락은 `curl.exe`로 직접 확인한다(`docs/manual-test/p3/README.md` §4).
### 4.2 `GET /api/v1/me/imports/{importId}` — 처리 상태
- Vue는 `status`가 `PENDING`/`PROCESSING`인 동안 **2초 간격으로 폴링**한다(최대 5분).
```json
{
  "importId": 12,
  "sourceType": "KAGGLE_SAMPLE",
  "originalFilename": "personal_transactions.csv",
  "status": "COMPLETED",
  "exchangeRate": "1345",
  "totalRows": 806,
  "insertedCount": 806,
  "skippedDuplicateCount": 0,
  "failedCount": 0,
  "failedRows": [],
  "periodStart": "2018-01-01",
  "periodEnd": "2019-09-30",
  "warnings": [],
  "warningCount": 0,
  "errorMessage": null,
  "createdAt": "2026-11-24T15:31:00+09:00",
  "completedAt": "2026-11-24T15:31:04+09:00"
}
```
- `failedRows`: 최대 100건 `[{ "row": 15, "reason": "INVALID_DATE" }]`. 나머지는 `failedCount`로만 센다. `row`는 헤더를 뺀 CSV 레코드 순번(1부터), 사유 목록은 SPEC §2.5 ⑤.
- `warnings`: 최대 100건(2026-11-25 승인, D1). 서버는 전부 저장하지만 응답에는 앞의 100건(행 번호 순)만 담는다.
- `warningCount` (2026-11-25 추가, 승인): 생략된 경고를 포함한 **전체 경고 수**. 경고가 없거나 아직 적재 전·실패한 import면 `0`. 다른 import의 적재에서 재매칭된 취소 행의 경고가 지워지면 그 매칭과 같은 트랜잭션에서 함께 줄어든다. 기존 필드는 바뀌지 않는다. DB 컬럼은 추가하지 않았다(`import_batches.warnings.totalCount`, SCHEMA §3).
- `warnings`: `[{ "type": "REFUND_UNMATCHED", "row": 40, "reason": "AMOUNT_MISMATCH" }]`, `[{ "type": "POSSIBLE_MANUAL_DUPLICATE", "row": 52, "transactionId": 901 }]` (SPEC §2.2, §2.4).
### 4.3 `GET /api/v1/me/imports` — 업로드 이력
- 커서 페이지네이션(§1.6), 정렬 `(createdAt, id)` 내림차순. `items`는 §4.2에서 `failedRows`, `warnings`를 뺀 요약이다. 따라서 `warningCount`는 포함된다.
### 4.3.1 업로드 결과 표시 지침 (P7 참고, 2026-11-25)
코드 값과 저장값은 바꾸지 않는다. 아래 문구는 Vue가 **코드를 키로** 찾아 보여 줄 권장 문구이며, 서버는 이 문구를 응답에 넣지 않는다.

**네 가지 결과를 구분한다**

| 구분 | 어디서 알 수 있나 | 의미 | 화면 표시 |
|---|---|---|---|
| ① HTTP 요청 실패 | `POST /imports`의 4xx·5xx, 공통 오류 형식 | 접수 자체가 안 됨. import가 만들어지지 않고 저장 파일도 남지 않음 | 업로드 폼 옆 오류. 서버 `message`를 그대로 써도 되지만 분기는 `code`·`field`·`reason`으로. `field`가 있으면 해당 입력 아래에 표시 |
| ② 비동기 적재 실패 | `GET /imports/{id}`가 `status = FAILED`, `errorMessage` 코드 | 접수는 됐지만 적재 결과가 0건(전체 롤백) | 결과 화면의 실패 배너 + `errorMessage` 매핑 문구. `FAILURE_RATE_EXCEEDED`면 `failedRows`도 함께 |
| ③ 일부 행 검증 실패 | `status = COMPLETED`이고 `failedCount > 0`, `failedRows[].reason` | 정상 행은 저장됐고 일부 행만 건너뜀(실패율 50% 이하) | 성공 표시 + "n개 행을 건너뛰었습니다" + 행 번호별 사유 표. 100건을 넘으면 `failedCount`로 전체 수만 |
| ④ 정상 적재 후 경고 | `status = COMPLETED`, `warningCount > 0`, `warnings[]` | 저장은 정상. 확인을 권하는 안내(오류 아님) | 성공 표시 + 주의 아이콘 + 경고 목록. 100건을 넘으면 `warningCount`로 전체 수 |

**② `errorMessage` (FAILED)**

| 코드 | 의미 | 권장 문구 |
|---|---|---|
| `FAILURE_RATE_EXCEEDED` | 실패 행이 전체의 50%를 넘어 아무것도 저장하지 않음 | 오류가 있는 행이 너무 많아(50% 초과) 파일 전체를 저장하지 않았습니다. 아래 행을 확인해 주세요. |
| `NO_DATA_ROWS` | 헤더만 있고 데이터 행이 없음 | 파일에 거래 데이터가 없습니다. |
| `INVALID_FILE_FORMAT` | 워커가 파일을 다시 읽을 때 형식 오류(접수 검증 이후라 보통 생기지 않음) | 파일 형식을 읽을 수 없습니다. 파일을 확인한 뒤 다시 업로드해 주세요. |
| `FILE_UNAVAILABLE` | 저장된 업로드 파일을 읽을 수 없음 | 업로드한 파일을 처리할 수 없습니다. 다시 업로드해 주세요. |
| `UNSUPPORTED_SOURCE_TYPE` | 저장된 `sourceType`에 맞는 어댑터 없음(정상 경로에서는 생기지 않음) | 지원하지 않는 데이터 유형입니다. |
| `MAX_ATTEMPTS_EXCEEDED` | 적재를 3번 시도했지만 끝내지 못함 | 처리 중 문제가 반복되어 중단했습니다. 잠시 후 다시 업로드해 주세요. |

**③ `failedRows[].reason` (SPEC §2.5 ⑤)**

| 코드 | 권장 문구 |
|---|---|
| `MISSING_FIELD` | 필수 값이 비어 있습니다. |
| `COLUMN_COUNT_MISMATCH` | 열 개수가 헤더와 다릅니다. |
| `INVALID_DATE` | 날짜 형식이 올바르지 않습니다. |
| `FUTURE_DATE` | 업로드한 날짜(한국 시간)보다 뒤의 거래입니다. |
| `INVALID_AMOUNT` | 금액 형식이 올바르지 않습니다. |
| `AMOUNT_OUT_OF_RANGE` | 금액이 허용 범위(원화 환산 1원 ~ 999,999,999,999원)를 벗어났습니다. |
| `UNKNOWN_TRANSACTION_TYPE` | 거래 유형(debit/credit)을 알 수 없습니다. |
| `UNKNOWN_CATEGORY` | 지원하지 않는 카테고리(업종)입니다. |
| `INVALID_CANCEL_FLAG` | 취소여부 값은 Y 또는 N이어야 합니다. |
| `CANCEL_FLAG_CONFLICT` | 취소가 아닌 거래(N)인데 금액이 음수입니다. |
| `DESCRIPTION_TOO_LONG` | 거래 설명이 너무 깁니다(200자 초과). |
| `ACCOUNT_NAME_TOO_LONG` | 계좌·카드 이름이 너무 깁니다(50자 초과). |

**④ `warnings[]` (`type`, 필요하면 `reason`)**

| `type` / `reason` | 의미 | 권장 문구 |
|---|---|---|
| `POSSIBLE_MANUAL_DUPLICATE` (`transactionId`) | 같은 날짜·금액·가맹점의 수동 등록 거래가 있음. 둘 다 저장됨 | 직접 등록한 거래와 중복일 수 있습니다. 필요하면 수동 거래를 삭제해 주세요. |
| `REFUND_UNMATCHED` / `AMOUNT_MISMATCH` | 같은 가맹점 원거래는 있지만 금액이 다름(부분 환불은 지원 안 함) | 원거래와 금액이 달라 취소 거래를 연결하지 못했습니다. |
| `REFUND_UNMATCHED` / `ORIGINAL_NOT_FOUND` | 원거래를 찾지 못함(나중에 원거래가 올라오면 자동으로 연결되고 경고가 사라짐) | 취소 거래의 원거래를 찾지 못했습니다. 원거래가 포함된 파일을 올리면 자동으로 연결됩니다. |
| `REFUND_UNMATCHED` / `ALREADY_REFUNDED` | 같은 금액 원거래가 모두 이미 다른 취소와 연결됨 | 이미 취소 처리된 거래라 연결하지 못했습니다. |

- `failedRows[].row`, `warnings[].row`는 헤더를 뺀 레코드 순번이다. 화면에서 "파일의 n번째 줄"로 보여 주려면 +1(헤더)을 더한다.
- **입력 사전 검증(P7):** 확장자 `.csv`, 크기 10MB 이하, `sourceType` 선택 필수, `KAGGLE_SAMPLE`이면 환율 필수(정규식 `^\d{1,8}(\.\d{1,4})?$`, 0 초과, 기본 입력값 1345), `DOMESTIC_CARD`면 환율 입력란 비활성화, 요청마다 새 UUID를 `Idempotency-Key`로. 사전 검증은 편의일 뿐이며 서버 검증을 대신하지 않는다.
### 4.4 거래
#### `POST /api/v1/me/transactions` — 수동 등록
- 헤더: `Idempotency-Key` 필수. 카드 내역에 없는 **현금 거래 입력용**이다. 금액은 원화만 받는다.
```json
{
  "transactedOn": "2019-09-28",
  "description": "전통시장 현금",
  "amount": 23000,
  "txType": "EXPENSE",
  "category": "Groceries",
  "accountName": "Cash"
}
```
- 검증: `amount` 1 이상 정수, `transactedOn`은 오늘(KST) 이하, `category`는 `GET /categories` 목록 안의 값.
- `201 Created`, `Location: /api/v1/me/transactions/902`
```json
{"transaction":{"id":902,"transactedOn":"2019-09-28","description":"전통시장 현금","amount":23000,"txType":"EXPENSE","entryKind":"NORMAL","category":"Groceries","accountName":"Cash","source":"MANUAL","expenseType":"UNCLASSIFIED","classificationReason":null,"isUserOverridden":false,"isExcluded":false,"exclusionReason":null,"isAnomaly":false,"anomalyScore":null,"originalAmount":null,"originalCurrency":null,"editable":true,"version":0},"possibleDuplicates":[]}
```
- `editable`: `source = MANUAL`이면 `true`. Vue는 이 값으로 수정·삭제 버튼을 보여준다.
- `possibleDuplicates`: 같은 날짜·금액·정규화 가맹점의 기존 거래 ID 목록. 저장은 그대로 하고 경고만 준다. Vue는 **저장 전에** 같은 조건의 조회(`GET /me/transactions?from=&to=&q=`)로 확인 창을 띄우고, 이미 저장된 중복은 수동 거래 삭제(아래)로 정리한다.
#### `GET /api/v1/me/transactions` — 거래 목록
- 커서 페이지네이션(§1.6). 필터(모두 선택):
  | 쿼리 | 설명 |
  |---|---|
  | `from`, `to` | 거래일 범위 (포함) |
  | `txType` | `INCOME` \| `EXPENSE` |
  | `expenseType` | `FIXED` \| `VARIABLE` \| `UNCLASSIFIED` |
  | `category` | 표준 카테고리 |
  | `isAnomaly` | `true` \| `false` |
  | `includeExcluded` | 기본 `false`. `true`면 카드대금·취소 행도 포함 |
  | `q` | 가맹점 검색 (정규화 값 앞부분 일치) |
- `items`의 각 항목은 `POST` 응답의 `transaction`과 같은 모양이다. 응답 헤더 대신 항목마다 `version`을 준다.
#### `GET /api/v1/me/transactions/{transactionId}` — 거래 한 건
- `200 OK`, `ETag: "<version>"`. 본문은 목록 항목과 같다. 삭제된 거래는 `404 RESOURCE_NOT_FOUND`.
#### `PATCH /api/v1/me/transactions/{transactionId}` — 수동 거래 수정
- **수동 등록 거래만** 수정할 수 있다(SPEC §2.7). CSV 거래면 `409 TRANSACTION_NOT_EDITABLE`.
- 헤더: `If-Match: "<version>"` 필수. 불일치면 `409 CONCURRENT_MODIFICATION`.
- 바꿀 필드만 보낸다.
```json
{"amount":2300,"description":"전통시장 현금 (오타 수정)"}
```
- 수정 가능 필드: `transactedOn`, `description`, `amount`, `txType`, `category`, `accountName`. 검증은 수동 등록과 같다.
- `200 OK`, 새 `ETag`. 본문은 거래 한 건. 분석 결과(`expenseType`, `isAnomaly` 등)는 초기화되어 `UNCLASSIFIED`로 돌아오고, 재분석이 끝나면 바뀐다.
- 재전송 주의: 같은 요청을 두 번 보내면 두 번째는 `If-Match`가 옛 버전이라 `409`가 된다. Vue는 `409`를 받으면 다시 조회해서 이미 반영됐는지 확인한다.
#### `DELETE /api/v1/me/transactions/{transactionId}` — 수동 거래 삭제 (소프트 삭제)
- **수동 등록 거래만**. CSV 거래면 `409 TRANSACTION_NOT_EDITABLE`.
- 헤더: `If-Match`는 선택. 보내면 버전을 확인한다.
- `204 No Content`. 이미 삭제된 거래도 `204`(멱등). 삭제된 거래는 목록·집계·관측 일수에서 빠진다.
#### `PATCH /api/v1/me/transactions/{transactionId}/expense-type` — 분류 확정
- 원장 값(날짜·금액·가맹점)은 바꾸지 않고 **분석 라벨만** 확정한다(SPEC §3.A 우선순위 1).
- 헤더: `If-Match: "<version>"` 필수.
```json
{"expenseType":"FIXED","applyToSimilar":true}
```
- `applyToSimilar = true`면 같은 정규화 가맹점의 다른 거래에도 같은 값을 확정한다.
- `200 OK`: `{ "updatedCount": 3, "transaction": { ... } }`. 버전이 다르면 `409 CONCURRENT_MODIFICATION`. 수입·카드대금·취소 행이면 `400 INVALID_REQUEST`.
- 같은 트랜잭션에서 값이 실제로 바뀌었으면 `users.ledger_version`을 올리고 `AnomalyCheckRequested` 이벤트(영향 범위 재판정)를 기록한다(SPEC §3.0, §3.C).
### 4.5 `GET /api/v1/categories` — 표준 카테고리 (인증 불필요)
```json
{"items":[{"code":"Groceries","fixedByRule":false,"recurrenceExcluded":true},{"code":"Utilities","fixedByRule":true,"recurrenceExcluded":false}]}
```
- `fixedByRule`: SPEC §3.A 카테고리 규칙으로 `FIXED`가 되는지. `recurrenceExcluded`: 반복 판정 제외 목록인지.
### 4.6 제공하지 않는 것
- CSV 거래의 수정·삭제, 삭제된 수동 거래 되살리기, 업로드 취소, 회원 탈퇴.
- 데모 데이터를 다시 올리고 싶으면 새 계정으로 업로드한다.
## 5. 분석 결과
### 5.1 `GET /api/v1/me/forecast` — 월 지출 예측
- 기준일은 프로필의 `balanceAsOf`다(SPEC §3.0). 프로필이 없으면 `422 PROFILE_REQUIRED`. 런웨이(§5.2, §5.3)와 급여 시뮬레이션(§5.4)도 같다.
```json
{
  "asOfDate": "2019-10-01",
  "targetMonth": "2019-10",
  "basisStart": "2019-07-01",
  "basisEnd": "2019-09-30",
  "observedDays": 92,
  "coverageRatio": "1.00",
  "predictedMonthlyExpense": 2839248,
  "longTermMonthlyExpense": 2823473,
  "fixedMonthlyTotal": 1969874,
  "variableDailyAverage": "28044.30",
  "fixedSchedule": [{"name":"Mortgage Payment","amount":1479500,"billingDay":2}],
  "anomalyTotal": 431154,
  "lowConfidence": false,
  "source": "ANALYTICS",
  "degraded": false,
  "snapshotMonth": null,
  "staleBalance": true
}
```
- 예시 값은 D1 데모 프로필(`balanceAsOf = 2019-10-01`)을 SPEC의 예측 규칙으로 계산한 실제 값이다(DATASET.md §7). `fixedSchedule`은 9개 항목 중 첫 항목만 적었다.
- `source`: `ANALYTICS` \| `SNAPSHOT` \| `SIMPLE_AVERAGE` (SPEC §1.4).
- 관측 일수 30일 미만: `422 INSUFFICIENT_TRANSACTION_DATA`. 장애로 폴백도 불가: `503 ANALYTICS_UNAVAILABLE`.
### 5.2 `GET /api/v1/me/runway` — 저장된 프로필로 런웨이 계산
```json
{
  "status": "SUSTAINABLE",
  "monthlyIncome": 5828333,
  "longTermMonthlyExpense": 2823473,
  "netCashflow": 3004860,
  "startDate": "2019-10-02",
  "depletionDate": null,
  "depletionMonth": null,
  "depletesBeyondHorizon": false,
  "shortageDate": null,
  "minBalance": 3107252,
  "recoveryDate": null,
  "runwayDays": null,
  "runwayMonths": null,
  "monthlyBalances": [{"month":"2019-10","endBalance":7568796}],
  "forecast": {"source":"ANALYTICS","degraded":false,"lowConfidence":false,"targetMonth":"2019-10"},
  "staleBalance": true
}
```
- `status`와 날짜 필드의 관계는 SPEC §3.D 상태표와 같다. 해당 없는 날짜는 `null`.
- `runwayMonths`는 문자열(`"3.5"`), `DEPLETING`일 때만 값이 있다.
- 예시는 §3 프로필(잔액 5,000,000원, 2주 급여)의 계산 결과다. `monthlyBalances`는 60개월 중 첫 달만 적었다. `startDate`는 `balanceAsOf` 다음 날이다(SPEC §3.D).
- 같은 프로필에서 잔액만 300,000원이면 `status = "CASH_SHORTAGE"`, `shortageDate = "2019-10-02"`, `recoveryDate = "2019-10-11"`, `minBalance = -1592747`이 된다(DATASET.md §7).
### 5.3 `POST /api/v1/me/runway/simulations` — 가정값으로 런웨이 계산 (저장 안 함)
- 프로필 값 중 바꿔 보고 싶은 것만 보낸다. 보내지 않은 필드는 저장된 프로필 값을 쓴다. 상태를 바꾸지 않으므로 `Idempotency-Key`가 필요 없다.
```json
{
  "payCycle": "MONTHLY",
  "payAmount": 2000000,
  "payday": 25,
  "payAnchorDate": null
}
```
- `200 OK`, 본문은 §5.2와 같다. 위 예시(잔액 5,000,000원 유지 시 `currentBalance`를 빼고 보냄)는 `DEPLETING`, `depletionDate = "2020-01-24"`, `runwayDays = 115`, `runwayMonths = "3.7"`이다(DATASET.md §7 "급여 감소").
- `payCycle`을 바꾸면 그 주기에 맞는 필드도 함께 보내야 한다(검증은 §3과 같다).
### 5.4 `POST /api/v1/me/salary-simulations` — 급여 인상 시 추가 가용 예산 (저장 안 함)
```json
{"newMonthlyIncome":6500000,"targetSavings":300000}
```
- `targetSavings`를 생략하면 프로필 값을 쓴다.
- `200 OK`
```json
{
  "currentMonthlyIncome": 5828333,
  "newMonthlyIncome": 6500000,
  "incomeDelta": 671667,
  "deficitOffset": 0,
  "targetSavings": 300000,
  "extraMonthlyBudget": 371667,
  "extraDailyBudget": 11989,
  "remainingDeficit": 0,
  "newStatus": "SUSTAINABLE",
  "newDepletionDate": null
}
```
- `newMonthlyIncome <= currentMonthlyIncome`이면 `400 INVALID_INCOME_INCREASE`.
## 6. 알림
#### `GET /api/v1/me/alerts`
- 커서 페이지네이션(§1.6), 정렬 `(createdAt, id)` 내림차순. 쿼리 `unreadOnly`(기본 `false`).
```json
{"items":[{"id":31,"alertType":"ANOMALY_DETECTED","alertDate":"2019-09-22","message":"Seafood Restaurant 176,330원이 평소보다 큰 지출입니다.","transactionId":797,"payload":{"amount":176330,"anomalyScore":"5.746"},"transactionDeleted":false,"isRead":false,"createdAt":"2026-11-24T15:31:05+09:00"}],"nextCursor":null,"hasNext":false}
```
- `payload`는 `alertType`마다 모양이 다르다: `ANOMALY_DETECTED` → `{amount, anomalyScore}`, `DAILY_BUDGET_EXCEEDED` → `{spent, budget, over}`.
#### `PATCH /api/v1/me/alerts/{alertId}/read`
- 본문 없음. `204 No Content`. 이미 읽은 알림이어도 `204`(멱등).
## 7. 내부 Analytics API (Core → FastAPI)
### 7.1 공통
- 기본 경로 `/internal/v1`. **외부에 노출하지 않는다**(Docker 내부 네트워크만, 포트 공개 안 함).
  - Docker는 쓰지 않는다(AGENTS §9.4). 로컬 실행은 `127.0.0.1`에만 바인딩한다. 운영 배포의 네트워크 정책은 P8에서 확인한다 (2026-11-26 사용자 승인, P4 C5).
- 인증: `X-Internal-Token` 헤더(환경 변수 `ANALYTICS_INTERNAL_TOKEN`). 틀리면 `401`.
  - `ANALYTICS_INTERNAL_TOKEN`이 없거나 비어 있으면 Analytics는 기동하지 않는다. health는 인증 없이 응답한다. 401 응답(`UNAUTHORIZED`)에는 받은 토큰·설정 토큰을 넣지 않는다 (2026-11-26 사용자 승인, P4 A7).
  - 에러 응답의 `timestamp`는 응답 시각(KST)이다. 분석 계산은 요청의 `as_of_date`만 쓰고 현재 시각을 쓰지 않는다 (2026-11-26 사용자 승인, P4 A6).
- 필드 이름: **`snake_case`**. Pydantic 모델은 `extra="forbid"`로 모르는 필드를 거부한다.
- 모든 요청에 `request_id`, `as_of_date`를 넣고, 응답에 `analytics_version`과 받은 버전 값을 그대로 돌려준다(AGENTS.md §1.2). 분류·이상 판정은 `ledger_version`(+ 대상 거래 `version`), 예측은 `ledger_version`, `analysis_version`, `profile_version`을 주고받는다(SPEC §3.0 결과별 저장 조건).
- 금액 `amount_krw`는 정수, 소수 값은 10진수 문자열(§1.2와 같다).
- 에러 형식(snake_case):
  ```json
  {
    "code": "INSUFFICIENT_TRANSACTION_DATA",
    "message": "observed_days 12 < 30",
    "timestamp": "2026-11-24T15:31:00+09:00",
    "trace_id": "c0a8012e-7f3d-4b8e-9b1a-2f6d1e0c9a11",
    "errors": []
  }
  ```
- **FastAPI 기본 검증 에러도 이 형식으로 바꾼다.** FastAPI는 요청 모델 검증에 실패하면 기본으로 `422`와 `{"detail": [...]}`를 돌려준다. 이 `422`는 우리 계약의 `422 INSUFFICIENT_TRANSACTION_DATA`와 뜻이 다르다.
  - `RequestValidationError` 예외 처리기를 등록해 `400 INVALID_REQUEST`로 바꾸고, `detail`은 `errors: [{"field": "...", "reason": "..."}]`로 옮긴다.
  - 처리되지 않은 예외는 `500 INTERNAL_ERROR`로 바꾸고 스택 트레이스를 응답에 넣지 않는다.
  - Core는 Analytics의 `400`을 **Core 쪽 버그**(계약과 다른 요청을 보냄)로 보고 오류 로그를 남긴 뒤 클라이언트에는 `500 INTERNAL_ERROR`로 응답한다. 폴백하지 않는다.
- `4xx`는 업무 응답이므로 Core의 서킷브레이커가 실패로 세지 않는다. `5xx`·타임아웃만 실패다(SPEC §1.4).
### 7.2 `POST /internal/v1/classifications` — 고정비/변동비 분류
- Core가 보내는 거래: 분류 대상 거래(`targets`, 사용자 확정 제외) + 반복 판정에 필요한 같은 정규화 가맹점의 **대상 거래 달과 직전 2개월**(직전 2개월 1일 ~ 대상 달 말일, 같은 달의 다른 거래 포함) 분류 적격 거래(`history`, 사용자 확정 포함, `targets`와 같은 id는 넣지 않음)(SPEC §3.A, 2026-11-26 P5 D10). 요청을 나눠 보낼 때 다른 요청의 대상이 이 요청의 이력으로 들어갈 수 있다. Analytics는 targets와 history를 합친 pool에서 판정한다.
```json
{
  "request_id": "c0a8012e-7f3d-4b8e-9b1a-2f6d1e0c9a11",
  "as_of_date": "2019-10-01",
  "ledger_version": 42,
  "targets": [{"transaction_id":790,"version":0,"transacted_on":"2019-09-09","normalized_description":"spotify","category":"Music","amount_krw":14378,"is_user_overridden":false}],
  "history": [{"transaction_id":700,"transacted_on":"2019-07-09","normalized_description":"spotify","category":"Music","amount_krw":14378},{"transaction_id":745,"transacted_on":"2019-08-09","normalized_description":"spotify","category":"Music","amount_krw":14378}]
}
```
```json
{"analytics_version":"rules-v4.1","ledger_version":42,"results":[{"transaction_id":790,"version":0,"expense_type":"FIXED","classification_reason":"RECURRING_PATTERN","billing_day":9}]}
```
- `is_user_overridden = true`인 대상은 결과에 넣지 않는다(Core도 저장 조건으로 한 번 더 막는다).
### 7.3 `POST /internal/v1/forecasts` — 월 지출 예측
- 관측 일수는 Core가 계산해 보낸다(SPEC §3.B). Core는 30일 미만이면 호출하지 않는다.
  - 수집 기간 합집합과 관측 일수 계산은 Core의 책임이다. Analytics는 `observed_days`·`basis_calendar_days`를 그대로 쓰고, 수집 기간 목록 필드는 받지 않는다(SPEC §3.B의 "수집 기간 목록을 함께 보낸다"는 이 두 필드로 대신한다) (2026-11-26 사용자 승인, P4 C3).
  - 대상 월(`target_month`)은 `as_of_date`(= 프로필 `balance_as_of`)가 속한 달이고(다음 달이 아님), `basis_end` = 그 달 1일 − 1일, `basis_start` = 3개월 전 달 1일, `basis_calendar_days` = 기간 길이다(Python이 이 관계를 검증한다).
  - 요청에 넣는 거래: 지출·일반 거래·집계 포함·`FIXED`/`VARIABLE`/`UNCLASSIFIED`·기준 기간 안(이상 지출 포함). 예측은 기준 기간 전체를 모아 계산하므로 Core가 나눠 보내지 않는다. 단일 요청 한도(`app.analysis.forecast.*`, 거래 수·요청 바이트, 실측으로 정함, PLAN P5 5-6)를 넘으면 자르지 않고 `INPUT_TOO_LARGE`로 처리한다. 관측 일수 30일 이상이면 거래가 0건이어도 보낸다(정상 0원 예측).
  - 응답 금액은 0 이상 2^53 − 1(넘으면 `FORECAST_OUT_OF_RANGE`), `variable_daily_average`는 저장 컬럼 `NUMERIC(17,2)` 범위, `coverage_ratio`는 0.00~1.00, `analytics_version`은 20자 이하(스냅샷 `VARCHAR(20)`)로 Core가 확인한다(2026-11-27 P5 5-6).
  - 예측이 필요한 조회(`ForecastProvider`, 2026-11-27 P5 5-7)도 같은 요청 구성·같은 단일 요청 한도·같은 응답 검사(공통 `ForecastResponseChecks`)를 쓴다. 차이: 한도 초과는 HTTP 없이 SPEC §1.4 2·3단계 폴백(아웃박스 `FORECAST`는 `INPUT_TOO_LARGE`로 즉시 `DEAD`), 금액 범위 초과는 `422 AMOUNT_OUT_OF_RANGE`, 그 밖의 응답 계약 위반은 `500`. 같은 클라이언트(서킷 `analytics`, Retry)를 아웃박스 처리기와 함께 쓴다.
  - 이 응답은 SPEC §3.B의 응답 필드 중 `source`·`basis_months`를 담지 않는다. 두 값은 Core가 붙인다(`source`는 폴백 단계, `basis_months`는 스냅샷 컬럼). Core 외부 응답 계약(§5.1)은 바꾸지 않는다 (2026-11-26 사용자 승인, P4 C2).
```json
{
  "request_id": "c0a8012e-7f3d-4b8e-9b1a-2f6d1e0c9a11",
  "as_of_date": "2019-10-01",
  "ledger_version": 42,
  "analysis_version": 7,
  "profile_version": 3,
  "basis_start": "2019-07-01",
  "basis_end": "2019-09-30",
  "observed_days": 92,
  "basis_calendar_days": 92,
  "transactions": [{"transaction_id":790,"transacted_on":"2019-09-09","normalized_description":"spotify","description":"Spotify","amount_krw":14378,"expense_type":"FIXED","billing_day":9,"is_anomaly":false}]
}
```
```json
{
  "analytics_version": "rules-v4.1",
  "ledger_version": 42,
  "analysis_version": 7,
  "profile_version": 3,
  "as_of_date": "2019-10-01",
  "target_month": "2019-10",
  "predicted_monthly_expense": 2839248,
  "long_term_monthly_expense": 2823473,
  "fixed_monthly_total": 1969874,
  "variable_daily_average": "28044.30",
  "fixed_schedule": [{"name":"Spotify","amount":14378,"billing_day":9}],
  "anomaly_total": 431154,
  "observed_days": 92,
  "coverage_ratio": "1.00",
  "low_confidence": false
}
```
### 7.4 `POST /internal/v1/anomaly-detections` — 이상 지출 판정
- `baseline`: 대상 거래들의 카테고리에 속한 변동비 거래 중 **[가장 이른 대상일 − 12개월, 가장 늦은 대상일 − 1일]** 범위(SPEC §3.C). 각 대상의 기준 분포는 Analytics가 이 안에서 날짜로 다시 자른다.
- **targets와 baseline의 합집합** (Python `detect`): Analytics는 `targets ∪ baseline`(transaction_id 기준)을 하나의 pool로 보고 대상마다 같은 카테고리·[minus12(대상일), 대상일 − 1일]로 다시 거른다. 그래서 같은 요청의 다른 대상도 기준 분포가 되고, Core는 같은 요청의 대상을 `baseline` 배열에 다시 넣지 않는다(같은 id가 두 목록에 있으면 내용이 같아야 한다). `baseline` 배열 건수(요청 한도 5,000)와 대상별 실제 표본 수 `sample_size`(= n(t))는 다르다. Core는 같은 스냅샷에서 n(t)를 세고 응답 `sample_size`와 다르면 계약 위반으로 처리한다(2026-11-26 P5 K7). 분할 요청의 `baseline`은 그 요청 대상들의 창 합집합(떨어진 구간 사이의 행은 넣지 않음)에서 같은 요청의 대상을 뺀 것이다.
- **Core 작업량 상한** (P5 K5, `app.analysis.anomaly.max-work-per-request`): 요청 하나의 Σn(t)(대상별 기준 분포 건수 합). Analytics가 대상마다 기준 분포 전체로 정확한 분산을 계산하므로 계산 시간이 Σn(t)에 비례한다. targets·baseline 계약 한도와 별개인 Core 설정이며, n(t) ≤ 5,000인 대상은 언제나 단독 요청으로 보낼 수 있게 둔다. 값은 측정으로 정했다(PLAN P5 5-5).
- 전송량 제한: 요청당 `targets` 200건, `baseline` 5,000건 이하.
  - Analytics는 한도를 넘는 요청을 `400 INVALID_REQUEST`로 거부하고 자르거나 표본을 뽑지 않는다. 이 요청 오류는 거래의 판정 상태(`BASELINE_TOO_LARGE`, Core가 P5에서 정함)와 다르다 (2026-11-26 사용자 승인, P4 C4).
  - 넘으면 Core가 대상 거래를 날짜 순으로 나눠 여러 번 호출한다. 각 요청의 `baseline`은 그 요청 대상들에 필요한 범위만 담는다.
  - **대상 거래 하나의 기준 분포만으로 5,000건을 넘으면** 나눠도 줄지 않는다. 이때 Core는 그 거래를 Analytics에 보내지 않고 `is_anomaly = false`, `anomaly_reason = "BASELINE_TOO_LARGE"`로 저장하고 경고 로그를 남긴다(SPEC §3.C). 이것은 이벤트 실패가 아니라 그 거래의 **Core 업무 결과**다(점수 NULL, 같은 이벤트의 다른 대상은 정상 판정, 이 거래도 다른 대상의 기준 분포에는 그대로 들어간다, 경계: n(t) = 5,000은 판정, 5,001은 `BASELINE_TOO_LARGE`).
  - **기준 분포를 자르거나 표본을 뽑아 보내지 않는다.** Analytics도 받은 기준 분포를 줄이지 않는다.
  - D1 기준 변동비는 월 약 20건이라 12개월 기준 분포는 수백 건이다.
```json
{
  "request_id": "c0a8012e-7f3d-4b8e-9b1a-2f6d1e0c9a11",
  "as_of_date": "2019-10-01",
  "ledger_version": 42,
  "targets": [{"transaction_id":797,"version":1,"transacted_on":"2019-09-22","category":"Restaurants","amount_krw":176330}],
  "baseline": [{"transaction_id":341,"transacted_on":"2018-09-25","category":"Restaurants","amount_krw":65421}]
}
```
```json
{"analytics_version":"rules-v4.1","ledger_version":42,"results":[{"transaction_id":797,"version":1,"is_anomaly":true,"anomaly_reason":"Z_SCORE","anomaly_score":"5.746","sample_size":45,"sample_mean":"37559.02","sample_std":"24151.30"}]}
```
- 판정 불가면 `is_anomaly = false`, `anomaly_reason = "INSUFFICIENT_SAMPLES"` 또는 `"ZERO_VARIANCE"`, `anomaly_score = null`. (`BASELINE_TOO_LARGE`는 Core가 정하므로 Analytics 응답에는 나오지 않는다.)
- 결과의 저장 조건은 SPEC §3.0을 따른다: 대상 거래 `version`과 요청 때 `ledger_version`이 둘 다 지금 값과 같아야 저장한다.
- 예시의 점수·통계값은 D1의 실제 계산값이다(Restaurants 기준 분포 45건). `baseline`은 45건 중 1건만 적었고, `transaction_id`는 예시다.
### 7.5 `GET /internal/v1/health`
- `200 OK` `{ "status": "UP", "analytics_version": "rules-v4.1" }`. 인증 불필요(Docker healthcheck용).
## 8. 필드 이름 매핑과 계약 검증
### 8.1 시스템 간 매핑 규칙 (AGENTS.md §1.3)
| 구간 | 규칙 | 구현 |
|---|---|---|
| Vue ↔ Spring Boot | camelCase ↔ camelCase | 외부 DTO 기본 설정 (Jackson 기본) |
| Spring Boot ↔ FastAPI | Java camelCase ↔ JSON snake_case | 내부 DTO 클래스(`analytics.client.dto` 패키지)에만 `@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)` |
| Spring Boot ↔ PostgreSQL | camelCase ↔ snake_case | 일반 필드는 `@Column(name = "...")`, 연관관계는 `@JoinColumn(name = "...")`으로 **명시**한다. 전역 네이밍 전략에 맡기지 않는다 |
| FastAPI 내부 | snake_case | Pydantic 필드 그대로 |

- 전역 `spring.jackson.property-naming-strategy`는 설정하지 않는다. 외부와 내부 규칙이 달라서 전역 설정은 한쪽을 깨뜨린다.
- 외부 DTO와 내부 DTO는 **다른 클래스**로 둔다. 같은 클래스를 양쪽에 재사용하지 않는다.
- 이름이 달라지는 대표 매핑:
  | DB / 내부 API (snake_case) | 외부 API (camelCase) |
  |---|---|
  | `amount_krw` | `amount` |
  | `transacted_on` | `transactedOn` |
  | `balance_as_of` | `balanceAsOf` |
  | `as_of_date` | `asOfDate` |
  | `variable_daily_average` | `variableDailyAverage` |
  | `is_user_overridden` | `isUserOverridden` |
  | `trace_id` | `traceId` |
  - `amount_krw` → `amount`: 외부에는 원화만 나가므로 단위를 이름에 넣지 않는다. 외화 원금은 `originalAmount`, `originalCurrency`로 따로 준다.
  - Java boolean 필드 `isAnomaly`는 Lombok `@Getter`가 `isAnomaly()`를 만들어 Jackson이 `anomaly`로 직렬화할 수 있다. DTO는 record로 만들거나 `@JsonProperty("isAnomaly")`를 붙인다.
### 8.2 계약 검증
- **외부 API**: 통합 테스트에서 springdoc의 `/v3/api-docs`를 받아, 이 문서의 엔드포인트·필드 목록과 비교한다. 필드 이름이 camelCase인지 검사한다.
- **내부 API**:
  - Python: Pydantic 모델(`extra="forbid"`)로 §7 예시 JSON을 그대로 파싱하는 pytest를 둔다.
  - Java: `AnalyticsClient` 테스트에서 WireMock이 §7 예시 응답을 돌려주게 하고, 내부 DTO로 파싱되는지 확인한다. 요청 본문이 snake_case인지 검사한다.
- 이 문서의 JSON 예시를 바꾸면 위 테스트의 fixture도 함께 바꾼다.
