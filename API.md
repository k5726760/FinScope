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
  - **예외 (PX X7, 2026-12-09 X0 반영, 2026-12-11 DONE):** 관리자 API(`/api/v1/admin/**`, §9.3)는 대상 리소스 id로 `userId`를 경로에 받는다(`PUT /api/v1/admin/users/{userId}/role`). 이 값은 **행위자가 아니라 대상**이며, 행위자는 항상 인증 주체(JWT)다. 관리자 API로 다른 사용자의 금융 데이터를 조회·수정하지 않는다(SPEC §10.1).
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
    | 소득 시뮬레이션의 `requestedMonthlyIncome` | 0원 | 0원은 소득 중단, 현재 이하도 허용 (2026-12-03 WU-C, 이전 급여 시뮬레이션의 "현재 + 1원"·`INVALID_INCOME_INCREASE` 제거) |
    | 소득 시뮬레이션의 `targetSavings` | 0원 | 프로필과 같다 |
  - 시뮬레이션 잔액은 음수가 될 수 있다(`minBalance`). 계산값이 `±(2^53 − 1)`을 벗어나면 응답하지 않고 `422 AMOUNT_OUT_OF_RANGE`를 준다.
  - ID: `BIGINT IDENTITY`는 1부터 하나씩 늘어 실제로 2^53에 닿지 않는다. 그래도 서버는 응답 직렬화 시 2^53 − 1을 넘는 정수가 있으면 오류로 기록한다.
- 소수 값을 문자열로 주는 이유: JSON 숫자는 받는 쪽에서 float로 읽혀 오차가 생긴다. Vue는 화면 표시만 하고 계산하지 않는다.
### 1.3 공통 헤더
| 헤더 | 방향 | 용도 |
|---|---|---|
| `Authorization: Bearer <token>` | 요청 | 인증 (§2) |
| `Idempotency-Key` | 요청 | 업로드·수동 등록에 필수. UUID 권장, 최대 100자. 유효기간 24시간: 그 안의 같은 요청은 저장된 응답, 다른 요청은 `409 IDEMPOTENCY_KEY_REUSED`. 24시간이 지난 키는 신규 키로 처리된다 (SPEC §2.4) |
| `If-Match` | 요청 | 낙관적 락. 조회 때 받은 `ETag` 값을 큰따옴표까지 그대로 보낸다(예: `"3"`). Swagger 문서에는 고정 예시를 두지 않는다(2026-12-03, 예시 값이 입력 칸에 미리 채워져 실제 버전과 다른 값이 전송되던 문제) |
| `ETag` | 응답 | 리소스 버전. 형식 `"<version>"` (예: `"3"`) |
| `X-Request-Id` | 요청·응답 | 요청 추적 |
| `Retry-After` | 응답 | (PX, `429`·`RESOURCE_BUSY`는 X2·X3~X7 구현, 점검 `503` 두 개는 X9 구현) `429 TOO_MANY_REQUESTS`·`503 SERVICE_MAINTENANCE`·`503 SERVICE_STATUS_UNAVAILABLE`·`503 RESOURCE_BUSY`에서 다시 시도할 때까지의 초(정수). 계산 규칙은 SPEC §10.3·§10.7·§10.8. 기존 `503 ANALYSIS_IN_PROGRESS`에는 주지 않는다 |
### 1.4 CORS (Vue 프론트엔드)
- 허용 출처: 환경 변수 `APP_CORS_ALLOWED_ORIGINS` (개발 기본값 `http://localhost:5173`). `*`은 쓰지 않는다.
- 허용 메서드: `GET, POST, PUT, PATCH, DELETE, OPTIONS`
- 허용 요청 헤더: `Authorization, Content-Type, Idempotency-Key, If-Match, X-Request-Id`
- 노출 응답 헤더: `ETag, X-Request-Id, Location, Retry-After` (2026-12-18 P7-B 문서 정정: `Retry-After`는 PX에서 이미 `WebConfig.EXPOSED_HEADERS`에 추가되어 있었고 문서만 "추가 예정"으로 남아 있었다. 동작 변경 없음)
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
- **`errors[].message` 추가 (2026-12-03 P6-7d 개선 WU-A, 결정 D1 R2, 설계 `docs/design/P6-7D_IMPROVEMENTS.md` §3)**: 오류 항목은 `{field, reason, message}`다. `message`는 **사용자용 한국어 설명(선택 필드)**이며 분류된 입력 오류에는 항상 있고, 분류할 수 없는 오류(예: 헤더 오류 등 기존 형태)는 생략한다. `field`·`reason`의 기존 값과 `code`·HTTP 상태·`traceId`는 바뀌지 않는다. 화면 표시에만 쓰고 분기에 쓰지 않는다.
  ```json
  {"code":"INVALID_REQUEST","message":"입력값이 허용 범위를 벗어났습니다.","timestamp":"2026-12-03T15:31:00+09:00","traceId":"…",
   "errors":[{"field":"payAmount","reason":"must be less than or equal to 999999999999","message":"회당 지급액은 0원 이상 999,999,999,999원 이하로 입력해 주세요."}]}
  ```
- **입력 검증 실패의 최상위 `message`** (오류 유형별, 유형은 실제 검증 종류로 정하며 `reason`을 해석하지 않는다)
  | 유형 | 최상위 `message` | 예 |
  |---|---|---|
  | 실제 JSON 문법 오류·경로를 알 수 없는 본문 오류 | 요청 본문을 읽을 수 없습니다. (`errors` 없음, 기존과 같음) | `{"a":` |
  | 형식 | 입력 형식이 올바르지 않습니다. | 금액 `1.5`·`1.0`·`1e2`·`"100"`·`true`·`[]`·`{}`, 날짜 `2019-13-40`, 본문이 객체가 아님 |
  | 범위 | 입력값이 허용 범위를 벗어났습니다. | 금액 최솟값 미만·최댓값 초과·Long 범위 밖 정수, 길이·바이트 한도, 미래 날짜, `limit` 1~100 밖 |
  | 필수 | 필수 입력값이 누락되었습니다. 다시 입력해 주세요. | 필수 필드 생략·null·빈 문자열·공백만 |
  | 지원하지 않는 필드 | 지원하지 않는 입력 항목입니다. | 시뮬레이션·거래 수정의 알 수 없는 필드, 회원가입·로그인·프로필·수동 거래 등록·분류 확정 본문의 알 수 없는 필드(아래 F7) |
  | 지원하지 않는 값 | 지원하지 않는 입력값입니다. | `payCycle: "YEARLY"`, 목록 밖 카테고리, 주기에 맞지 않는 필드 값 (2026-12-09 X0: 예시를 `WEEKLY`에서 바꿨다. 2026-12-14 X11 구현으로 `WEEKLY`·`DAILY`·`NONE`이 지원 값이 되었고, 그 밖의 값은 같은 유형으로 거부한다) |
  | 서로 다른 유형이 함께 | 입력값을 확인해 주세요. | |
  | 분류할 수 없음 | 입력값이 올바르지 않습니다. (기존 일반 문구) | |
  - 이미 승인된 고유 문구는 유지한다: 업로드 입력 오류(§4.1 표, 이 경우 `errors[].message`는 같은 고유 문구), `Idempotency-Key`·`If-Match` 헤더 오류(최상위 기존 문구, `errors[].message` 없음), 인증·업무 오류(`INVALID_CREDENTIALS` 등, `errors` 없음).
  - 금액 형식·범위 오류가 본문 역직렬화 단계에서 나면(프로필·거래 등록) 그 1건만 보고한다(기존처럼 첫 오류에서 멈춤). 이때 `reason`은 기존 JSON 파서와 같은 `must be an integer between {최솟값} and 999999999999`다. 이전에는 `errors` 없이 "요청 본문을 읽을 수 없습니다."였다(추가 변경, 허용·거부 집합은 같음).
  - 회원가입 비밀번호 오류는 실제 허용 조건(8~20자, 영문·숫자·특수문자, §2.4)을 안내하고 내부 바이트 한도 같은 구현 정보는 안내하지 않는다. 로그인은 필수 누락만 안내하며 비밀번호 허용 조건을 안내하지 않는다.
- **알 수 없는 필드 거부 확대 (2026-12-04 P6-7d 개선 F7, 사용자 승인 선택지 C, 설계 §17.16)**: `POST /api/v1/auth/signup`·`POST /api/v1/auth/login`·`PUT /api/v1/me/financial-profile`·`POST /api/v1/me/transactions`·`PATCH /api/v1/me/transactions/{id}/expense-type` 본문에 정의되지 않은 필드가 있으면 값이 `null`이어도 `400 INVALID_REQUEST`, 최상위 `message` "지원하지 않는 입력 항목입니다.", `errors[] = {field: 보낸 필드 이름, reason: "unknown or not allowed field", message: "이 요청에서 지원하지 않는 입력 항목입니다."}`. 이전에는 무시하고 처리했다(계약 변경). 응답 전용·읽기 전용 필드(`monthlyIncome`, `source` 등)와 오타(`emial`)도 같다. 거부된 요청은 아무것도 저장하지 않고 멱등성 키도 남기지 않는다.
  - 본문 역직렬화 단계 오류라서 **오류는 1건만** 보고한다(승인된 한계). 알려진 필드의 형식 오류(금액·날짜)와 알 수 없는 필드가 함께 있으면 JSON 순서와 관계없이 알려진 필드의 형식 오류가 먼저 보고될 수 있다(Jackson record 처리 순서). 필수 누락·범위 같은 Bean Validation 오류는 역직렬화가 끝난 뒤에 검사하므로, 알 수 없는 필드가 있으면 알 수 없는 필드 오류만 나온다.
  - 전역 Jackson 설정은 바꾸지 않았다. 위 5개 본문 타입에만 엄격한 매퍼를 등록한다. 다른 본문(소득·런웨이 시뮬레이션, 거래 PATCH)은 기존 JsonNode 검사를 그대로 쓴다.
- **사용자 문구 개선 (2026-12-04 P6-7d 개선 F1·F4·F6·F10~F13, 사용자 승인)**: 상태·`code`·`field`·`reason`은 그대로이고 `message`만 바뀌었다.
  | 상황 | `code` | 새 `message` |
  |---|---|---|
  | 모든 미인증(토큰 없음·만료·위조·탈퇴 사용자) | 401 `UNAUTHORIZED` | 로그인이 필요합니다. (`INVALID_CREDENTIALS`는 그대로) |
  | 본인 재무 프로필 없음(`GET /api/v1/me/financial-profile`) | 404 `RESOURCE_NOT_FOUND` | 등록된 재무 프로필이 없습니다. (그 밖의 404는 공통 "요청한 정보를 찾을 수 없습니다.") |
  | 같은 `Idempotency-Key`·다른 요청(수동 등록·CSV 업로드 공통) | 409 `IDEMPOTENCY_KEY_REUSED` | 이전 요청과 내용이 달라 처리할 수 없습니다. 입력 내용을 확인한 후 다시 시도해 주세요. |
  | 버전(ETag) 불일치·동시 최초 생성·낙관적 락 충돌(수정) | 409 `CONCURRENT_MODIFICATION` | 최신 데이터와 일치하지 않아 수정할 수 없습니다. 최신 정보를 다시 조회한 후 시도해 주세요. |
  | 거래 삭제의 `If-Match` 불일치 | 409 `CONCURRENT_MODIFICATION` | 최신 데이터와 일치하지 않아 삭제할 수 없습니다. 최신 정보를 다시 조회한 후 시도해 주세요. |
  | CSV 거래 수정·삭제 | 409 `TRANSACTION_NOT_EDITABLE` | 파일로 가져온 거래는 수정하거나 삭제할 수 없습니다. 지출 유형은 변경할 수 있습니다. |
  | `payCycle` 지원하지 않는 값(프로필·런웨이 시뮬레이션) | 400 `INVALID_REQUEST` | `errors[].message` (2026-12-14 X11, 2026-12-28 P7-11C2에서 "급여 주기" → "지급 주기") 지급 주기는 매월 지급, 2주마다 지급, 매주 지급, 근무일마다 지급, 정기 소득 없음 중 하나를 선택해 주세요. (이전: 매월 지급 또는 2주마다 지급 중 하나. `code`·`field`·`reason`은 그대로이며 reason `must be MONTHLY or BIWEEKLY`는 실제 허용 값을 나열하지 않는 호환용 값이다. 화면 선택지·안내에 쓰지 않는다. P8 계약 정리 후보, §9.5) |
  | 급여 주기 조합 | 400 `INVALID_REQUEST` | `errors[].message` 예: 지급 주기가 매월 지급이면 지급일을 입력해 주세요. / 2주마다 지급받는 경우 지급일을 비워 주세요. (2026-12-08 F14, 2026-12-28 P7-11C2 문구 변경: 급여 주기·급여일·회당 급여 금액 → 지급 주기·지급일·회당 지급액, 거래 설명 → 거래 내용, 요청값·enum은 `MONTHLY`·`BIWEEKLY` 그대로) |
  | 금액·날짜 형식 | 400 `INVALID_REQUEST` | `errors[].message` 끝의 예시를 괄호로: "… 숫자만 입력해 주세요. (예: 3200000)", "… YYYY-MM-DD 형식의 날짜로 입력해 주세요. (예: 2026-12-03)" |
  | 소득 시뮬레이션 금액 필드 표시명 | 400 `INVALID_REQUEST` | "변경 후 월 소득" → "변경할 월 소득" |
- **공통 오류 문구 3건 (2026-12-28 P7-11C1, 사용자 승인)**: `RESOURCE_NOT_FOUND` "요청한 정보를 찾을 수 없습니다.", `PROFILE_REQUIRED` "재무정보를 먼저 등록해 주세요.", `INTERNAL_ERROR` "서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요." 상태·`code`·응답 형식은 그대로이고 기능별 상세 문구는 바꾸지 않았다. 아래 X13 기록의 공통 문구는 당시 값이다.
- **오류 문구 개선 7건 (2026-12-15 X13, 사용자 승인)**: 상태·`code`·`field`·`reason`·응답 형식·판정 순서(401 → 503 → 403 → 404)는 그대로이고 `message`만 바뀌었다. 공통 문구(`RESOURCE_NOT_FOUND` "리소스를 찾을 수 없습니다.", `FORBIDDEN` "이 기능을 사용할 권한이 없습니다.", `INVALID_REQUEST` "입력값이 올바르지 않습니다.", 경로 없음 404)는 바꾸지 않았다.
  | 상황 | `code` | 새 `message` (이전) |
  |---|---|---|
  | 마지막 관리자 회수(`PUT /api/v1/admin/users/{userId}/role`) | 409 `LAST_ADMIN_REQUIRED` | 관리자는 최소 1명 필요합니다. 다른 사용자에게 관리자 권한을 부여한 후 다시 시도해 주세요. (마지막 관리자의 권한은 회수할 수 없습니다. 다른 관리자를 먼저 지정해 주세요.) |
  | 공개·관리자 공지 상세 조회(`GET /api/v1/notices/{id}`·`GET /api/v1/admin/notices/{id}`): 없음·초안·게시 해제·삭제·공개 기간 밖 | 404 `RESOURCE_NOT_FOUND` | 공지사항을 찾을 수 없습니다. (공통 문구). 공지 변경 API의 404는 공통 문구 그대로 |
  | 관리자 API(`/api/v1/admin/**`)를 관리자가 아닌 사용자가 호출(보안 규칙), 잠금 후 재확인에서 권한이 회수됨(역할 변경·공지·점검 안내·점검 모드) | 403 `FORBIDDEN` | 관리자 권한이 필요한 기능입니다. (공통 문구). 그 밖의 403·`EMAIL_NOT_VERIFIED`·401은 그대로 |
  | 프로필·런웨이 가정의 `payCycle` `IRREGULAR` + `payday` | 400 `INVALID_REQUEST` | `errors[].message` 비정기 소득이면 지급일을 입력하지 말아 주세요. (급여 주기가 비정기 소득이면 급여일을 비워 주세요.) field `payday`·reason `must be null when payCycle is IRREGULAR` 그대로. 다른 주기·필드 문구는 그대로 |
  | 예측·런웨이·시뮬레이션 관측 일수 30일 미만 | 422 `INSUFFICIENT_TRANSACTION_DATA` | 분석을 하려면 최소 30일의 거래 데이터가 필요합니다. (분석에 필요한 거래 데이터가 부족합니다.) |
  | 거래 조회·수정·삭제·분류 확정(`/api/v1/me/transactions/{id}`·`/expense-type`): 없음·다른 사용자·삭제됨 | 404 `RESOURCE_NOT_FOUND` | 거래 내역을 찾을 수 없습니다. (공통 문구). 삭제된 거래의 재삭제는 `204` 그대로 |
  | 업로드 상세 조회(`GET /api/v1/me/imports/{importId}`): 없음·다른 사용자 | 404 `RESOURCE_NOT_FOUND` | 업로드 내역을 찾을 수 없습니다. (공통 문구) |
- **P7-10 문구 (2026-12-26, 사용자 승인)**: 상태·`code`·`field`·`reason`·판정 순서는 그대로다. 역할 변경 API의 대상 사용자 없음 404는 회원 확인 API와 같은 "회원을 찾을 수 없습니다. 회원 번호를 확인해 주세요."이고, 공지 기간의 `errors[].message`는 "노출" 대신 "공개 시작 시각"·"공개 종료 시각"을 쓴다.
### 1.6 커서 페이지네이션
목록 API는 모두 같은 방식이다.

**요청 쿼리**
| 이름 | 기본값 | 설명 |
|---|---|---|
| `limit` | 50(예외: 업로드 이력 §4.3·이상 지출 목록 §5.7·관리자 점검 안내 목록 §9는 20) | 1~100. 범위 밖이면 `400 INVALID_REQUEST` |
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
  - **(2026-12-29 P8-F 정정, 코드 대조)** 거래 목록의 실제 조건은 위 행 비교가 아니라 `transacted_on < :d OR (transacted_on = :d AND id < :id)`다(`TransactionQueryService`, JPQL). 결과는 같지만 PostgreSQL이 커서 위치를 인덱스 시작점으로 쓰지 못해 앞 행을 읽고 버린다. 거래 10만 건 회원의 95% 지점에서 SQL만 11.0ms였고, 행 비교로 바꾸면 0.03ms였다(P8-B 실험, 제품 미적용). 첫 페이지와 앞쪽 페이지에는 차이가 거의 없다(`docs/performance/P8_SQL.md`).
- 커서에는 필터가 들어가지 않는다. 다음 페이지를 요청할 때도 **같은 필터를 다시 보낸다**. 필터를 바꾸면 커서 없이 첫 페이지부터 조회한다.
- 커서를 해석할 수 없으면 `400 INVALID_REQUEST`(`errors[].field = "cursor"`). 커서를 조작해도 쿼리에 `user_id` 조건이 있어 다른 사용자의 데이터는 보이지 않으므로 서명하지 않는다.
- offset을 쓰지 않는 이유: 조회 중에 새 거래가 적재되면 offset 방식은 같은 행을 두 번 보여주거나 건너뛴다. 뒤 페이지로 갈수록 느려지기도 한다. (2026-12-29 P8-F: 위와 같은 지점에서 offset 방식은 91.4ms였다. 현재 커서도 깊은 페이지에서 느려지지만 offset보다는 빠르다.)
- **커서 방식이 보장하는 것과 못 하는 것**
  - 보장: 조회 중에 다른 행이 추가돼도 **이미 본 행이 다시 나오지 않는다**. 각 페이지는 정렬 키로 이어지기 때문이다.
  - 못 함: 조회 도중 수동 거래의 **거래일이 바뀌면**(§4.4 수정) 그 행은 한 번 더 보이거나 빠질 수 있고, 아직 보지 않은 위치에 새 행이 끼어들면 그 행은 뒤 페이지에 나온다. 삭제된 행은 다음 페이지부터 빠진다.
  - 전체를 정확히 다시 보려면 커서 없이 처음부터 조회한다. Vue는 수정·삭제 후 목록을 처음부터 다시 불러온다.
## 2. 인증
### 2.1 방식
- **JWT Access 토큰만** 쓴다. 서명 `HS256`, 비밀키는 환경 변수 `APP_JWT_SECRET`(32바이트 이상).
- 유효 기간 **60분**. 클레임: `sub`(사용자 ID), `iat`, `exp`. 이메일 등 개인정보는 넣지 않는다.
  - **(PX X1, 2026-12-09 X0 반영, 2026-12-10 구현)** 클레임 `ver`(정수, 발급 시점의 `users.token_version`)를 추가한다. 역할·이메일·인증 상태는 토큰에 넣지 않는다.
- 서버는 토큰을 저장하지 않는다(stateless).
  - **(PX X1, 2026-12-10 구현)** 토큰은 계속 저장하지 않지만, 서버는 인증할 때마다 `users` 행을 1회 읽어 사용자 존재·`ver` 일치·역할·이메일 인증 상태를 확인한다. `ver`가 없거나 다르면 `401`. 인증 조회 중 DB 오류는 `500`이며 클라이언트는 이때 토큰을 버리지 않는다(SPEC §10.1).
- 비밀번호는 BCrypt(cost 10)로 저장한다.
### 2.2 Vue에서의 토큰 보관
- 토큰은 **메모리(Pinia store)에 두고 `sessionStorage`에 복사**한다. 새로고침해도 유지되고, 탭을 닫으면 지워진다.
- 모든 API 요청에 `Authorization: Bearer <token>`을 붙인다(axios interceptor).
- `401` 응답을 받으면 토큰을 지우고 로그인 화면으로 보낸다. 만료 직전 자동 갱신은 없다.
- XSS로 토큰이 탈취될 수 있으므로: 사용자 데이터(거래 설명 등)를 `v-html`로 출력하지 않는다. 배포 시 `Content-Security-Policy` 헤더를 둔다.
### 2.3 Access 토큰만 쓸 때의 한계 (README에 명시)
- 로그아웃은 클라이언트가 토큰을 버리는 것이다. 이미 발급된 토큰은 만료(최대 60분)까지 서버가 막을 수 없다.
  - **(PX X1 이후, 구현)** 개별 토큰 하나만 서버에서 막는 기능은 여전히 없다. 대신 모든 기기 로그아웃·비밀번호 변경·재설정·역할 변경 때 `token_version`이 올라 그 사용자의 기존 토큰이 **모두** 다음 요청부터 401이 된다. 이미 인증을 통과해 처리 중인 요청은 끝까지 처리된다(SPEC §10.1).
- 60분이 지나면 작업 중이라도 다시 로그인해야 한다.
- 확장할 때는 Refresh 토큰(재발급 시 교체)과 `refresh_tokens` 테이블을 추가한다.
### 2.4 엔드포인트
#### `POST /api/v1/auth/signup` — 회원가입 (인증 불필요)
```json
{"email":"demo@example.com","password":"Passw0rd!demo"}
```
- 검증: `email` 형식·최대 100자. `password`는 **8자 이상 20자 이하**, **영문 대소문자·숫자·특수문자(공백을 뺀 출력 가능한 ASCII, `!`(0x21)~`~`(0x7E))만**(2026-12-03 P6-7d 개선 WU-A 보완, 사용자 승인 계약 변경).
  - 문자 조합은 강제하지 않는다: 영문만·숫자만·특수문자만도 길이와 허용 문자를 지키면 통과한다. 대문자·소문자 혼합, 영문+숫자, 특수문자 포함을 요구하지 않는다.
  - 영문 대소문자를 구분한다(`Password123` ≠ `password123`). 서버는 값을 바꾸지 않는다(trim·대소문자 변환·정규화 없음). BCrypt `encode`·`matches` 그대로.
  - 한글·이모지·공백·탭·줄바꿈·제어 문자·그 밖의 유니코드는 허용하지 않는다.
  - 내부 안전장치: **UTF-8 72바이트 이하** 검사(`@Utf8MaxBytes(72)`)를 유지한다. BCrypt는 72바이트를 넘는 부분을 조용히 버리기 때문이다. 새 정책(ASCII 20자 이하)에서는 사실상 걸리지 않으며, 사용자 안내 문구에 바이트 정보를 쓰지 않는다.
  - 이전 정책: 8자 이상·글자 수 상한 없음·72바이트 이하·문자 제한 없음. 이전 정책으로 가입한 사용자(한글·20자 초과·공백 포함 비밀번호)의 로그인은 그대로 된다(로그인 검증은 필수 입력만, 기존 해시 변경 없음).
  - 오류(§1.5 R2): 필수 누락 `must not be null`(REQUIRED) "비밀번호를 입력해 주세요." / 8자 미만 `must be at least 8 characters`(RANGE) "비밀번호는 8자 이상으로 입력해 주세요." / 20자 초과 `must be at most 20 characters`(RANGE, 새 reason) "비밀번호는 20자 이하로 입력해 주세요." / 허용 문자 밖(공백 포함) `must contain only ASCII letters, digits and symbols without spaces`(FORMAT, 새 reason) "비밀번호는 영문, 숫자, 특수문자만 사용할 수 있습니다." / 내부 바이트 한도 `must be at most 72 bytes in UTF-8`(RANGE, 기존 reason) "영문, 숫자, 특수문자를 사용하여 8~20자로 입력해 주세요."
  ```json
  {"code":"INVALID_REQUEST","message":"입력값이 허용 범위를 벗어났습니다.","timestamp":"…","traceId":"…",
   "errors":[{"field":"password","reason":"must be at most 20 characters","message":"비밀번호는 20자 이하로 입력해 주세요."}]}
  ```
- `201 Created`, `Location: /api/v1/me`
```json
{"userId":1,"email":"demo@example.com","createdAt":"2026-11-24T15:31:00+09:00"}
```
- 이미 있는 이메일(대소문자 무시): `409 EMAIL_ALREADY_EXISTS`
- **(PY Y0, 2026-12-16 사용자 승인 명세, 미구현 → 2026-12-16 Y1 구현 완료)** Y1부터 선택 필드 `nickname`을 받는다. 누락·`null`·앞뒤 공백 제거 후 빈 문자열이면 미등록(`NULL`), 값이 있으면 §10.2 규칙(위반 시 `400 INVALID_REQUEST`·`field = nickname`, 사용자 생성 안 함). 다른 미지원 필드는 계속 `400`이고 응답(3필드)·`409`·점검 차단은 그대로다.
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
- **(PX X1, 2026-12-10 구현)** 응답에 `role`(`"ROLE_USER"`·`"ROLE_ADMIN"`)과 `emailVerified`(boolean)를 추가한다(추가형). 계정 관련 PX API는 §9.2.
- **(PY Y0, 2026-12-16 사용자 승인 명세, 미구현 → 2026-12-16 Y1·Y2 구현 완료)** 응답 본문에 `nickname`(문자열\|`null`)·`hasProfileImage`(boolean)·`profileImageUpdatedAt`(KST 초 단위\|`null`)을, 헤더에 `ETag: "<profileVersion>"`을 추가한다(추가형, 기존 필드 불변, §10).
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
- **(PX X11 DONE 2026-12-14 로컬 커밋 / X12 DONE 2026-12-14 로컬 커밋)** `payCycle`이 `WEEKLY`·`DAILY`·`NONE`을 받고, `workDays`를 요청·응답에 추가했다(응답은 값이 없어도 `null`로 항상 포함, 월→일 순서). (X12, 2026-12-14) `payCycle`이 `IRREGULAR`을 받고 `expectedMonthlyIncome`(정수 또는 null, `IRREGULAR`만)을 요청·응답에 추가했다(응답은 값이 없어도 `null`로 항상 포함). `IRREGULAR`의 `monthlyIncome`은 확정 소득 0이다. 필드 조합·환산식은 SPEC §10.9, 상세는 §9.5.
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
- 프로필이 없을 때: `If-Match` 없이 보내면 생성, `201 Created`. 프로필이 없는데 `If-Match`를 보내면 `409 CONCURRENT_MODIFICATION`이므로 최초 생성 때는 비워 둔다.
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
- **필수 머리글 (2026-12-23 P7-5 문서 정정, 동작 변경 없음)**: 첫 줄의 항목 이름·순서·개수가 아래와 정확히 같아야 한다(각 항목의 앞뒤 공백은 무시, 대소문자 구분). 순서를 바꾸거나 항목을 더하거나 빼면 접수 단계에서 `400 INVALID_FILE_FORMAT`이고 업로드 이력이 만들어지지 않는다. 화면 표시 이름은 P7 화면에서만 쓰며, 요청·응답의 `sourceType` 값은 그대로다.

  | `sourceType` (서버 값) | 화면 표시 이름 | 머리글 (이 순서) |
  |---|---|---|
  | `DOMESTIC_CARD` | 국내 카드 거래 내역 | `이용일자,카드명,가맹점명,이용금액,업종,취소여부` |
  | `KAGGLE_SAMPLE` | 달러 거래 내역 | `Date,Description,Amount,Transaction Type,Category,Account Name` |
- **오류 `message` (2026-11-25 개선, 사용자 승인).** 상태·`code`·`field`·`reason`은 개선 전과 같고 `message`만 분기별로 다르다. 검사 순서도 그대로다(`sourceType` → `exchangeRate` → `file` 누락 → 크기 → 확장자·빈 파일 → 파일 이름 길이 → 인코딩·헤더·CSV 구조). `Idempotency-Key`는 컨트롤러에서 가장 먼저 검사한다.

  | 상황 | HTTP · `code` | `errors[].field` / `reason` (변경 없음) | `message` |
  |---|---|---|---|
  | `Idempotency-Key` 없음·공백 | 400 `INVALID_REQUEST` | `Idempotency-Key` / `required header is missing` | 요청 식별 정보가 누락되었습니다. 다시 시도해 주세요. |
  | `Idempotency-Key` 100자 초과 | 400 `INVALID_REQUEST` | `Idempotency-Key` / `must be at most 100 characters` | 요청 식별 정보가 올바르지 않습니다. 다시 시도해 주세요. |
  | `sourceType` 없음·지원 안 함 | 400 `INVALID_REQUEST` | `sourceType` / `must be KAGGLE_SAMPLE or DOMESTIC_CARD` | 데이터 유형은 국내 카드 거래 내역 또는 달러 거래 내역 중 하나를 선택해 주세요. (2026-12-04 F8, 2026-12-28 P7-11C2 문구 변경) |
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
  | 빈 줄만 있어 헤더가 없음 | 400 `INVALID_FILE_FORMAT` | — | CSV 파일에 내용이 없습니다. 첫 줄에 항목 이름이 있는 파일을 선택해 주세요. (2026-12-28 P7-11C2 문구 변경) |
  | CSV 구조 오류(닫히지 않은 따옴표 등 파서 오류) | 400 `INVALID_FILE_FORMAT` | — | CSV 파일의 구조가 올바르지 않습니다. |
  | 같은 키·다른 요청 | 409 `IDEMPOTENCY_KEY_REUSED` | — | 이전 요청과 내용이 달라 처리할 수 없습니다. 입력 내용을 확인한 후 다시 시도해 주세요. (2026-12-04 F11, 수동 등록과 같은 공통 문구) |
  | 같은 사용자의 업로드가 `PENDING`/`PROCESSING` | 409 `IMPORT_IN_PROGRESS` | — | 현재 다른 CSV 파일을 처리하고 있습니다. 완료 후 다시 시도해 주세요. |

  - 헤더 불일치 문구는 "유형을 잘못 골랐다"와 "지원하지 않는 형식의 파일"을 구분하지 않는다. 서버가 실제로 아는 것은 헤더가 다르다는 사실뿐이기 때문이다.
  - P2 수동 등록(`POST /api/v1/me/transactions`)의 `Idempotency-Key` 누락 문구는 기존 "입력값이 올바르지 않습니다." 그대로다. 키 재사용 문구는 2026-12-04 P6-7d 개선 F11로 업로드와 같은 공통 문구가 되었다(이전: 수동 등록 "같은 Idempotency-Key로 다른 요청을 보냈습니다.", 업로드 "이전 요청과 다른 내용입니다. 새로운 요청으로 다시 시도해 주세요.").
  - Swagger `exchangeRate` 입력 칸에는 고정 예시를 채우지 않는다(2026-12-04 F9). 예시 값(1345)은 설명에만 있다. 거래 목록 `category`도 같다(예: Groceries).
  - Swagger UI는 필수 헤더가 비어 있으면 요청을 보내지 않는다. 헤더 누락은 `curl.exe`로 직접 확인한다(`docs/manual-test/p3/README.md` §4).
### 4.2 `GET /api/v1/me/imports/{importId}` — 처리 상태
- Vue는 `status`가 `PENDING`/`PROCESSING`인 동안 **2초 간격으로 폴링**한다(최대 5분). 5분은 **화면의 자동 확인 상한**이며 서버의 처리 제한이나 처리 실패를 뜻하지 않는다. 실패는 `status = FAILED`뿐이고, 상한이 지나면 자동 확인만 멈추며 사용자가 직접 다시 확인한다.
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
- 커서 페이지네이션(§1.6, `limit` 기본 20), 정렬 `(createdAt, id)` 내림차순. `items`는 §4.2에서 `failedRows`, `warnings`를 뺀 요약이다. 따라서 `warningCount`는 포함된다.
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
| `REFUND_UNMATCHED` / `AMOUNT_MISMATCH` | 같은 가맹점 원거래는 있지만 금액이 다름(부분 환불은 지원 안 함) | 원거래와 환불 금액이 일치하지 않아 연결하지 못했습니다. 부분 환불은 지원하지 않습니다. |
| `REFUND_UNMATCHED` / `ORIGINAL_NOT_FOUND` | 원거래를 찾지 못함(나중에 처리한 CSV에 매칭 조건을 모두 충족하는 원거래가 있으면 연결되고 경고가 사라짐) | 환불에 해당하는 원거래를 찾지 못했습니다. 원거래가 포함된 파일을 올리면 매칭 조건에 따라 자동으로 연결될 수 있습니다. |
| `REFUND_UNMATCHED` / `ALREADY_REFUNDED` | 같은 금액 원거래가 모두 이미 다른 취소와 연결됨 | 해당 원거래가 이미 다른 환불 거래와 연결되어 있습니다. |

- **환불 연결 안내(P7, 2026-12-28 사용자 승인, P6-7d D10):** `REFUND_UNMATCHED` 경고가 있으면 화면은 매칭 조건을 도움말로 함께 보여 준다. 조건 없이 자동 연결을 보장하는 문구는 쓰지 않는다. 매칭 규칙은 SPEC §2.2가 기준이며, 이 변경은 권장 문구만 바꾼다(응답 필드·코드·상태 코드·매칭 규칙은 그대로).

- `failedRows[].row`, `warnings[].row`는 헤더를 뺀 CSV 레코드 순번(1부터)이다. 화면에는 "n번째" 데이터 행으로 보여 준다. 빈 줄은 세지 않고 따옴표 안의 줄바꿈은 한 레코드로 세므로 **파일의 줄 번호와 다를 수 있으며, 줄 번호로 바꿔 표시하지 않는다**(SPEC §2.5 ⑤).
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
{"items":[{"code":"Groceries","displayName":"장보기","fixedByRule":false,"recurrenceExcluded":true},{"code":"Utilities","displayName":"공과금","fixedByRule":true,"recurrenceExcluded":false}]}
```
- `fixedByRule`: SPEC §3.A 카테고리 규칙으로 `FIXED`가 되는지. `recurrenceExcluded`: 반복 판정 제외 목록인지.
- `displayName` (2026-12-03 P6-7d 개선 WU-D, 결정 D5): 화면 표시용 한국어 이름. **표시 전용**이다 — 요청·CSV·저장·분석 값은 계속 `code`이고, `displayName`을 요청 값으로 보내면 기존처럼 `400`. 22개: Restaurants 외식, Fast Food 패스트푸드, Coffee Shops 카페, Alcohol & Bars 주류·주점, Food & Dining 기타 식비, Groceries 장보기, Gas & Fuel 주유·연료비, Shopping 쇼핑, Electronics & Software 전자제품·소프트웨어, Entertainment 공연·여가, Movies & DVDs 영화·영상, Music 음악, Television TV·OTT, Haircut 미용, Home Improvement 인테리어·집수리, Mortgage & Rent 주거비, Utilities 공과금, Internet 인터넷, Mobile Phone 휴대폰 요금, Auto Insurance 자동차 보험, Credit Card Payment 카드 대금, Paycheck 급여. 코드·순서·규칙·`Credit Card Payment` 제외·`Paycheck` 정책은 바뀌지 않는다.
### 4.6 제공하지 않는 것
- CSV 거래의 수정·삭제, 삭제된 수동 거래 되살리기, 업로드 취소.
- (2026-12-16 PY Y0, 사용자 승인 C2) 이전 문구의 "회원 탈퇴"는 지원 대상으로 바뀌었다. Y3 구현 전까지는 실제로 제공되지 않는다. 계약은 §10.4.
- 데모 데이터를 다시 올리고 싶으면 새 계정으로 업로드한다.
## 5. 분석 결과
### 5.0 공통 규칙 (예측이 필요한 조회, 2026-12-01 P6-0 사용자 승인)
- 대상: §5.1 예측, §5.2 런웨이, §5.3 런웨이 시뮬레이션, §5.4 소득 시뮬레이션, §5.8 일일 예산(2026-12-18 P7-B). 모두 내부 `ForecastProvider`의 결과를 쓰며 분석을 다시 구현하지 않는다(SPEC §1.4).
- 기준일은 프로필의 `balanceAsOf`다(SPEC §3.0). 프로필이 없으면 `422 PROFILE_REQUIRED`.
- **조회는 쓰기를 하지 않는다.** 프로필·원장·분석 버전·아웃박스 이벤트·스냅샷·알림이 바뀌지 않는다. 시뮬레이션 가정값도 저장하지 않는다.
- **`200`의 뜻**: 계산 결과가 있다는 뜻이다. 분석 결과가 완전히 정상이라는 보장은 아니다. 품질은 `source`·`degraded`·`lowConfidence`·`analysisIntegrity`·`forecastRefreshFailed` 등으로 따로 표시한다(아래 품질 객체).
- **오류** (SPEC §1.4 "공개 오류 매핑", SPEC §6)
  | 상태 | 코드 | 상황 |
  |---|---|---|
  | `422` | `PROFILE_REQUIRED` | 프로필 없음 |
  | `422` | `INSUFFICIENT_TRANSACTION_DATA` | 관측 일수 30일 미만 |
  | `422` | `AMOUNT_OUT_OF_RANGE` | 예측·계산 결과가 안전 정수 범위 밖(SPEC §2.3) |
  | `503` | `ANALYSIS_IN_PROGRESS` | 같은 사용자의 분류·이상 판정이 아직 끝나지 않음(`PENDING`·`PROCESSING`). 장애가 아니다. `message`: "거래 내역을 분석하고 있습니다."(2026-12-18 P7-B 사용자 확정. 이전 "거래 분석이 아직 완료되지 않았습니다. 잠시 후 다시 조회해 주세요."(2026-12-03). 코드·상태·`Retry-After` 없음·판정 그대로. 자동 표시 안내는 서버가 아니라 P7 화면이 준다) |
  | `409` | `DATA_CHANGED` | 계산 중 데이터가 바뀌어 일관된 결과를 만들지 못함 |
  | `503` | `ANALYTICS_UNAVAILABLE` | 폴백까지 모두 실패. **현재 구조에서는 도달하지 않는 방어적 경로**이며 구현·검증된 경로로 보지 않는다 |
  | `500` | `INTERNAL_ERROR` | Analytics 계약 위반·설정 오류 등(SPEC §1.4) |
  - `Retry-After` 헤더는 보내지 않는다.
  - **재조회 지침 (P7)**: 무한 반복하지 않는다. `503 ANALYSIS_IN_PROGRESS`는 "분석이 아직 완료되지 않음"을 표시하고 지연을 늘리며(예: 5초 → 10초 → 30초) 정해진 횟수(예: 3회)까지만 자동 재조회한 뒤 수동 새로고침을 안내한다. `409 DATA_CHANGED`는 즉시 1회 자동 재조회하고, 다시 `409`이면 수동 새로고침을 안내한다. 구체적인 횟수·간격은 P7에서 정한다. (2026-12-18 P7-B: 분석 대기 화면 상태·문구·임시 값(3초 간격·10초 뒤 버튼·최대 60초)은 HANDOFF §9.37 "P7 분석 대기 UX 인계"가 기준이며, 값은 P7 구현 전에 확정한다. 위 예시 값은 그 확정으로 대체된다.)
  - **relay가 꺼진 환경**: relay(`app.outbox.relay`)는 base·local·test에서 기본으로 꺼져 있다. 이때는 `PENDING` 분류·이상 판정 이벤트가 처리되지 않아 `503 ANALYSIS_IN_PROGRESS`가 계속될 수 있다. 개발·수동 검증에서 이 응답이 계속되면 relay 설정과 아웃박스 상태를 먼저 확인한다.
- **정합성 기준 시점**: 예측 결과는 `ForecastProvider`의 마지막 정합성 확인 시점(T1)의 데이터와 일관된다. 응답 시점까지의 최신성은 보장하지 않는다. 런웨이 계열은 T1 뒤 프로필 버전·기준일이 바뀌었으면 `409 DATA_CHANGED`로 응답하고, 원장·분류·이상 판정만 바뀐 것은 오류로 보지 않는다(SPEC §1.4 "공개 조회 정합성"). 상위 서비스의 추가 재호출은 없으며 조회 1건당 Analytics HTTP는 최대 4회다(최악 약 18초는 설정값으로 계산한 추정치이며 실측·상한이 아니다).
- **값 규칙** (§1.2): 필드는 생략하지 않는다. `null`은 "계산할 수 없거나 해당 없음", `0`은 "계산 결과가 실제로 0"이다. 금액은 정수, 일평균·비율·개월 수는 10진수 문자열이다. 내부 데이터 버전 값, 버전 일치 여부, 분석 엔진 버전(`analyticsVersion`), 기준 개월 수는 공개하지 않는다.

**공통 예측 품질 객체 (`forecast`)** — §5.2·§5.3·§5.4 응답에 같은 모양으로 넣는다. §5.1 응답은 같은 필드를 최상위에 가진다.

| 필드 | 타입 | 뜻 | `null` |
|---|---|---|---|
| `source` | enum | `ANALYTICS` \| `SNAPSHOT` \| `SIMPLE_AVERAGE` (SPEC §1.4) | 없음 |
| `fallbackReason` | enum | 폴백한 이유: `ANALYTICS_OUTAGE`(장애) \| `INPUT_LIMIT`(Core 입력 용량 제한) | `ANALYTICS`이면 null |
| `degraded` | boolean | 실시간 분석 결과가 아님(폴백) | 없음 |
| `lowConfidence` | boolean | 데이터 품질이 낮음(수집 비율·미분류 비율, 단순 평균). `degraded`와 다른 뜻 | 없음 |
| `dailyAverageScope` | enum | 일평균의 범위: `VARIABLE_ONLY`(변동비만, 고정비는 일정으로 따로) \| `TOTAL_EXPENSE`(고정비 포함 전체 지출, 단순 평균) | 없음 |
| `targetMonth` | `YYYY-MM` | **요청** 대상 월(`balanceAsOf`가 속한 달) | 없음 |
| `resultTargetMonth` | `YYYY-MM` | 결과가 실제로 예측한 대상 월 | 없음 |
| `snapshotMonth` | `YYYY-MM` | 직전 달 스냅샷을 썼을 때 그 대상 월(= `resultTargetMonth ≠ targetMonth`) | 같은 달이면 null |
| `dataAsOfDate` | 날짜 | 결과를 만든 기준일. 같은 달 스냅샷이라도 현재 `balanceAsOf`와 다를 수 있다 | 없음 |
| `generatedAt` | 일시 | 스냅샷 생성 시각 | `SNAPSHOT`이 아니면 null |
| `computedAt` | 일시 | 이번 조회에서 결과를 만든 시각(앱 Clock). `generatedAt`과 다르다 | 없음 |
| `analysisIntegrity` | enum | `OK` \| `UNRESOLVED`(해결되지 않은 분석 실패가 있음). `UNRESOLVED`여도 결과는 주지만 확정적인 정상 예측으로 표시하지 않는다 | 없음 |
| `forecastRefreshFailed` | boolean | **저장된 예측(스냅샷) 갱신**이 실패한 상태. 이번 조회의 실시간 분석 성공 여부와 별개다 | 없음 |

- 품질 객체의 `targetMonth`는 요청 기준이고, 응답 최상위의 `staleBalance`(잔액 기준일이 오늘보다 35일 넘게 지남, SPEC §3.0)와는 다른 값이다. 새 품질 상태값은 만들지 않는다.
### 5.1 `GET /api/v1/me/forecast` — 월 지출 예측
**필드** (2026-12-01 P6-0 결정 ②·③. 내부 `ForecastView`는 바꾸지 않고 공개 DTO만 정한다)

| 필드 | 기준 | 뜻 | `null` |
|---|---|---|---|
| `asOfDate` | 요청 | 요청 기준일(프로필 `balanceAsOf`) | 없음 |
| `targetMonth` | 요청 | 요청 대상 월 | 없음 |
| `resultTargetMonth`·`snapshotMonth`·`dataAsOfDate` | 결과 | §5.0 품질 객체와 같음 | §5.0 |
| `basisStart`·`basisEnd` | 결과 | 결과를 만든 기준 기간 | 없음 |
| `observedDays` | 결과 | 기준 기간의 관측 일수 | 없음 |
| `coverageRatio` | 결과 | 수집 비율(소수 2자리 문자열) | 없음 |
| `predictedMonthlyExpense` | 요청 | **요청 대상 월**의 예상 지출 | 직전 달 스냅샷이면 null |
| `resultPredictedMonthlyExpense` | 결과 | 결과 대상 월의 예상 지출(직전 달이면 참고값). 같은 달이면 `predictedMonthlyExpense`와 같다 | 없음 |
| `longTermMonthlyExpense` | 결과 | 평균 월(30.4375일) 기준 장기 예상 지출(SPEC §3.D) | 없음 |
| `fixedBreakdownAvailable` | 결과 | 고정비를 따로 구분할 수 있는지 | 없음 |
| `fixedMonthlyTotal` | 결과 | 고정비 월 합계 | `fixedBreakdownAvailable = false`이면 null |
| `fixedSchedule` | 결과 | `[{name, amount, billingDay}]`. `fixedBreakdownAvailable = true`이면 `[]`은 "고정비 없음", `false`이면 `[]`은 "구분 불가" | 생략·null 없음(항상 배열) |
| `dailyAverageScope` | 결과 | §5.0 | 없음 |
| `variableDailyAverage` | 결과 | 변동비 일평균 | `VARIABLE_ONLY`가 아니면 null |
| `totalDailyAverage` | 결과 | 고정비 포함 전체 지출 일평균 | `TOTAL_EXPENSE`가 아니면 null |
| `anomalyTotal` | 결과 | 기준 기간 이상 지출 합계(예측에서 제외) | 없음 |
| `lowConfidence`·`source`·`fallbackReason`·`degraded`·`analysisIntegrity`·`forecastRefreshFailed`·`generatedAt`·`computedAt` | 결과 | §5.0 | §5.0 |
| `staleBalance` | 프로필 | `balanceAsOf`가 오늘보다 35일 넘게 지났는지 | 없음 |

**예시 1 — `ANALYTICS`** (D1 데모 프로필의 기존 예시 값, DATASET.md §7. `fixedSchedule`은 9개 중 첫 항목만. 당시 "D1 실제 실행 재현은 G5 전이라 미검증". → 2026-12-08 평가 도구로 고정비 합계·일평균·예상 지출을 다시 확인함, DATASET §2.11~§2.13)
```json
{
  "asOfDate": "2019-10-01",
  "targetMonth": "2019-10",
  "resultTargetMonth": "2019-10",
  "snapshotMonth": null,
  "dataAsOfDate": "2019-10-01",
  "basisStart": "2019-07-01",
  "basisEnd": "2019-09-30",
  "observedDays": 92,
  "coverageRatio": "1.00",
  "predictedMonthlyExpense": 2839248,
  "resultPredictedMonthlyExpense": 2839248,
  "longTermMonthlyExpense": 2823473,
  "fixedBreakdownAvailable": true,
  "fixedMonthlyTotal": 1969874,
  "fixedSchedule": [{"name":"Mortgage Payment","amount":1479500,"billingDay":2}],
  "dailyAverageScope": "VARIABLE_ONLY",
  "variableDailyAverage": "28044.30",
  "totalDailyAverage": null,
  "anomalyTotal": 431154,
  "lowConfidence": false,
  "source": "ANALYTICS",
  "fallbackReason": null,
  "degraded": false,
  "analysisIntegrity": "OK",
  "forecastRefreshFailed": false,
  "generatedAt": null,
  "computedAt": "2026-12-01T10:00:00+09:00",
  "staleBalance": true
}
```
**예시 2 — 같은 달 `SNAPSHOT`** (Analytics 장애로 예시 1과 같은 내용의 저장된 스냅샷을 쓴 경우. 형식 설명용)
```json
{
  "asOfDate": "2019-10-01",
  "targetMonth": "2019-10",
  "resultTargetMonth": "2019-10",
  "snapshotMonth": null,
  "dataAsOfDate": "2019-10-01",
  "basisStart": "2019-07-01",
  "basisEnd": "2019-09-30",
  "observedDays": 92,
  "coverageRatio": "1.00",
  "predictedMonthlyExpense": 2839248,
  "resultPredictedMonthlyExpense": 2839248,
  "longTermMonthlyExpense": 2823473,
  "fixedBreakdownAvailable": true,
  "fixedMonthlyTotal": 1969874,
  "fixedSchedule": [{"name":"Mortgage Payment","amount":1479500,"billingDay":2}],
  "dailyAverageScope": "VARIABLE_ONLY",
  "variableDailyAverage": "28044.30",
  "totalDailyAverage": null,
  "anomalyTotal": 431154,
  "lowConfidence": false,
  "source": "SNAPSHOT",
  "fallbackReason": "ANALYTICS_OUTAGE",
  "degraded": true,
  "analysisIntegrity": "OK",
  "forecastRefreshFailed": false,
  "generatedAt": "2026-11-20T04:00:12+09:00",
  "computedAt": "2026-12-01T10:00:00+09:00",
  "staleBalance": true
}
```
- 같은 달 스냅샷이라도 같은 달 안에서 기준일만 바뀐 뒤 아직 다시 만들어지지 않았으면 `dataAsOfDate`가 `asOfDate`와 다르다.

**예시 3 — 직전 달 `SNAPSHOT`** (형식 설명용 값이며 실제 계산 결과가 아니다)
```json
{
  "asOfDate": "2019-10-01",
  "targetMonth": "2019-10",
  "resultTargetMonth": "2019-09",
  "snapshotMonth": "2019-09",
  "dataAsOfDate": "2019-09-20",
  "basisStart": "2019-06-01",
  "basisEnd": "2019-08-31",
  "observedDays": 92,
  "coverageRatio": "1.00",
  "predictedMonthlyExpense": null,
  "resultPredictedMonthlyExpense": 2809874,
  "longTermMonthlyExpense": 2822124,
  "fixedBreakdownAvailable": true,
  "fixedMonthlyTotal": 1969874,
  "fixedSchedule": [{"name":"Mortgage Payment","amount":1479500,"billingDay":2}],
  "dailyAverageScope": "VARIABLE_ONLY",
  "variableDailyAverage": "28000.00",
  "totalDailyAverage": null,
  "anomalyTotal": 214500,
  "lowConfidence": false,
  "source": "SNAPSHOT",
  "fallbackReason": "ANALYTICS_OUTAGE",
  "degraded": true,
  "analysisIntegrity": "OK",
  "forecastRefreshFailed": false,
  "generatedAt": "2026-11-20T04:00:12+09:00",
  "computedAt": "2026-12-01T10:00:00+09:00",
  "staleBalance": true
}
```
- `resultPredictedMonthlyExpense`는 2019-09(30일) 기준 참고값이다. 요청 월(2019-10, 31일) 일수로 다시 계산하지 않는다(SPEC §4).

**예시 4 — `SIMPLE_AVERAGE`** (형식 설명용 값. T = 8,580,000원, 관측 92일로 SPEC §1.4 D1·D2 식을 적용)
```json
{
  "asOfDate": "2019-10-01",
  "targetMonth": "2019-10",
  "resultTargetMonth": "2019-10",
  "snapshotMonth": null,
  "dataAsOfDate": "2019-10-01",
  "basisStart": "2019-07-01",
  "basisEnd": "2019-09-30",
  "observedDays": 92,
  "coverageRatio": "1.00",
  "predictedMonthlyExpense": 2891087,
  "resultPredictedMonthlyExpense": 2891087,
  "longTermMonthlyExpense": 2838628,
  "fixedBreakdownAvailable": false,
  "fixedMonthlyTotal": null,
  "fixedSchedule": [],
  "dailyAverageScope": "TOTAL_EXPENSE",
  "variableDailyAverage": null,
  "totalDailyAverage": "93260.87",
  "anomalyTotal": 431154,
  "lowConfidence": true,
  "source": "SIMPLE_AVERAGE",
  "fallbackReason": "ANALYTICS_OUTAGE",
  "degraded": true,
  "analysisIntegrity": "OK",
  "forecastRefreshFailed": false,
  "generatedAt": null,
  "computedAt": "2026-12-01T10:00:00+09:00",
  "staleBalance": true
}
```
- 단순 평균의 `fixedSchedule: []`은 "구분 불가"이고 `fixedMonthlyTotal`은 0이 아니라 null이다.
- 오류는 §5.0 표와 같다.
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
  "forecast": {
    "source": "ANALYTICS",
    "fallbackReason": null,
    "degraded": false,
    "lowConfidence": false,
    "dailyAverageScope": "VARIABLE_ONLY",
    "targetMonth": "2019-10",
    "resultTargetMonth": "2019-10",
    "snapshotMonth": null,
    "dataAsOfDate": "2019-10-01",
    "generatedAt": null,
    "computedAt": "2026-12-01T10:00:00+09:00",
    "analysisIntegrity": "OK",
    "forecastRefreshFailed": false
  },
  "staleBalance": true
}
```
- `status`와 날짜 필드의 관계는 SPEC §3.D 상태표와 "상태별 반환 값" 표를 따른다. 해당 없는 날짜는 `null`. `minBalance`와 `monthlyBalances`는 모든 상태에서 준다. DATASET.md §7 표는 `DEPLETING`의 최저 잔액을 "—"로 적었지만 이는 기존 데모 표 표현이며, API는 N7(2026-12-01)에 따라 값을 준다.
- `runwayMonths`는 문자열(`"3.5"`), 기간 안에 소진하는 `DEPLETING`일 때만 값이 있다.
- `monthlyBalances`는 `balanceAsOf`가 속한 달부터 **정확히 60개**다(SPEC §3.D 시뮬레이션 기간). `startDate`는 `balanceAsOf` 다음 날이다.
- 하루 판정 순서는 SPEC §3.D(변동비 → 고정비 → 급여 전 부족·최저 잔액 판정 → 급여 → 하루 종료 회복·종료 잔액)를 따른다. 같은 날 부족과 회복이 함께 생길 수 있다.
- `minBalance`·`endBalance`는 정확한 내부 잔액을 0 방향으로 버린 표시값이다(SPEC §2.3). 부족·회복 판정은 표시값이 아니라 내부 값으로 한다. 내부 잔액 −0.40원은 표시 `0`이 될 수 있다.
- `forecast`는 §5.0 품질 객체다. 런웨이 계산에 쓴 예측의 출처·품질만 담고, 고정비 일정·일평균 같은 예측 상세는 담지 않는다(상세는 §5.1).
- 예시 값은 §3 프로필(잔액 5,000,000원, 2주 급여)의 DATASET.md §7 값이다. `monthlyBalances`는 60개 중 첫 달만 적었다. 이 값은 P6 정확 누적 규칙의 실제 실행 결과가 아니며 D1 재현은 G5 전이라 미검증이다. → (2026-12-29 P8-F 정리: 2026-12-08 D1 옵트인 검증(DATASET §2.13)에서 상태·날짜·순현금흐름은 이 예시와 같았고, `minBalance`는 현재 계약(급여 직전 잔액 기준)으로 `3079208`이다. 예시의 `3107252`는 급여일 전날 하루 끝을 기준으로 한 과거 값이다.)
- 같은 프로필에서 잔액만 300,000원이면 `status = "CASH_SHORTAGE"`, `shortageDate = "2019-10-02"`, `recoveryDate = "2019-10-11"`, `minBalance = -1592747`이 된다(DATASET.md §7, 같은 이유로 미검증). → (2026-12-29 P8-F 정리: 같은 검증에서 상태·부족일·회복일은 같고 현재 계약의 `minBalance`는 `-1620792`다.)
- 오류는 §5.0 표와 같다. 예측 이후 프로필이 바뀌었으면 `409 DATA_CHANGED`.
- **(PX X12, 2026-12-14 구현, X12 DONE 2026-12-14 로컬 커밋)** 응답에 `incomeBasis`(항상 `"CONFIRMED"`), `expectedMonthlyIncome`, `expectedNetCashflow`(= `expectedMonthlyIncome` − `longTermMonthlyExpense`, 예상값이 null이거나 `IRREGULAR`이 아니면 null)를 추가했다(추가형, §9.5). 상태·날짜·잔액은 확정 소득만으로 계산하고 이 값으로 상태를 바꾸지 않는다. §5.3 응답에도 같고, §5.4 `newRunway`에는 넣지 않는다.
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
- `200 OK`, 본문은 §5.2와 같다(`forecast` 품질 객체 포함). 위 예시(잔액 5,000,000원 유지 시 `currentBalance`를 빼고 보냄)는 `DEPLETING`, `depletionDate = "2020-01-24"`, `runwayDays = 115`, `runwayMonths = "3.7"`이다(DATASET.md §7 "급여 감소", 미검증). → (2026-12-29 P8-F 정리: DATASET §2.13에서 소진일·일수·개월 수가 같음을 확인했다.)

**요청 규칙** (2026-12-01 P6-0 결정 ⑥·N9 사용자 승인, SPEC §3.D "가정값 시뮬레이션 입력")

| 경우 | 처리 |
|---|---|
| 허용 필드 | `currentBalance`, `payCycle`, `payAmount`, `payday`, `payAnchorDate`, `workDays`(PX X11), `expectedMonthlyIncome`(PX X12)만 (2026-12-14 X12: 이전 표에 X11 `workDays`가 빠져 있어 고쳤다) |
| 필드 생략 | 저장된 프로필 값 사용 |
| `{}` | `200`, `GET /runway`와 같은 결과 |
| 본문 없음·JSON 아님 | `400 INVALID_REQUEST` |
| `currentBalance`·`payCycle`·`payAmount`에 명시적 `null` | `400 INVALID_REQUEST` |
| `payCycle` 변경 | 새 주기에 필요한 필드(`MONTHLY` → `payday`, `BIWEEKLY` → `payAnchorDate`) 필수. 반대 주기 필드의 저장값은 버린다. 반대 주기 필드에 `null`이 아닌 값이 있으면 `400` |
| `payCycle` 유지 | 같은 조합 규칙 적용: 그 주기의 필드만 바꿀 수 있고, 필요한 필드에 명시적 `null`이면 `400`, 반대 주기 필드에 `null`이 아닌 값이면 `400` |
| 값 범위 | 프로필과 같다(§1.2·§3): 금액 0 ~ 999,999,999,999, `payday` 1~28. 벗어나면 `400 INVALID_REQUEST` |
| 금지 필드 `targetSavings`·`balanceAsOf`·`userId`·버전 값, 그 밖의 알 수 없는 필드 | 값이 `null`이어도 필드가 있으면 `400 INVALID_REQUEST`(`errors[].field` = 그 필드). `targetSavings`는 런웨이 계산(SPEC §3.D)에 쓰이지 않아 받지 않는다(§5.4에서만 받음) |
| 계산 결과가 안전 정수 범위 밖 | `422 AMOUNT_OUT_OF_RANGE` (입력 검증 `400`과 구분) |

- 알 수 없는 필드 거부는 이 요청 DTO 범위에서만 엄격하게 한다. 전역 Jackson 설정은 바꾸지 않는다. 생략과 명시적 `null`을 구분해서 읽는다.
- 가정값은 저장하지 않는다. 프로필·원장·분석 버전·이벤트·스냅샷·알림이 바뀌지 않는다.
- 오류는 §5.0 표에 위 `400`을 더한 것이다.
- **(PX X11 구현 2026-12-14 / X12 DONE 2026-12-14 로컬 커밋)** 새 `payCycle` 값 `WEEKLY`·`DAILY`·`NONE`과 `workDays`를 받는다(X11 DONE). 조합 규칙은 프로필과 같다(§9.5). 유형을 바꾸면 그 유형의 필수 필드가 필요하고(없으면 `400`, reason `is required when payCycle changes`), 새 유형이 허용하지 않는 저장 필드는 물려받지 않는다. `NONE`으로 바꾸면 회당 금액은 0이고 0이 아닌 `payAmount`는 `400`이다. `expectedMonthlyIncome`(`IRREGULAR`만)은 X12다.
### 5.4 `POST /api/v1/me/income-simulations` — 소득 증가·유지·감소·중단 시뮬레이션 (저장 안 함)
- **계약 변경 (2026-12-03 P6-7d 개선 WU-C, 결정 D8·D9, 사용자 승인)**: 이전 `POST /api/v1/me/salary-simulations`(급여 인상 전용, 현재 이하면 `400 INVALID_INCOME_INCREASE`)를 이 API로 **교체·제거**했다. 외부 소비자가 없고 P7 착수 전에 의도적으로 한 계약 개선이며 하위 호환 변경이 아니다. `INVALID_INCOME_INCREASE`는 오류 코드 목록에서 삭제했다. P6-7d 수동 검증 기록(`docs/manual-test/p6/README.md`)은 당시 계약의 증거로 그대로 둔다. 설계 `docs/design/P6-7D_IMPROVEMENTS.md` §4.
```json
{"requestedMonthlyIncome":1400000,"targetSavings":300000}
```
- 허용 필드: `requestedMonthlyIncome`(필수), `targetSavings`(선택). 그 밖의 필드(이전 이름 `newMonthlyIncome` 포함)는 값이 `null`이어도 `400 INVALID_REQUEST`(지원하지 않는 입력 항목, §1.5).
- `requestedMonthlyIncome`: **월 환산 금액**, JSON 정수 0 ~ 999,999,999,999. 생략·`null` → 필수 오류, 음수·상한 초과·Long 범위 밖 → 범위 오류, 소수·정수처럼 보이는 소수·지수·숫자 문자열·불리언·배열·객체 → 형식 오류(모두 `400 INVALID_REQUEST`, §1.5 R2 문구). 0원(소득 중단)과 현재 이하(유지·감소)는 정상 입력이다.
- `targetSavings`: 생략하면 프로필 값, 명시적 `null`이면 `0`, 그 밖은 0 ~ 999,999,999,999 (이전과 같음). 프로필에 저장하지 않는다.
- **계산** (C 현재 환산 월 소득, N 요청 월 소득, P 변경 후 회당 지급액, E 유효 환산 월 소득, L `longTermMonthlyExpense`, S 적용 목표 저축액)
  | 필드 | 식 / 뜻 |
  |---|---|
  | `simulatedPayAmount` | P: `MONTHLY` = N, `BIWEEKLY`는 N = `currentMonthlyIncome`이면 현재 회당 지급액 그대로(2026-12-03 보완), 그 밖은 ⌊N × 12 ÷ 26⌋. 기존 지급 주기·지급일·기준 지급일에 이 금액을 더한다 |
  | `effectiveMonthlyIncome` | E = P를 기존 규칙(`BIWEEKLY`는 × 26 ÷ 12 버림)으로 다시 환산. **모든 현금흐름 판단의 기준.** `BIWEEKLY`는 N보다 0~2원 작을 수 있다 |
  | `changeType` | E = C → `UNCHANGED`, E = 0 → `STOPPED`, E > C → `INCREASE`, 그 밖 `DECREASE` (이 순서). C = E = 0이면 `UNCHANGED` |
  | `incomeChange` | E − C (부호 있음) |
  | `currentNetCashflow` / `newNetCashflow` | C − L / E − L |
  | `existingDeficit` / `newMonthlyDeficit` | max(0, L − C) / max(0, L − E) |
  | `monthlySurplusAfterSavings` | E − L − S: 변경 후 **전체** 소득에서 지출·목표 저축을 반영한 잉여(+)·부족(−) |
  | `savingsStatus` | S = 0 → `NO_TARGET`(목표 없음, 재정 상태 양호를 뜻하지 않음), E − L ≥ S → `ACHIEVABLE`, 그 밖 `NOT_ACHIEVABLE` |
  | `savingsShortfall` | max(0, S − max(0, E − L)). `NO_TARGET`이면 0, `ACHIEVABLE` ⇔ S > 0이고 0, `NOT_ACHIEVABLE` ⇔ 0보다 큼 |
  | `requiredExpenseReduction.toBreakEven` | max(0, L − E): 월 적자 해소에 **필요한** 지출 감소액 |
  | `requiredExpenseReduction.toMeetSavings` | max(0, L + S − E): 적자 해소 + 목표 저축에 **필요한** 감소액. L보다 크면 지출 감소만으로는 충족할 수 없다(추가 소득 필요). 두 값 모두 실제 절감 가능액이 아니다 |
  | `extraMonthlyBudget` | max(0, (E − C) − `existingDeficit` − S): 기존 소득 대비 **증가분**에서 기존 적자·목표 저축을 먼저 채우고 남는 추가 소비 가능 금액. 유지·감소·중단이면 0 |
  | `extraDailyBudget` | ⌊`extraMonthlyBudget` ÷ 요청 대상 월(`forecast.targetMonth`) 실제 일수⌋ |
  | `newRunway` | 변경 후 지급액으로 다시 계산한 런웨이(SPEC §3.D 그대로): `GET /runway`(§5.2) 응답의 계산 필드와 같은 이름·의미, 월별 잔액 정확히 60개. `forecast`·`staleBalance`는 없다 |
  | `forecast`, `staleBalance` | §5.0 품질 객체와 런웨이와 같은 `staleBalance`. **최상위에 한 번만** 둔다(이전 급여 응답에는 `staleBalance`가 없었다) |
  - 목표 저축은 예산 필드에서만 쓰고 런웨이 잔액에서 빼지 않는다. 새 소득은 기준일 다음 날부터 계산 기간 끝까지 계속 적용된다(중단·재취업 기간 설정 없음).
  - **E 기준으로 바뀐 점** (이전 급여 API는 증가량·추가 예산을 요청 월급 N 기준으로 계산): `MONTHLY`는 E = N이라 같다. `BIWEEKLY`는 요청과 유효 소득이 최대 2원 다르고, 그 차이로 `changeType`·`incomeChange`·`extraMonthlyBudget` 등 파생 값이 달라질 수 있다(파생 값 차이가 항상 2원 이하라는 뜻은 아니다). 예: 회당 2,690,000원(환산 5,828,333)에서 요청 5,828,334 → 회당 그대로·E = C → `UNCHANGED`·증가량 0(이전 계약은 증가량 1). 회당 1,000,000원(환산 2,166,666)에서 요청 2,166,666(현재와 같은 금액) → 2026-12-03 보완으로 회당 1,000,000 그대로·E = C → `UNCHANGED`·0, 새 런웨이는 현재 런웨이와 같다(보완 전에는 회당 999,999·`DECREASE`·−2원이었다). 요청 2,166,665 → 회당 999,999·E 2,166,664 → `DECREASE`·−2원(기존 역산 그대로).
- `200 OK` (예: P6-7d 수동 검증 데이터 C 3,200,000·L 1,452,138·MONTHLY 25일·잔액 1,500,000, 요청 1,400,000·저축 300,000. 값은 독립 계산이며 런웨이는 5-2c 응답과 같다)
```json
{
  "currentMonthlyIncome": 3200000, "requestedMonthlyIncome": 1400000, "effectiveMonthlyIncome": 1400000,
  "simulatedPayAmount": 1400000, "changeType": "DECREASE", "incomeChange": -1800000,
  "currentNetCashflow": 1747862, "newNetCashflow": -52138, "existingDeficit": 0, "newMonthlyDeficit": 52138,
  "targetSavings": 300000, "savingsStatus": "NOT_ACHIEVABLE", "savingsShortfall": 300000,
  "monthlySurplusAfterSavings": -352138,
  "requiredExpenseReduction": {"toBreakEven": 52138, "toMeetSavings": 352138},
  "extraMonthlyBudget": 0, "extraDailyBudget": 0,
  "newRunway": {"status": "DEPLETING", "monthlyIncome": 1400000, "longTermMonthlyExpense": 1452138, "netCashflow": -52138,
                "startDate": "2026-12-01", "depletionDate": "2027-04-24", "depletionMonth": "2027-04",
                "depletesBeyondHorizon": false, "shortageDate": null, "minBalance": -2847742, "recoveryDate": null,
                "runwayDays": 145, "runwayMonths": "4.7",
                "monthlyBalances": [{"month": "2026-11", "endBalance": 1500000}, "… 60개 …", {"month": "2031-10", "endBalance": -1580277}]},
  "forecast": {"source": "ANALYTICS", "fallbackReason": null, "degraded": false, "lowConfidence": false,
               "dailyAverageScope": "VARIABLE_ONLY", "targetMonth": "2026-11", "resultTargetMonth": "2026-11", "snapshotMonth": null,
               "dataAsOfDate": "2026-11-30", "generatedAt": null, "computedAt": "2026-12-03T14:00:00+09:00",
               "analysisIntegrity": "OK", "forecastRefreshFailed": false},
  "staleBalance": false
}
```
- 오류는 §5.0 표(`422 PROFILE_REQUIRED`·`INSUFFICIENT_TRANSACTION_DATA`·`AMOUNT_OUT_OF_RANGE`, `503 ANALYSIS_IN_PROGRESS`, `409 DATA_CHANGED`, `500`)에 위 `400`을 더한 것이다. 조회 1건당 예측 1회(Analytics HTTP 중복 없음), 저장·이벤트·버전 변경 없음.

- **(PX X12, 2026-12-14 구현, X12 DONE 2026-12-14 로컬 커밋)** 선택 필드 `payCycle`·`payday`·`payAnchorDate`·`workDays`를 추가했다(추가형, 병합 규칙은 §5.3과 같음, 회당 금액은 대상 유형의 역산). 응답에 `expectedMonthlyIncome`(대상 `IRREGULAR`이면 요청 월 소득, 그 밖에는 null)을 추가했다. `expectedMonthlyIncome`·`payAmount` 요청 필드는 없다(알 수 없는 필드 `400`). 생략하면 지금처럼 현재 유형·일정을 쓴다. 규칙은 SPEC §10.9 "소득 유형 전환 시뮬레이션", 상세는 §9.5. 위 "그 밖의 필드는 400" 규칙은 X12부터 이 네 필드를 허용 목록에 넣는 것으로 바뀐다.
### 5.6 `GET /api/v1/me/spending/summary` — 기간별 소비 요약 (P7-B, 2026-12-18 DONE)
- 규칙은 SPEC §3.G1. 예측·Analytics를 쓰지 않는 원장 집계라 프로필이 없어도 `200`이다. 저장·이벤트·버전 변경 없음.
- 쿼리 `period`(필수): `THIS_MONTH`·`LAST_MONTH`·`LAST_3_MONTHS`·`LAST_6_MONTHS`(서버 KST 오늘 기준 달력 월). 누락·그 밖의 값은 `400 INVALID_REQUEST`(field `period`, reason `must not be null` 또는 `must be one of THIS_MONTH, LAST_MONTH, LAST_3_MONTHS, LAST_6_MONTHS`).
```json
{"period":"THIS_MONTH","from":"2026-11-01","to":"2026-11-26","today":"2026-11-26",
 "totalSpent":603000,"fixedSpent":500000,"variableSpent":100000,"unclassifiedSpent":3000,
 "anomalySpent":90000,"anomalyCount":1,"incomeTotal":3000000,"netAmount":2397000,
 "categories":[{"category":"Mortgage & Rent","displayName":"주거비","amount":500000,"share":"82.92","count":1},
               {"category":"Shopping","displayName":"쇼핑","amount":100000,"share":"16.58","count":2},
               {"category":"Restaurants","displayName":"외식","amount":3000,"share":"0.50","count":1}],
 "monthlyTrend":[{"month":"2026-06","totalSpent":1234,"partial":false},{"month":"2026-07","totalSpent":0,"partial":false},
                 {"month":"2026-08","totalSpent":0,"partial":false},{"month":"2026-09","totalSpent":0,"partial":false},
                 {"month":"2026-10","totalSpent":7000,"partial":false},{"month":"2026-11","totalSpent":603000,"partial":true}],
 "observedDays":20,"periodDays":26,"analysisPending":false,"analysisIntegrity":"OK","computedAt":"2026-11-26T12:00:00+09:00"}
```
- 금액은 원 단위 정수, `share`는 백분율 10진수 문자열(소수 2자리, HALF_UP, 합이 100이 아닐 수 있음). `displayName`은 표준 코드가 아니면 `null`.
- `totalSpent`는 카드대금 이체·환불 매칭 원거래·취소 행·삭제된 수동 거래를 빼고 이상 지출·미분류를 포함한 소비 지출이다. `netAmount`는 음수일 수 있다.
- **`monthlyTrend`는 선택 기간과 범위가 다르다**: 종료일이 속한 달을 포함한 최근 6개 달력 월(항상 6개, 거래 없는 달 `0`, 끝나지 않은 달 `partial: true`).
- **거래 목록 KPI 규칙**: 이 값은 기간 전체 합계다. 거래 목록(§4.4)의 검색·카테고리·유형 필터를 적용해도 KPI는 바뀌지 않는다. 거래 목록에서 다른 날짜 범위를 고르게 하면 KPI 기간과 목록 기간이 어긋나지 않게 이 응답의 `from`·`to`를 목록 조회에 쓴다. 거래 목록 필터는 바꾸지 않았다.
- `analysisPending`이면 고정·변동·미분류·이상 지출 값이 분석 완료 뒤 바뀔 수 있다(차단하지 않음). `analysisIntegrity`는 §5.0과 같은 값.
- 오류: `400`(위), `401`, `403 EMAIL_NOT_VERIFIED`, 점검 중 `503`, `422 AMOUNT_OUT_OF_RANGE`(합계가 2^53 − 1 초과).

### 5.7 `GET /api/v1/me/spending/anomalies` — 기간별 이상 지출 목록 (P7-B, 2026-12-18 DONE)
- 규칙은 SPEC §3.G2. 쿼리 `period`(필수, §5.6과 같음), `limit`(1~100, 기본 20, 범위 밖 `400`), `cursor`(§1.6, 잘못된 값 `400` field `cursor`). 정렬 `(transactedOn, id)` 내림차순. 커서에는 기간이 없으므로 다음 페이지는 같은 `period`로 보낸다.
```json
{"period":"THIS_MONTH","from":"2026-11-01","to":"2026-11-26",
 "items":[{"transactionId":812,"transactedOn":"2026-11-20","description":"Big Shopping","category":"Shopping","displayName":"쇼핑",
           "amount":20000,"baselineStatus":"AVAILABLE","baselineAverage":"5500.00","excessAmount":14500,"baselineSize":10},
          {"transactionId":815,"transactedOn":"2026-11-18","description":"Dinner","category":"Restaurants","displayName":"외식",
           "amount":50000,"baselineStatus":"INSUFFICIENT_BASELINE","baselineAverage":null,"excessAmount":null,"baselineSize":null}],
 "nextCursor":null,"hasNext":false,"analysisPending":false,"analysisIntegrity":"OK"}
```
- `baselineAverage`: 같은 카테고리 최근 12개월 평소 지출 평균(10진수 문자열, 소수 2자리). `excessAmount`: 금액 − 평균, 원 단위 **0 방향 버림**(`ANOMALY_EXCESS_DISPLAY`). `baselineSize`: 평균에 쓴 건수.
- `baselineStatus`가 `AVAILABLE`이 아니면 세 값은 `null`이다(0으로 바꾸지 않는다): `ANALYSIS_PENDING`·`ANALYSIS_UNRESOLVED`·`INSUFFICIENT_BASELINE`·`BASELINE_CHANGED`. 화면은 "평소 대비 금액을 계산할 수 없음" 등으로 표시하고 Z-Score 같은 기술 용어를 쓰지 않는다(응답에 점수 없음).
- `description`이 항목에 있어 상세 조회를 추가로 부르지 않는다. 다른 사용자 거래는 보이지 않는다.
- 오류: `400`(위), `401`, `403 EMAIL_NOT_VERIFIED`, 점검 중 `503`.

### 5.8 `GET /api/v1/me/budget/daily` — 일일 예산과 최근 7일 변동비 (P7-B, 2026-12-18 DONE)
- 규칙은 SPEC §3.G3(§3.F 알림과 같은 예산·날짜 범위·변동비 기준). 흐름·오류는 §5.2 런웨이와 같다(예측 1회, 저장·이벤트·버전 변경 없음).
```json
{"analysisDate":"2019-10-03","today":"2026-11-26","targetMonth":"2019-10","dailyBudget":100000,"budgetBasis":"CONFIRMED",
 "days":[{"date":"2019-09-27","variableSpent":100001,"remaining":-1,"exceeded":true},
         {"date":"2019-09-28","variableSpent":100000,"remaining":0,"exceeded":false},
         "… 7개 …",
         {"date":"2019-10-03","variableSpent":0,"remaining":100000,"exceeded":false}],
 "staleBalance":true,
 "forecast":{"source":"ANALYTICS","fallbackReason":null,"degraded":false,"lowConfidence":false,"dailyAverageScope":"VARIABLE_ONLY",
             "targetMonth":"2019-10","resultTargetMonth":"2019-10","snapshotMonth":null,"dataAsOfDate":"2019-10-03","generatedAt":null,
             "computedAt":"2026-11-26T12:00:00+09:00","analysisIntegrity":"OK","forecastRefreshFailed":false}}
```
- `analysisDate`는 예산 기준일(프로필 `balanceAsOf`)이고 `today`와 다를 수 있다. **같을 때만 "오늘의 예산"으로 표시한다.** `days`는 [`analysisDate` − 6일, `analysisDate`] 7개 날짜 오름차순.
- `dailyBudget`: 원 단위 정수, 단순 평균 폴백이거나 직전 월 스냅샷이면 `null`(이때 `remaining`·`exceeded`도 `null`, `variableSpent`는 그대로). `remaining`은 음수일 수 있다(초과액). `exceeded`는 예산 초과 알림 조건과 같다(`dailyBudget > 0`이고 합계가 예산보다 클 때만 `true`, 예산 0이면 항상 `false`).
- `budgetBasis`: `CONFIRMED`·`EXPECTED_INCOME`(SPEC §10.9). `forecast`는 §5.0 품질 객체.
- 오류: `422 PROFILE_REQUIRED`·`INSUFFICIENT_TRANSACTION_DATA`·`AMOUNT_OUT_OF_RANGE`, `503 ANALYSIS_IN_PROGRESS`(Retry-After 없음), `409 DATA_CHANGED`(예측 중 프로필 변경), `401`, `403 EMAIL_NOT_VERIFIED`, 점검 중 `503`.

## 6. 알림
#### `GET /api/v1/me/alerts`
- 커서 페이지네이션(§1.6), 정렬 `(createdAt, id)` 내림차순. 쿼리 `unreadOnly`(기본 `false`, `true`/`false` 외의 값은 `400 INVALID_REQUEST`).
```json
{"items":[{"id":31,"alertType":"ANOMALY_DETECTED","alertDate":"2019-09-22","message":"이상 지출이 감지되었습니다: Restaurants 176,330원","transactionId":797,"payload":{"amount":176330,"anomalyScore":"5.746","category":"Restaurants"},"transactionDeleted":false,"transactionState":"ACTIVE","isRead":false,"createdAt":"2026-11-24T15:31:05+09:00"},{"id":30,"alertType":"DAILY_BUDGET_EXCEEDED","alertDate":"2019-09-30","message":"일일 예산을 초과했습니다: 2019-09-30 지출 152,000원, 예산 120,000원","transactionId":null,"payload":{"spent":152000,"budget":120000,"over":32000},"transactionDeleted":null,"transactionState":null,"isRead":true,"createdAt":"2026-11-24T15:31:04+09:00"}],"nextCursor":null,"hasNext":false}
```
- **메시지** (2026-12-01 P6-0 결정 ⑦, 실제 생성 코드와 같은 고정 문구. 거래 설명 원문은 넣지 않는다, SPEC §3.C·§3.F)
  - `ANOMALY_DETECTED`: `이상 지출이 감지되었습니다: {카테고리} {금액}원` (금액은 천 단위 쉼표)
  - `DAILY_BUDGET_EXCEEDED`: `일일 예산을 초과했습니다: {날짜} 지출 {spent}원, 예산 {budget}원`
  - 255자를 넘으면 잘린다(코드 포인트 기준). 클라이언트는 `message`로 분기하지 않는다(§1.5).
- **(PX X12, 2026-12-14 구현, X12 DONE 2026-12-14 로컬 커밋)** `DAILY_BUDGET_EXCEEDED` payload에 `budgetBasis`(`"CONFIRMED"`·`"EXPECTED_INCOME"`, 저장 키 `budget_basis`)를 추가한다. 이 키가 없는 기존 알림은 `"CONFIRMED"`로 응답한다(SPEC §10.9).
- **`payload`** (저장된 snake_case 키를 공개 이름으로 바꾼다)
  | `alertType` | 공개 `payload` | 저장 키 | 타입 |
  |---|---|---|---|
  | `ANOMALY_DETECTED` | `{amount, anomalyScore, category}` | `amount_krw` → `amount`, `anomaly_score` → `anomalyScore`, `category` → `category` | `amount` 정수(필수), `anomalyScore` 10진수 문자열 또는 `null`(점수가 없는 판정은 정상적인 `null`), `category` 문자열 또는 `null`(선택, 2026-12-03 WU-D) |
  | `DAILY_BUDGET_EXCEEDED` | `{spent, budget, over}` | 같은 이름 | 모두 정수(필수) |
  - 저장 payload의 `transaction_id`·`transacted_on`은 최상위 `transactionId`·`alertDate`와 겹치므로 공개하지 않는다.
  - **`category`** (2026-12-03 P6-7d 개선 WU-D, 결정 D5·D6): 알림 생성 당시 저장 payload의 카테고리 코드(§4.5 `code`)를 그대로 준다. 현재 거래의 카테고리로 덮지 않는다(거래가 나중에 수정돼도 알림은 당시 기록). 저장 키가 없거나 `null`인 과거 알림은 `null`(필수 키가 아니므로 500이 아님). 문자열이 아닌 값은 아래 필수 키 오류와 같은 데이터 오류(`500`, 로그 키 이름 `category`). 저장 `message`·payload는 바꾸지 않고, 클라이언트는 `message`를 파싱하지 않는다 — 표시 문장은 `category`→`displayName`과 `amount`로 만든다(설계 문서 §7).
  - 필수 키가 없거나 타입이 틀린 저장 행은 정상적인 `null`과 다르다. 없는 값을 `0`이나 `null`로 바꿔 내보내지 않는다. 이런 행은 서버 데이터 오류로 보고 오류 로그(알림 id·`alertType`·문제 키 이름만, 값 금지)를 남기고 `500 INTERNAL_ERROR`로 응답한다(AGENTS §7). 정상 생성 경로는 두 writer뿐이고 항상 필수 키를 쓴다.
- **`transactionState`** (2026-12-03 P6-7d 개선 WU-D, 결정 D7): 연결 거래의 **조회 시점 현재 상태**. `DELETED`(같은 사용자의 그 거래 `deleted_at IS NOT NULL`) > `REFUNDED`(`exclusion_reason = REFUND_MATCHED`, 취소 행과 매칭된 원거래) > `ACTIVE` 순으로 정한다. 거래가 연결되지 않은 알림(예산 초과)은 `null`. 알림 문장·payload는 생성 당시 기록이고, 상태가 바뀌어도 알림을 수정·재생성하지 않는다. 같은 사용자 범위 LEFT JOIN 한 문장으로 읽는다(알림별 추가 조회 없음, 새 인덱스 없음). 현재 `isAnomaly`는 공개하지 않는다. 연결 ID가 있는데 같은 사용자의 거래를 찾지 못하면 상태를 추측하지 않고 아래 정합성 오류(`500`)다.
- **`transactionDeleted`** (기존 필드 유지, `true` ⇔ `transactionState = DELETED`): 거래가 연결된 알림은 같은 사용자의 그 거래 `deleted_at IS NOT NULL` 여부(소프트 삭제). 거래가 연결되지 않은 알림(예산 초과)은 `null`(해당 없음). 거래 행이 실제로 지워지면 알림도 FK `ON DELETE CASCADE`로 함께 지워진다.
  - 저장 데이터 정합성 오류 (2026-12-02 P6-5 사용자 승인): `ANOMALY_DETECTED`인데 `transaction_id`가 없거나 같은 사용자의 거래로 연결되지 않는 행, `DAILY_BUDGET_EXCEEDED`인데 `transaction_id`가 있는 행은 위 payload 오류와 같이 `500 INTERNAL_ERROR`(오류 로그의 문제 키 이름 `transaction_id`, 값 금지)로 응답한다. 정상 `null`이나 임의의 `true`/`false`로 바꾸지 않고, 다른 사용자 거래의 정보·삭제 상태를 내보내지 않는다.
- **커서** (§1.6): 정렬 키는 `(createdAt, id)` 내림차순. 커서 안의 `createdAt`은 DB 정밀도(마이크로초)를 그대로 유지하는 UTC `Instant` 문자열이다(업로드 이력 커서와 같은 방식). 응답의 `createdAt`(KST 표시용, §1.2)으로 커서를 만들지 않는다. 초 단위로 자르면 같은 초에 생긴 알림이 빠지거나 반복된다.
- `unreadOnly`를 바꾸면 커서 없이 첫 페이지부터 조회한다. 커서에는 필터가 없으므로 서버는 다른 필터의 커서를 구분하지 못한다(§1.6). 읽음 처리 뒤 `unreadOnly = true` 목록은 처음부터 다시 불러온다.
- 다른 사용자의 알림은 보이지 않는다(쿼리에 `user_id` 조건).
#### `PATCH /api/v1/me/alerts/{alertId}/read`
- 본문 없음. `204 No Content`. 이미 읽은 알림이어도 `204`(멱등).
- `UPDATE ... WHERE id = :alertId AND user_id = :userId`로 처리한다. 0건(없는 알림 또는 다른 사용자의 알림)이면 `404 RESOURCE_NOT_FOUND`(존재 여부를 구분하지 않음, AGENTS §5).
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
  - `variable_daily_average` → `variableDailyAverage`는 변동비 일평균(`dailyAverageScope = VARIABLE_ONLY`)일 때만 값이 있다. Core 단순 평균의 전체 지출 일평균은 `totalDailyAverage`로 따로 준다(§5.1, 2026-12-01 P6-0 결정 ②).
  - 알림 `payload`의 저장 키도 같은 규칙으로 바꾼다: `amount_krw` → `amount`, `anomaly_score` → `anomalyScore`(§6).
  - Java boolean 필드 `isAnomaly`는 Lombok `@Getter`가 `isAnomaly()`를 만들어 Jackson이 `anomaly`로 직렬화할 수 있다. DTO는 record로 만들거나 `@JsonProperty("isAnomaly")`를 붙인다.
### 8.2 계약 검증
- **외부 API**: 통합 테스트에서 springdoc의 `/v3/api-docs`를 받아, 이 문서의 엔드포인트·필드 목록과 비교한다. 필드 이름이 camelCase인지 검사한다.
- **내부 API**:
  - Python: Pydantic 모델(`extra="forbid"`)로 §7 예시 JSON을 그대로 파싱하는 pytest를 둔다.
  - Java: `AnalyticsClient` 테스트에서 WireMock이 §7 예시 응답을 돌려주게 하고, 내부 DTO로 파싱되는지 확인한다. 요청 본문이 snake_case인지 검사한다.
- 이 문서의 JSON 예시를 바꾸면 위 테스트의 fixture도 함께 바꾼다.
## 9. PX 추가 API (2026-12-09 X0 명세 반영, **X1~X12 DONE, X13~ 미구현**) → **2026-12-15 X13·X14까지 DONE**
> X1~X8 엔드포인트는 구현됐고(DONE), X9 엔드포인트도 2026-12-13 구현됐다(DONE·로컬 커밋). X10(리팩터링)·X11(소득 유형 3종)은 2026-12-14 로컬 커밋으로 DONE이고, X12(비정기 소득·유형 전환)도 2026-12-14 로컬 커밋으로 DONE이다(커밋 전 소득 유형 전환 6×6 검증 보완). X13 이후 항목은 아직 구현되지 않았다. (2026-12-14 X12: 이전 머리말 "X10~ 미구현"이 X10·X11 DONE을 반영하지 못해 고쳤다) 정책은 SPEC §10, DB는 SCHEMA §12가 기준이다. 모든 새 요청 DTO는 알 수 없는 필드를 거부하는 엄격 DTO(§1.5 F7 방식)로 등록한다. 오류는 SPEC §6 코드만 쓴다. 이메일·토큰·비밀번호는 로그와 오류 메시지에 남기지 않는다. 표의 "점검"은 실제 점검 모드(`ON`·`UNKNOWN`)에서 허용(○)·차단(×)이다(SPEC §10.7). "인증 메일"은 X6 이후 이메일 미인증 사용자 허용 여부다. (2026-12-29 P8-F 정리: X13·X14는 2026-12-15 DONE이며 이 절의 API는 모두 구현돼 있다. 지금 상태의 전체 목록은 §11이다.)
### 9.1 공통
- 인증: 기존 JWT + `ver` 클레임(§2.1). 응답 구분 401 → 점검 503 → 403 → 404는 SPEC §10.1.
- 새 오류 응답: `403 FORBIDDEN`, `403 EMAIL_NOT_VERIFIED`, `429 TOO_MANY_REQUESTS`(`Retry-After`), `503 SERVICE_MAINTENANCE`(조건부 `Retry-After`), `503 SERVICE_STATUS_UNAVAILABLE`(`Retry-After: 30`), `503 RESOURCE_BUSY`(`Retry-After: 5`), `400 INVALID_TOKEN`, `400 CURRENT_PASSWORD_MISMATCH`, `400 TARGET_EMAIL_NOT_VERIFIED`, `409 LAST_ADMIN_REQUIRED`, `409 NOTICE_PIN_LIMIT_EXCEEDED` (2026-12-09 Q1~Q8·U1 확정, SPEC §6). 본문은 기존 공통 형식이고 `errors`는 입력 검증 실패에만 있다.
- 목록은 §1.6 커서 방식(`limit` 1~100, 기본 50).
- **X6 이메일 인증 보호 (2026-12-11 확정·구현·검증 완료, X6 DONE, SPEC §10.4 "X6 세부"):** 기존 금융 API 17개 조합(`GET`·`PUT /api/v1/me/financial-profile`, `POST`·`GET /api/v1/me/transactions`, `GET`·`PATCH`·`DELETE /api/v1/me/transactions/{transactionId}`, `PATCH /api/v1/me/transactions/{transactionId}/expense-type`, `POST`·`GET /api/v1/me/imports`, `GET /api/v1/me/imports/{importId}`, `GET /api/v1/me/forecast`, `GET /api/v1/me/runway`, `POST /api/v1/me/runway/simulations`, `POST /api/v1/me/income-simulations`, `GET /api/v1/me/alerts`, `PATCH /api/v1/me/alerts/{alertId}/read`)은 JWT와 이메일 인증이 모두 필요하다. 이메일 미인증이면 `403 EMAIL_NOT_VERIFIED`("이메일 인증이 필요한 기능입니다. 인증을 완료한 후 이용해 주세요."(2026-12-17 PY Y4 최종 문구, 적용 범위 그대로), 공통 오류 형식)다. `/api/v1/me/**`에서 JWT만 필요한 예외는 `GET /api/v1/me`, `POST /api/v1/me/logout-all`, `PUT /api/v1/me/password` 3개뿐이다. 토큰 문제는 기존대로 `401`이 먼저이고, 관리자 경로의 권한 거부는 `403 FORBIDDEN`이다. 미인증이면 없는 `/me` 하위 경로·지원하지 않는 메서드도 `404`·`405` 대신 `403`이다. 요청·응답 본문은 바뀌지 않았고 각 API의 OpenAPI 응답에 `403`을 추가했다. 인증 확인 뒤에는 같은 JWT를 그대로 쓴다.
- 요청 제한(U1·Q2 확정): 엔드포인트 전체 한도는 로그인 1분 120회, 재설정 요청 1시간 120회, 재설정 확인 1분 120회, 인증 확인 1분 120회, 인증 메일 재요청 1분 60회, 비밀번호 변경 1분 60회이고 IP·이메일·사용자 한도와 함께 항상 적용한다. 검사 순서·창·`Retry-After`·포화 처리는 SPEC §10.3. 문자열 길이는 유니코드 코드 포인트 수로 센다(SPEC §10.7).
- 관리자 쓰기 요청 중 수정 대상에 `version`이 있는 것(공지·점검 일정·점검 모드)은 `If-Match` 필수(없으면 `400`, 다르면 `409 CONCURRENT_MODIFICATION`)이고 응답에 새 `ETag`를 준다.
### 9.2 계정 (X1·X3~X5)
| 메서드·경로 | 인증 | 요청 → 응답 | 주요 오류 | 점검 | 인증 메일 |
|---|---|---|---|---|---|
| `POST /api/v1/auth/signup` (기존) | 없음 | 그대로(`201`, 응답 필드 그대로). 같은 트랜잭션에서 최초 인증 토큰 발급, 커밋 후 인증 메일 발송(X5) | 그대로. `409 EMAIL_ALREADY_EXISTS` 문구 "이미 등록된 이메일입니다. 다른 이메일을 입력해 주세요."(X5, 2026-12-11) | × | — |
| `POST /api/v1/auth/login` (기존) | 없음 | 그대로. 토큰에 `ver`(X1) | + `429`(전체·IP·이메일 실패) | ○ | ○ |
| `GET /api/v1/me` (기존) | 필요 | + `role`, `emailVerified`(X1) | `401` | ○ | ○ |
| `POST /api/v1/me/logout-all` (X1) | 필요 | 본문 없음 → `204` | `401`, `503 RESOURCE_BUSY` | ○ | ○ |
| `PUT /api/v1/me/password` (X3, 2026-12-10 구현·검증 완료(unitTest·전체 integrationTest)) | 필요 | `{"currentPassword","newPassword"}` → `204`(현재 토큰도 무효) | `400 CURRENT_PASSWORD_MISMATCH`, `400 INVALID_REQUEST`(형식·같은 비밀번호), `409 CONCURRENT_MODIFICATION`, `429`, `503 RESOURCE_BUSY` | ○ | ○ |
| `POST /api/v1/auth/password-reset/request` (X4, 2026-12-10 DONE) | 없음 | `{"email"}` → 항상 `202` + 같은 본문 `{"message":"입력한 이메일로 안내를 보냈습니다. 메일이 오지 않으면 잠시 후 다시 요청해 주세요."}` (계정 한도 초과·잠금 대기 초과도 `202`, `Retry-After` 없음) | `400`(이메일 형식·알 수 없는 필드만), `429`(전체·IP), `500`(실제 내부 오류는 숨기지 않음) | ○ | — |
| `POST /api/v1/auth/password-reset/verification` (2026-12-28 P7-11B 구현, P7-11 DONE, 실제 API 확인 범위는 HANDOFF §9.117) | 없음 | `{"token"}` → 지금 쓸 수 있으면 `204`(본문 없음). 토큰을 소비하지 않고 아무 값도 바꾸지 않는다 | `400 INVALID_TOKEN`(없음·만료·사용·폐기·목적 불일치 구분 없음), `400 INVALID_REQUEST`(형식·알 수 없는 필드), `429`(전체 120/1분·IP 30/15분, `Retry-After`) | ○ | — |
| `POST /api/v1/auth/password-reset/confirm` (X4, 2026-12-10 DONE) | 없음 | `{"token","newPassword"}` → `204`(본문·새 토큰 없음, 기존 토큰 모두 무효) | `400 INVALID_TOKEN`, `400 INVALID_REQUEST`, `429`, `503 RESOURCE_BUSY` | ○ | — |
| `POST /api/v1/auth/email-verification/request` (X5, 2026-12-11 DONE) | 필요 | 본문 없음 → 미인증이면 `202` + `{"message":"인증 메일 발송을 요청했습니다. 메일이 오지 않으면 스팸 메일함을 확인하거나 1분 후 다시 요청해 주세요. 인증 메일은 1시간 이내 최대 3회 발급할 수 있습니다."}`, 이미 인증이면 `204`(본문 없음) | `401`(인증 없음·삭제된 사용자), `429`(전체 60/1분·사용자 60초 간격·1시간 3회, `Retry-After`), `503 RESOURCE_BUSY`(`Retry-After: 5`) | ○ | ○ |
| `POST /api/v1/auth/email-verification/confirm` (X5, 2026-12-11 DONE) | 없음 | `{"token"}` → `204`(본문·새 토큰 없음, 기존 JWT 유효) | `400 INVALID_TOKEN`, `400 INVALID_REQUEST`, `429`(전체 120/1분·토큰 확인 IP 10/15분), `503 RESOURCE_BUSY` | ○ | — |
- 재설정 요청의 `202` 문구는 메일 발송을 보장하지 않는다(SPEC §10.2 Q1: 메일 실패에도 응답 유지, 자동 재발송 없음, 재요청은 이전 토큰 폐기 후 새 발급이며 요청 제한 그대로). 문구는 `message`라 바뀔 수 있다.
- 재설정·인증 링크는 `{app.frontend.base-url}/password-reset#token=…`, `{…}/email-verification#token=…`이고 프론트엔드가 프래그먼트의 토큰을 본문으로 POST한다. 해당 화면은 `Referrer-Policy: no-referrer`를 둔다(P7).
- (2026-12-28) 재설정 링크 확인의 `204`는 그 시점의 결과일 뿐이다. 확인한 뒤 만료·사용·폐기될 수 있으므로 `confirm`은 확인 여부와 관계없이 토큰을 다시 검사하고 소비한다. 회원 정보, 거부 이유, 남은 시간은 주지 않는다.
- `newPassword` 규칙은 회원가입 비밀번호(§2.4)와 같다.
- (X4, 2026-12-10 사용자 확정) 비밀번호 재설정:
  - 요청 `email`: `@NotBlank`·`@Email`·100자 이하(회원가입과 같음). 계정 있음·없음·계정 한도 초과·잠금 대기 초과(SPEC §10.8 예외)는 상태·본문·헤더가 같다.
  - 확인 `token`: null·빈 값·공백만 → `400 INVALID_REQUEST`(`token`, "인증 토큰을 입력해 주세요. …"), 256자 초과 → `400 INVALID_REQUEST`(`token`, "인증 토큰은 256자 이하로 입력해 주세요."). 그 밖에 쓸 수 없는 값(형식 불일치·없음·만료·사용·폐기·목적 불일치·삭제된 사용자)은 모두 `400 INVALID_TOKEN`("링크가 만료되었거나 사용할 수 없습니다.", 2026-12-28 P7-11C2 문구 변경, `errors` 없음). trim하지 않는다.
  - 확인 `newPassword`: 형식 오류 문구는 "새 비밀번호는 …"이고, 기존과 같은 비밀번호도 허용한다(X3와 다름).
  - 두 DTO 모두 알 수 없는 필드를 거부한다(엄격 본문 8종). 요청 제한: 요청 전체 120/1시간·IP 5/1시간, 확인 전체 120/1분·토큰 확인 IP 10/15분(SPEC §10.3).
- (X5, 2026-12-11 사용자 확정 결정 1~10) 이메일 인증:
  - 회원가입: 응답·상태·`409` 계약 그대로. 같은 트랜잭션에서 최초 토큰을 발급하고 토큰 INSERT가 실패하면 회원가입 전체가 롤백되어 공통 `500`(메일 없음). 커밋 후 메일 실패는 `201` 유지.
  - 재요청: 사용자 id는 JWT에서만 읽는다(본문·쿼리 무시). 이미 인증이면 `204`(토큰·메일 없음, 사용자 DB 한도 확인 없음). 사용자별 한도는 회원가입 발급을 포함해 사용·폐기·만료 이력도 센다(정확히 60초 뒤 허용, 정확히 1시간 전 발급은 세지 않음). `429`의 `Retry-After`는 다음 발급 가능 시각까지 남은 실제 초(걸린 제한의 늦은 해제 시각, 올림, 최소 1). 잠금 대기 초과는 `503 RESOURCE_BUSY`(X4 재설정 요청의 `202` 흡수 규칙은 적용하지 않음). 한도 초과 시 기존 토큰은 그대로다.
  - 제한 안내 문구(확정): 60초 간격 "1분 후 다시 요청해 주세요.", 1시간 한도 "1시간 이후 다시 요청해 주세요."(둘 다면 1시간 문구). 사용자별 발급 한도 `429`의 `message`가 이 확정 문구다(2026-12-11 후속에서 반영, 1단계에는 공통 문구였음). 전체·IP 요청 제한의 `429`는 공통 "시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요."(2026-12-17 PY Y4 기본 문구 변경, 이메일 인증 전용 1분·1시간 문구 그대로) 그대로다(SPEC §10.4 X5 세부).
  - 확인 `token`: X4 확인과 같은 검증·문구다. null·빈 값·공백만·256자 초과 → `400 INVALID_REQUEST`(`token`), 그 밖에 쓸 수 없는 값(형식 불일치·앞뒤 공백·없음·만료(정확히 `expires_at`부터)·사용·폐기·목적 불일치) → `400 INVALID_TOKEN`. trim하지 않는다. 엄격 본문(9종)이라 알 수 없는 필드는 `400 INVALID_REQUEST`.
  - 이미 인증된 사용자의 유효한 미사용 토큰도 `204`로 소비하고 기존 인증 시각을 유지한다. `token_version`은 바뀌지 않고 인증 완료 안내 메일은 없다. `GET /api/v1/me`의 `emailVerified`가 `true`가 된다. X6 전이라 미인증 사용자 차단은 없다.
  - 메일: 제목 `[FinScope] 이메일 인증 안내`, 본문·링크는 SPEC §10.4 X5 세부.
  - P7 화면 문구(프론트엔드 후속): 재요청 `204` → "이미 인증된 이메일입니다.", 확인 `204` → "이메일 인증이 완료되었습니다.", `Retry-After` 카운트다운과 재요청 버튼 비활성화, 중복 이메일 안내, 프래그먼트 토큰 처리 후 주소 정리, `Referrer-Policy: no-referrer`.
- (X3, 2026-12-10 사용자 확정) 비밀번호 변경: `currentPassword`는 로그인과 같이 필수만 검사한다(이전 정책 비밀번호도 허용, BCrypt 비교는 로그인과 같다). `newPassword` 형식 오류 문구는 회원가입과 같은 구조로 "새 비밀번호는 …"이다. 새 비밀번호가 현재와 같으면 `400 INVALID_REQUEST`, `errors[].field` = `newPassword`, `reason` = `must differ from the current password`, 문구 "현재 비밀번호와 다른 비밀번호를 입력해 주세요."다. 성공 응답에 새 토큰은 없다(다시 로그인).
### 9.3 관리자 (X7, 모두 `ROLE_ADMIN` 필요, 아니면 `403 FORBIDDEN`)
| 메서드·경로 | 요청 → 응답 | 주요 오류 |
|---|---|---|
| `PUT /api/v1/admin/users/{userId}/role` | `{"role":"ROLE_ADMIN"\|"ROLE_USER"}` → `200 {"userId","role","changed":true\|false}` (같은 역할이면 `changed:false`, 변화 없음) | `404`(대상 없음), `400 TARGET_EMAIL_NOT_VERIFIED`(승격 대상 미인증, Q7), `409 LAST_ADMIN_REQUIRED`, `403`(잠금 후 재확인에서 행위자 권한 없음), `503 RESOURCE_BUSY` |
| `GET /api/v1/admin/admins` | → `200 {"items":[{"userId","email","grantedAt"}]}` (관리자만, 페이지 없음) | |
| `GET /api/v1/admin/users/{userId}` (2026-12-26 P7-10 보완) | → `200 {"userId":21,"email":"user@example.com","role":"ROLE_ADMIN"\|"ROLE_USER","emailVerified":true\|false}`, `Cache-Control: no-store`. 읽기만 하며 DB·감사 기록 변화 없음 | `400`(번호 형식), `404`(없는 회원·탈퇴 회원 같은 응답), `429 TOO_MANY_REQUESTS` + `Retry-After`(관리자별 15분 20회, 매시 0·15·30·45분에 초기화, 없는 회원 조회 포함) |
| `GET /api/v1/admin/audit-logs` | 커서 → `{"items":[{"id","actorUserId","action","targetType","targetId","detail","createdAt"}],"nextCursor","hasNext"}`, 정렬 `(createdAt, id)` 내림차순 | `400`(커서) |
| `GET /api/v1/admin/ops/summary` | → `200 {"userCount","outboxStatusCounts":{"PENDING":0,"PROCESSING":0,"PUBLISHED":0,"DEAD":0},"deadCount","importStatusCounts":{"PENDING":0,"PROCESSING":0,"COMPLETED":0,"FAILED":0},"serviceMode":"ON"\|"OFF"\|"UNKNOWN"}` | |
- 관리자 API도 점검 중 허용이며, 인증·권한 확인은 건너뛰지 않는다.
- `grantedAt`은 마지막 `ROLE_GRANT`·`BOOTSTRAP_PROMOTE` 감사 기록 시각이다(감사 기록이 없으면 `null`).
- 관리자용 사용자 검색·목록 API, 다른 사용자의 금융 데이터 API는 없다(D15, SPEC §10.5).
  - (2026-12-26) 회원 번호 하나를 확인하는 위 `GET /api/v1/admin/users/{userId}`만 예외로 추가했다. 권한 부여 대상을 확인하는 용도이고, 부여 때 `PUT …/role`이 다시 검증한다.
- (PY Y0, 2026-12-16 사용자 승인 명세, 미구현 → 2026-12-16 Y1(닉네임)·Y3(탈퇴 감사) 구현 완료) Y1부터 `GET /api/v1/admin/admins` 항목에 `nickname`(문자열\|`null`)을 보조 정보로 추가한다(`{"userId","email","nickname","grantedAt"}`). 권한 판정·대상 지정에 쓰지 않으며 사용자 검색·전체 목록 API는 계속 없다. Y3부터 `GET /api/v1/admin/audit-logs`에 `ACCOUNT_WITHDRAWAL` action이 나타난다(§10.4).
- (X7 2026-12-11 DONE) 세부:
  - 역할 변경 요청의 `role`이 없거나 두 값 밖이면 `400 INVALID_REQUEST`(`errors[].field = role`). 경로 `userId` 형식 오류도 `400`. 바뀐 경우에만 대상의 `token_version`이 오르고(기존 토큰 401) 감사 1건이 남는다. `503 RESOURCE_BUSY`는 `Retry-After: 5`, 자동 재시도 없음.
  - `GET /api/v1/admin/admins`: `userId` 오름차순. `grantedAt`은 KST 초 단위이고 감사 기록이 없으면 `null`.
  - `GET /api/v1/admin/audit-logs`: `limit` 1~100(기본 50), `cursor`는 알림 목록과 같은 형식(틀리면 `400`, `errors[].field = cursor`). `detail`은 JSON 객체 또는 `null`, `createdAt`은 KST 초 단위. 감사 수정·삭제 API는 없다.
  - 감사 `detail.requestId`는 서버가 만든 요청 ID일 때만 있다(헤더 없음·형식 불일치로 생성된 값, 응답 `X-Request-Id`와 같음). 클라이언트가 보낸 `X-Request-Id`는 응답 헤더·`traceId`로는 그대로 돌아오지만 감사 기록에는 남지 않는다(SPEC §10.5 X7 구현 C, 2026-12-11 보안 보완).
  - `GET /api/v1/admin/ops/summary`: 상태별 건수는 0건도 키를 준다. `serviceMode`는 X9 전까지 항상 `OFF`였다(SPEC §10.5 X7 구현 A). X9(2026-12-13)부터 실제 판정 상태 `ON`·`OFF`·`UNKNOWN`을 준다.
### 9.4 공지·점검 (X8·X9)
| 메서드·경로 | 인증 | 요청 → 응답 |
|---|---|---|
| `GET /api/v1/notices` | 없음 | 커서 → `{"pinned":[…],"items":[…],"nextCursor","hasNext"}`. `pinned`는 첫 페이지(커서 없음)에만 있고 그 밖 페이지는 `[]` |
| `GET /api/v1/notices/{id}` | 없음 | `{"id","title","body","pinned","publishedAt","publishStartsAt","publishEndsAt","updatedAt"}`. 노출 조건 밖이면 `404` |
| `GET /api/v1/admin/notices` | 관리자 | 초안·게시·기간 밖 공지를 모두 포함한 커서 목록(소프트 삭제된 공지는 제외) |
| `POST /api/v1/admin/notices` | 관리자 | `{"title","body","pinned","publishStartsAt","publishEndsAt"}` → `201`, 상태 `DRAFT`, `ETag` |
| `GET·PUT·DELETE /api/v1/admin/notices/{id}` | 관리자 | PUT은 위 필드 전체 교체, DELETE는 소프트 삭제 `204`. PUT·DELETE `If-Match` 필수 |
| `POST /api/v1/admin/notices/{id}/publish`·`/unpublish` | 관리자 | `If-Match` 필수 → `200` + 새 `ETag`. 고정 공지 게시로 게시 중 고정이 6개가 되면 `409 NOTICE_PIN_LIMIT_EXCEEDED` |
| `GET /api/v1/maintenance` | 없음 | `{"current":[…],"upcoming":[…]}` (`SCHEDULED`이고 아직 끝나지 않은 점검 안내, 차단과 무관) |
| `GET·POST /api/v1/admin/maintenance-windows`, `GET·PUT /api/v1/admin/maintenance-windows/{id}`, `POST …/{id}/cancel` | 관리자 | 등록·수정(`If-Match`)·취소. 시작·종료 예정 시각은 종료 > 시작 |
| `GET /api/v1/service-status` | 없음 | `200 {"mode":"ON"\|"OFF"\|"UNKNOWN","message","expectedEndAt","checkedAt"}`. 조회 실패도 `200`에 `UNKNOWN`으로 구분. `checkedAt`은 마지막 정상 조회 시각(없으면 `null`). 캐시 3초, 정상값 최대 30초 사용(SPEC §10.7 Q4) |
| `GET /api/v1/admin/service-mode` | 관리자 | `{"enabled","message","expectedEndAt","updatedAt"}` + `ETag` |
| `PUT /api/v1/admin/service-mode` | 관리자 | `{"enabled","message","expectedEndAt"}`, `If-Match` 필수 → `200` + 새 `ETag` |
- 공지 커서는 `(sortAt, id)` 내림차순이며 스냅샷 일관성을 보장하지 않는다(SPEC §10.6). 클라이언트는 `id`로 중복을 지운다.
- 고정 최대 5개(Q5 확정): 셈 대상은 삭제되지 않은 `PUBLISHED` 고정 공지(게시 기간 무관, `DRAFT` 제외). `PUBLISHED` 공지를 고정으로 PUT하거나 고정 공지를 publish해 6개가 되면 `409 NOTICE_PIN_LIMIT_EXCEEDED`(변경 없음). 기존 고정은 자동 해제하지 않는다.
- 점검 안내 제목 1~100자·본문 1~2,000자(Q6 확정), 넘으면 `400 INVALID_REQUEST`.
- 점검 중(`ON`·`UNKNOWN`)에도 `GET /api/v1/categories`(§4.5, 인증 불필요, 표준 카테고리 읽기 전용)는 허용한다(Q8 확정).
- 공지·점검 문구는 일반 텍스트이고 프론트엔드에서 `v-html`로 출력하지 않는다.
- (X8 2026-12-11 DONE·로컬 커밋, SPEC §10.6 "X8 구현" D1~D7) 공지 세부:
  - 공개 2개는 `SecurityConfig`에 GET 두 경로만 공개한다(다른 메서드는 401). 관리자 7개는 기존 `/api/v1/admin/**` `ROLE_ADMIN` 규칙이고, 변경 트랜잭션 안에서 행위자 역할을 다시 확인해 아니면 `403 FORBIDDEN`이다.
  - 공개 목록: `limit` 1~100(기본 50), `cursor`는 `base64url({"k":["<sortAt UTC>", id]})`(틀리면 `400`, `field = cursor`). `pinned`는 첫 페이지에만 있고 노출 중인 고정 공지(최대 5개)이며 `items`에는 고정 공지가 없다. 항목 모양은 상세와 같다. 시각은 KST 초 단위.
  - 관리자 목록: 초안·게시·기간 밖 포함, 삭제 제외, `id` 내림차순, `cursor = base64url({"k":[id]})`. 항목·상세·변경 응답 `{"id","title","body","status","pinned","publishedAt","publishStartsAt","publishEndsAt","createdBy","updatedBy","createdAt","updatedAt","version"}` + `ETag`(`"<version>"`).
  - 요청 본문 `NoticeRequest`는 엄격 DTO(알 수 없는 필드 `400`). `title`·`body` 필수(공백만 `400`, 코드 포인트 길이), `pinned` 생략·null은 false, 시각은 오프셋 포함 ISO-8601(초 미만 버림, 종료 > 시작, 연도 1970~9999). PUT은 전체 교체다.
  - no-op(같은 값 PUT, 게시 중 publish, 초안 unpublish)은 `200`과 같은 `ETag`이고 아무것도 바뀌지 않는다. 이미 삭제된 공지의 DELETE는 버전과 관계없이 `204`(If-Match 누락은 `400`), 그 밖 요청은 `404`.
  - 공지 생성·수정·게시·게시 취소·삭제의 감사 `detail`에는 제목·본문·기간 원문이 없다(SPEC §10.6 D3). `requestId`는 서버 생성 값만.
  - (X7 보완, D7) `PUT /api/v1/admin/users/{userId}/role`도 엄격 DTO다: 알 수 없는 필드는 `400 INVALID_REQUEST`(`errors[].reason = unknown or not allowed field`), 아무것도 바뀌지 않는다.
- (X9 2026-12-13 DONE·로컬 커밋, SPEC §10.7 "X9 구현" E1~E9) 점검 세부:
  - 공개 2개(`GET /api/v1/maintenance`·`GET /api/v1/service-status`)는 GET만 공개한다. 관리자 7개(점검 모드 GET·PUT, 점검 안내 목록·생성·상세·수정·취소)는 `/api/v1/admin/**` `ROLE_ADMIN` 규칙이고, 변경 트랜잭션 안에서 `ROLE_CHANGE` 공유 잠금 뒤 행위자 역할을 다시 확인해 아니면 `403 FORBIDDEN`이다.
  - `GET /api/v1/service-status`: `{"mode","message","expectedEndAt","checkedAt"}`. `message`·`expectedEndAt`은 `ON`일 때만, `OFF`·`UNKNOWN`은 `null`. 시각은 `+09:00` 초 단위.
  - `GET·PUT /api/v1/admin/service-mode`: 응답 `{"enabled","message","expectedEndAt","updatedAt"}` + `ETag`. PUT은 `ServiceModeRequest`(엄격 DTO, `enabled` 필수) 전체 교체, `If-Match` 필수(누락 `400`, 불일치 `409 CONCURRENT_MODIFICATION`). 같은 값은 no-op `200`(같은 `ETag`, 감사 없음). `message` 1~500 코드 포인트(공백만·NUL·서로게이트 `400`), `expectedEndAt` 과거 허용·초 단위 버림.
  - 점검 안내: 요청 `MaintenanceWindowRequest`(엄격 DTO) `{"title","body","scheduledStartAt","scheduledEndAt"}`, 응답 `{"id","title","body","scheduledStartAt","scheduledEndAt","status","createdBy","updatedBy","createdAt","updatedAt","version"}` + `ETag`(목록은 `{"items","nextCursor","hasNext"}`). 생성 `201`(`SCHEDULED`). PUT·cancel은 `If-Match` 필수, 취소된 안내의 PUT은 `409 CONCURRENT_MODIFICATION`, 재취소는 `200` no-op. 목록 `limit` 1~100(기본 20), `cursor = base64url({"k":[id]})`(틀리면 `400`, `field = cursor`), `id` 내림차순. 삭제 API 없음.
  - `GET /api/v1/maintenance`: `current`(시작 ≤ 지금 < 종료)와 `upcoming`(시작 > 지금), 둘 다 `SCHEDULED`이고 시작 시각·id 순. 항목 `{"id","title","body","scheduledStartAt","scheduledEndAt"}`.
  - 점검 차단 응답: `ON` → `503 SERVICE_MAINTENANCE`(`expectedEndAt`이 미래면 `Retry-After` = 남은 초 올림·최대 86,400), `UNKNOWN` → `503 SERVICE_STATUS_UNAVAILABLE` + `Retry-After: 30`. 공통 오류 형식 그대로.
  - 감사 `detail`에 점검 문구·안내 제목·본문 원문은 없다. `requestId`는 서버 생성 값만.
### 9.5 소득 유형 필드 (X11·X12)
| 필드 (외부) | 저장 컬럼 | 타입 | 규칙 |
|---|---|---|---|
| `payCycle` | `pay_cycle` | enum | `MONTHLY`·`BIWEEKLY`·`WEEKLY`·`DAILY`·`NONE`(X11)·`IRREGULAR`(X12) |
| `workDays` | `work_days` | 문자열 배열 | `DAILY`만 필수. `"MON"`~`"SUN"`, 1~7개, 중복·빈 배열 `400`. 응답은 월→일 순서. 다른 유형에서 null이 아닌 값 `400` |
| `expectedMonthlyIncome` | `expected_monthly_income` | 정수(원) 또는 null | `IRREGULAR`만 선택 입력, 0 ~ 999,999,999,999. null = 미입력, 0 = 0원 명시. 다른 유형에서 null이 아닌 값 `400` |
| `budgetBasis` (알림 payload) | `budget_basis` | enum | `CONFIRMED`·`EXPECTED_INCOME`, 없으면 `CONFIRMED` |
| `incomeBasis` (§5.2) | — | enum | 항상 `CONFIRMED` |
| `expectedNetCashflow` (§5.2) | — | 정수(원) 또는 null | 예상 월평균 − 장기 월 지출, 예상값이 null이면 null |
- 유형별 필수·NULL 필드, `payAmount = 0` 조건, 환산식·역산식은 SPEC §10.9 표가 기준이다. `MONTHLY`·`BIWEEKLY` 요청·응답·오류는 바뀌지 않는다.
- (X11 구현 2026-12-14) `workDays` 오류: DAILY에서 생략·null → `REQUIRED`(reason `must not be null when payCycle is DAILY`), 빈 배열·중복·소문자·목록 밖 값 → reason `must be 1 to 7 distinct values of MON, TUE, WED, THU, FRI, SAT, SUN`, 배열이 아니거나 문자열이 아닌 요소(null·숫자·객체) → 형식 오류(reason `invalid value`), 다른 유형에서 값이 있으면 reason `must be null when payCycle is {유형}`. `NONE`의 0이 아닌 `payAmount` → reason `must be 0 when payCycle is NONE`. 이름 매핑 `work_days` ↔ `workDays`.
- (X11) 소득 시뮬레이션은 현재 유형만 다룬다. 현재 `NONE`이고 `requestedMonthlyIncome > 0`이면 `400`(`field = payCycle`, reason `must be provided when current payCycle is NONE and requestedMonthlyIncome is greater than 0`, 문구 "정기 소득 유형을 먼저 등록해 주세요."). 이 오류는 X11에서 프로필의 소득 유형을 먼저 등록하라는 뜻이며, 아래 전환 필드는 X12이고 X11에서는 알 수 없는 필드(`400`)다. P7 화면은 존재하지 않는 요청 필드 입력을 안내하지 않는다. X12에서 이 reason·`field` 계약을 다시 검토한다.
- 소득 시뮬레이션(§5.4) 추가 필드의 오류 (X12, 2026-12-14 구현): 현재 유형이 `NONE`·`IRREGULAR`인데 `requestedMonthlyIncome > 0`이고 `payCycle`이 없으면 `400`(`field = payCycle`, reason `NONE`은 기존 그대로, `IRREGULAR`은 `must be provided when current payCycle is IRREGULAR and requestedMonthlyIncome is greater than 0`, 문구는 둘 다 "변경할 소득 유형을 함께 입력해 주세요." — X11 문구에서의 의도적 변경), 대상 `NONE`인데 `requestedMonthlyIncome > 0`이면 `400`(`field = requestedMonthlyIncome`, reason `must be 0 when payCycle is NONE`).
- (X12 구현 2026-12-14) `IRREGULAR`: `payAmount` 0이 아니면 reason `must be 0 when payCycle is IRREGULAR`, 일정 필드에 값이 있으면 reason `must be null when payCycle is IRREGULAR`. `expectedMonthlyIncome` 오류: 프로필 범위 reason `must be greater than or equal to 0`·`must be less than or equal to 999999999999`, 런웨이 가정 형식·범위 reason `must be an integer between 0 and 999999999999`, 다른 유형에서 null이 아닌 값 reason `must be null when payCycle is {유형}`(비워야 할 필드 중 마지막 순서). 런웨이 가정의 상속 규칙(V6): `IRREGULAR` 유지 + 생략 → 저장값, 명시 null → 미입력, `IRREGULAR`로 전환 → 보낸 값만, 다른 유형으로 전환 → 물려받지 않음. 소득 시뮬레이션의 "N = C이면 회당 금액 유지"는 같은 유형·같은 실제 지급 일정일 때만 적용한다(SPEC §10.9 X12 구현).
- 새 이름 매핑(§8.1에 구현 때 추가): `work_days` ↔ `workDays`, `expected_monthly_income` ↔ `expectedMonthlyIncome`, `budget_basis` ↔ `budgetBasis`, `email_verified_at` → `emailVerified`(boolean으로 변환), `token_version` → JWT `ver`.
## 10. PY 계정 프로필·회원 탈퇴 API (2026-12-16 Y0 최종 명세, **Y1 DONE, Y2 DONE, Y3 DONE(2026-12-16 로컬 커밋 `feat: PY Y3 회원 탈퇴 및 탈퇴 경쟁 검증 (DONE)`, 해시는 `git log`), Y4 DONE(2026-12-17 로컬 커밋 `test: PY Y4 통합 회귀·수동 검증 및 오류 문구 최종 확정 (DONE)`, 해시는 `git log`)**)
> 정책은 SPEC §11, DB는 SCHEMA §13, 상세 설계는 `docs/design/PY_ACCOUNT_PROFILE_WITHDRAWAL_DESIGN.md`(v3). 새 요청 DTO는 엄격 DTO(§1.5 F7). 새 오류 코드는 없다. 판정 순서 401 → 503 → 403 → 404 → 요청 제한·입력·업무.
> 선택 정보(SPEC §11.1): 회원가입 필수 입력은 이메일·비밀번호 그대로이고 닉네임·프로필 사진은 선택이다. 닉네임·사진 등록 여부는 금융 서비스 이용 조건(이메일 인증 게이트 등)과 무관하다. 닉네임이 `NULL`이면 계정 메뉴는 이메일을, 사진이 `NULL`이면 기본 사용자 아이콘을 표시하며 기본 아이콘은 프론트엔드가 처리한다(서버는 기본 이미지를 저장·제공하지 않는다). 사진 등록·변경은 이메일 인증 완료 후에만 가능하다.
### 10.1 `profile_version`·ETag
> **Y1 구현 (Y1 DONE(2026-12-16 로컬 커밋 `feat: PY Y1 닉네임 및 내 정보 수정 API 구현 (DONE)`, 해시는 `git log`)):** `GET /api/v1/me`는 기존 필드(`userId`·`email`·`createdAt`·`role`·`emailVerified`)에 `nickname`(문자열\|`null`, 항상 포함)과 `ETag: "<profileVersion>"`만 더했다. `hasProfileImage`·`profileImageUpdatedAt`은 Y2에서 더한다. 회원가입 `201` 응답은 기존 3개 필드 그대로이고 `profileVersion`은 응답 본문에 나가지 않는다(가입 직후 `"0"`, 가입 때 닉네임을 넣어도 `"0"`). `If-Match` 형식 규칙은 기존 `EntityTags` 그대로(`"3"`·`3`·`W/"3"` 허용). `PATCH /api/v1/me`는 판정 순서 401 → 503(점검) → `If-Match` 400 → 본문 400 → 잠금·버전(409·503 `RESOURCE_BUSY`)이며, 지원하지 않는 필드는 `unknown or not allowed field`, 본문이 객체가 아니면 `body`·`must be a JSON object`다.
- `GET /api/v1/me`가 `ETag: "<profileVersion>"`과 추가 필드 `nickname`(문자열\|`null`)·`hasProfileImage`(boolean)·`profileImageUpdatedAt`(KST 초\|`null`)을 준다(기존 필드 불변).
- `PATCH /api/v1/me`, `PUT`·`DELETE /api/v1/me/profile-image`는 `If-Match` 필수: 누락·형식 오류 `400 INVALID_REQUEST`(기존 문구), 불일치 `409 CONCURRENT_MODIFICATION`(기존 문구). no-op도 먼저 검사하고, 성공 응답은 새 `ETag`(no-op은 같은 값). 가입 직후 `profileVersion = 0`.
### 10.2 닉네임 — `PATCH /api/v1/me` (Y1, 이메일 인증 예외, 점검 중 차단)
- 처리 순서: 문자열 또는 `null` → NFC → 앞뒤 공백 제거 → 빈 값이면 `NULL` → 내부 공백 → 길이 2~12(코드 포인트) → 허용 문자(한글 완성형·ASCII 영문·숫자·`_`·`-`) → 예약어 9개(SPEC §11.2: `관리자`, `운영자`, `시스템`, `핀스코프`, `FinScope`, `admin`, `administrator`, `system`, `operator`).
- 입력: 필드 누락 `400`(`must be present`), `null`·빈 문자열 → 비우기. 성공 `200` + `GET /api/v1/me` 본문 + 새 `ETag`. 정규화 결과가 기존과 같으면 no-op.
- `errors[]`(`field = nickname`):

  | reason | 문구 |
  |---|---|
  | `must be present` | 변경할 닉네임을 입력해 주세요. (2026-12-17 PY Y4 최종 문구) |
  | `must be a string` | 닉네임을 올바른 형식으로 입력해 주세요. (2026-12-17 PY Y4 최종 문구) |
  | `must not contain spaces` | 닉네임 중간에는 공백을 사용할 수 없습니다. |
  | `must be between 2 and 12 characters` | 닉네임은 2~12자로 입력해 주세요. |
  | `must contain only Korean, letters, digits, '_' or '-'` | 닉네임에는 한글, 영문, 숫자, 밑줄(_), 하이픈(-)만 사용할 수 있습니다. (2026-12-17 PY Y4 최종 문구) |
  | `is reserved` | 사용할 수 없는 닉네임입니다. 다른 닉네임을 입력해 주세요. |
- 오류: `400`, `401`, `409`, 점검 `503`, `503 RESOURCE_BUSY`(`Retry-After: 5`).
### 10.3 프로필 사진 (Y2)
> **Y2 DONE(2026-12-16 로컬 커밋 `feat: PY Y2 프로필 사진 등록·변경·삭제 및 고아 파일 정리 (DONE)`, 해시는 `git log`).** `GET /api/v1/me`에 `hasProfileImage`(boolean)·`profileImageUpdatedAt`(KST 오프셋·초 단위 문자열\|`null`, 항상 포함)을 더했다. 회원가입 `201`은 3필드 그대로. 사진 변경·삭제는 닉네임과 같은 `profile_version`(`ETag`)을 올리므로 서로의 이전 ETag는 `409`다. 사진이 없을 때 `DELETE`는 `If-Match`를 먼저 확인한 뒤 no-op(버전 그대로). `Content-Length`가 없는(청크) 요청은 사전 거부 대상이 아니며 해석 뒤 크기 검사(`413`)와 기존 멀티파트 상한(10MB)이 막는다. 멀티파트 상한 초과(`MaxUploadSizeExceeded`)도 사진 경로에서는 사진 문구 `413`이다(CSV 문구 그대로). 사진 경로에 사용자 id가 없고 관리자용 사진 조회 경로도 없다. Y2 보완 A안(2026-12-16)은 고아 정리 자동 실행 설정(`app.profile-image.cleanup.enabled`, 기본 false)만 추가했고 API 계약·오류 문구는 바뀌지 않았다(SPEC §11.3).
| 메서드·경로 | 이메일 인증 | 요청 → 응답 | 주요 오류 |
|---|---|---|---|
| `GET /api/v1/me/profile-image` | 예외 | → `200 image/jpeg`(256×256), 미등록 `204` | `401`, 점검 `503`, 키는 있는데 파일 없음·읽기 실패 `500` |
| `PUT /api/v1/me/profile-image` | 필요 | `If-Match` + `multipart/form-data` 파트 `file`(JPEG·PNG, 2MB, 64~4096px) → `200` 내 정보 본문 + 새 `ETag` | `401`, 점검 `503`, `403 EMAIL_NOT_VERIFIED`, `429`(사용자 1시간 10회, `Retry-After`), `413 FILE_TOO_LARGE`, `400`(`If-Match`·`file`), `409`, `503 RESOURCE_BUSY` |
| `DELETE /api/v1/me/profile-image` | 예외 | `If-Match` → `200` 내 정보 본문 + `ETag`(미등록이면 no-op) | `401`, 점검 `503`, `400`, `409`, `503 RESOURCE_BUSY` |
- `PUT` 순서: 인증 → 점검 → 이메일 인증 → 사전 검사 필터(요청 제한 1 증가, `Content-Length` > 2MB + 64KiB면 본문 없이 `413`) → 멀티파트 해석 → `If-Match` → 크기(2MB 정확히 허용) → 시그니처 → 헤더 해상도(디코딩 전) → 디코딩·재인코딩. 요청 제한은 성공·실패와 관계없이 시도 수다.
- `file` 오류: `must not be empty` "사진 파일을 선택해 주세요." / `must be a JPEG or PNG image` "JPG, JPEG 또는 PNG 형식의 이미지 파일을 선택해 주세요." / `must be between 64x64 and 4096x4096 pixels` "지원하지 않는 이미지 크기입니다. 다른 이미지를 선택해 주세요." / `could not be read as an image` "사진을 읽을 수 없습니다. 다른 사진을 선택해 주세요." 2MB 초과 `413` "2MB 이하의 이미지 파일을 선택해 주세요."(2026-12-17 PY Y4 최종 사진 문구 3건, 사진 업로드에만 적용·CSV 용량 문구 그대로)
- 응답 헤더(`200`): `Content-Type: image/jpeg`, `X-Content-Type-Options: nosniff`, `Content-Disposition: inline; filename="profile.jpg"`, `Cache-Control: no-store`(`204`도 `no-store`). 저장 키·경로·원본 파일명은 어떤 응답에도 없다.
- Vue: axios `responseType: 'blob'` → `URL.createObjectURL`, `profileImageUpdatedAt`이 바뀔 때만 다시 받고 변경·삭제·로그아웃·탈퇴·401 때 `revokeObjectURL`. `200` 외에는 기본 아이콘.
### 10.4 회원 탈퇴 — `POST /api/v1/me/withdrawal` (Y3, 이메일 인증 예외, 점검 중 차단)
- 요청 `{"currentPassword":"…"}`(필수만 검사) → `204`. `Idempotency-Key`는 받지 않는다.
- 오류: `401`(토큰 무효, 이미 탈퇴, 기존 JWT 재사용·재전송, 처리 중 `token_version` 변경), 점검 `503`, `400 INVALID_REQUEST`(`currentPassword` 누락 "현재 비밀번호를 입력해 주세요."·알 수 없는 필드), `429 TOO_MANY_REQUESTS`(사용자 15분 불일치 5회, 비밀번호 변경·현재 비밀번호 확인(§10.6)과 같은 카운터 공유, `Retry-After`), `400 CURRENT_PASSWORD_MISMATCH`(문구 "현재 비밀번호와 일치하지 않습니다. 다시 입력해 주세요."), `409 CONCURRENT_MODIFICATION`(방어), `409 LAST_ADMIN_REQUIRED`("관리자는 최소 1명 필요합니다. 다른 사용자에게 관리자 권한을 부여한 후 탈퇴해 주세요."), `503 RESOURCE_BUSY`(`Retry-After: 5`).
- 성공 시 감사 `ACCOUNT_WITHDRAWAL` 1건(`actorUserId = null`, `targetType = USER`, `targetId` = 삭제된 id, `detail` = `source`·`role`·`userCreatedAt`·서버 생성 `requestId`). 실패한 요청은 감사가 없다.
- 탈퇴와 겹친 같은 사용자의 진행 중 요청이 FK 위반으로 끝나면 `401`(SPEC §11.4 조건), 그 밖의 무결성 오류는 `500`.
- **결과 판정 (2026-12-18 P7-B A9 사용자 승인으로 정정)**: 탈퇴 성공은 이 요청의 `204`뿐이다. 이 요청의 `401`은 인증 실패(토큰 무효·이미 무효화된 토큰 등)이며 탈퇴 완료로 처리하지 않는다. `204`를 받은 뒤 기존 JWT로 다른 보호 API를 부를 때의 `401`은 정상적인 토큰 무효화다. 네트워크 오류·응답 유실·이후 로그인 실패만으로 탈퇴를 확정하지 않는다(응답을 못 받았으면 다시 로그인해 확인하도록 안내). `204` 뒤 프론트는 토큰·캐시·Object URL을 정리한다. 백엔드 탈퇴 구현·데이터 삭제·보안 정책은 바꾸지 않았다. 탈퇴 안내 메일은 없다.
### 10.5 접근 정책 (Y3 완료 시 운영 엔드포인트 50 → 55)
> **Y3 실제 (2026-12-16, Y3 DONE(2026-12-16 로컬 커밋 `feat: PY Y3 회원 탈퇴 및 탈퇴 경쟁 검증 (DONE)`, 해시는 `git log`)):** 운영 엔드포인트 54 → 55. "이메일 인증 예외 + 점검 차단" 3 → 4(`POST /api/v1/me/withdrawal`), 점검 시 인증 요청 차단 21 → 22, `SecurityConfig` 이메일 인증 예외 6 → 7. PUBLIC 11·JWT 3·JWT_SPECIAL 1·EMAIL_VERIFIED 18·ADMIN 18 그대로(`EndpointAccessPolicyIntegrationTest`).
> **Y2 실제 (Y2 DONE 2026-12-16):** 운영 엔드포인트 51 → 54. "이메일 인증 예외 + 점검 차단" 1 → 3(`GET`·`DELETE /api/v1/me/profile-image`), EMAIL_VERIFIED 17 → 18(`PUT /api/v1/me/profile-image`, 금융 17개 + 사진 등록), PUBLIC 11·JWT 3·JWT_SPECIAL 1·ADMIN 18 그대로, 점검 시 인증 요청 차단 18 → 21.
> **Y1 실제 (Y1 DONE 2026-12-16):** 운영 엔드포인트 50 → 51. 신규 분류 "이메일 인증 예외 + 점검 차단" 1개(`PATCH /api/v1/me`), PUBLIC 11·JWT 3·JWT_SPECIAL 1·EMAIL_VERIFIED 17·ADMIN 18 그대로. 아래 표의 "Y3 후" 값은 Y2·Y3 목표다.
| 분류 | 현재 | Y3 후 | 추가된 엔드포인트 |
|---|---|---|---|
| PUBLIC | 11 | 11 | — |
| JWT(이메일 인증 예외 + 점검 허용) | 3 | 3 | — |
| JWT(이메일 인증 예외 + 점검 차단, 신규 분류) | — | 4 | `PATCH /api/v1/me`, `GET`·`DELETE /api/v1/me/profile-image`, `POST /api/v1/me/withdrawal` |
| JWT_SPECIAL | 1 | 1 | — |
| EMAIL_VERIFIED | 17 | 18 | `PUT /api/v1/me/profile-image` |
| ADMIN | 18 | 18 | — |
- (2026-12-24 P7-9 보완) `POST /api/v1/me/password-verification` 추가: 운영 엔드포인트 58 → 59(55 → 58은 P7-B), "이메일 인증 예외 + 점검 차단" 4 → 5, 점검 시 인증 요청 차단 25 → 26, 이메일 인증 예외 7 → 8. 나머지 분류는 그대로다(`EndpointAccessPolicyIntegrationTest`).
- (2026-12-26 P7-10 보완) `GET /api/v1/admin/users/{userId}` 추가: 운영 엔드포인트 59 → 60, ADMIN 18 → 19. 나머지 분류는 그대로다.
- (2026-12-28 P7-11B) `POST /api/v1/auth/password-reset/verification` 추가: 운영 엔드포인트 60 → 61, PUBLIC 11 → 12. 나머지 분류는 그대로다.
- 변경: `POST /api/v1/auth/signup`(요청 필드), `GET /api/v1/me`·`GET /api/v1/admin/admins`(응답 필드·헤더).
- 이름 매핑(§8.1에 구현 때 추가): `nickname` ↔ `nickname`, `profile_version` → `ETag`, `profile_image_key` → 외부 노출 없음(`hasProfileImage`), `profile_image_updated_at` ↔ `profileImageUpdatedAt`.
### 10.6 현재 비밀번호 확인 — `POST /api/v1/me/password-verification` (2026-12-24 P7-9 보완, 이메일 인증 예외, 점검 중 차단)
- 요청 `{"currentPassword":"…"}`(필수만 검사, trim 없음, 알 수 없는 필드 거부) → 일치 `204`(본문 없음). 대상은 JWT의 본인뿐이다.
- 오류: `401`(토큰 무효·탈퇴한 계정), 점검 `503`, `400 INVALID_REQUEST`(`currentPassword` 누락 "현재 비밀번호를 입력해 주세요."·알 수 없는 필드), `400 CURRENT_PASSWORD_MISMATCH`("현재 비밀번호와 일치하지 않습니다. 다시 입력해 주세요."), `429 TOO_MANY_REQUESTS`(`Retry-After`).
- `429`는 둘 중 하나다. ① 확인 시도 사용자별 15분 10회(결과와 관계없이 셈) ② 현재 비밀번호 불일치 사용자별 15분 5회(비밀번호 변경·탈퇴와 합산). 넘으면 비밀번호를 비교하지 않는다.
- DB·토큰·세션·감사 기록·파일을 바꾸지 않는다. `204`는 탈퇴 권한이 아니며 탈퇴 요청(§10.4)은 비밀번호를 포함한 모든 조건을 다시 확인한다.
- Vue: 탈퇴 창의 [다음]에서만 부른다. 연결 오류·`5xx`는 "확인하지 못함"이고 탈퇴 결과 불명이 아니다. 자동으로 다시 보내지 않는다.

## 11. 현재 API 전체 목록 (2026-12-29 P8-F, 코드 대조)
> 운영 엔드포인트 61개를 실제 코드와 맞춘 목록이다. 경로·메서드는 실행 중인 서버의 OpenAPI, 권한은 `EndpointAccessPolicyIntegrationTest`의 61개 분류, 오류 코드는 컨트롤러와 서비스가 던지는 `ErrorCode`를 근거로 했다. 요청·응답 필드는 "설명" 열의 절에 있다. 앞 절의 단계별 개수(50, 55, 58, 60개 등)는 당시 기록이고 지금 개수는 이 절이 기준이다.
### 11.1 여러 API에 공통인 상태 코드
표에는 아래 공통 코드를 다시 적지 않는다.

| 상태 | 코드 | 언제 |
|---|---|---|
| 400 | `INVALID_REQUEST` | 본문·쿼리·헤더 형식이 틀리거나 경로의 번호가 숫자가 아님. 받는 값이 없는 API에는 해당하지 않는다 |
| 401 | `UNAUTHORIZED` | 공개 API를 제외하고 토큰이 없거나 만료·위조·무효화됨. 로그인 실패는 `INVALID_CREDENTIALS`로 표에 적었다 |
| 403 | `EMAIL_NOT_VERIFIED` | "이메일 인증" 권한 API를 미인증 회원이 호출 |
| 403 | `FORBIDDEN` | 관리자 API를 일반 회원이 호출 |
| 404 | `RESOURCE_NOT_FOUND` | 없는 경로. 자료가 없거나 남의 자료인 경우는 표에 적었다 |
| 405, 415 | `INVALID_REQUEST` | 지원하지 않는 메서드, `Content-Type` |
| 503 | `SERVICE_MAINTENANCE`, `SERVICE_STATUS_UNAVAILABLE` | "점검 중 차단" API와 회원가입. 점검 중이거나 점검 상태를 확인하지 못함 |
| 500 | `INTERNAL_ERROR` | 예상하지 못한 오류. 내부 메시지는 응답에 넣지 않는다 |

### 11.2 권한별 목록

**공개 — 12개** 로그인 없이 호출한다. 토큰을 보내도 권한이 늘지 않는다.

| API | 성공 | API별 오류 | 설명 |
|---|---|---|---|
| `POST /api/v1/auth/login` | 200 | 400 `INVALID_REQUEST`, 401 `INVALID_CREDENTIALS`, 429 `TOO_MANY_REQUESTS` | §2.4 |
| `POST /api/v1/auth/signup` | 201 | 400 `INVALID_REQUEST`, 409 `EMAIL_ALREADY_EXISTS` | §2.4 |
| `GET /api/v1/categories` | 200 | — | §4.5 |
| `POST /api/v1/auth/email-verification/confirm` | 204 | 400 `INVALID_TOKEN`·`INVALID_REQUEST`, 429 `TOO_MANY_REQUESTS`, 503 `RESOURCE_BUSY` | §9.2 |
| `POST /api/v1/auth/password-reset/confirm` | 204 | 400 `INVALID_TOKEN`·`INVALID_REQUEST`, 429 `TOO_MANY_REQUESTS`, 503 `RESOURCE_BUSY` | §9.2 |
| `POST /api/v1/auth/password-reset/request` | 202 | 400 `INVALID_REQUEST`, 429 `TOO_MANY_REQUESTS` | §9.2 |
| `POST /api/v1/auth/password-reset/verification` | 204 | 400 `INVALID_TOKEN`·`INVALID_REQUEST`, 429 `TOO_MANY_REQUESTS` | §9.2 |
| `GET /api/v1/maintenance` | 200 | — | §9.4 |
| `GET /api/v1/notices` | 200 | 400 `INVALID_REQUEST` | §9.4 |
| `GET /api/v1/notices/{id}` | 200 | 400 `INVALID_REQUEST`, 404 `RESOURCE_NOT_FOUND` | §9.4 |
| `GET /api/v1/service-status` | 200 | — | §9.4 |
| `GET /api/health` | 200 | — | §11.3 |

**로그인, 이메일 인증 전에도 가능, 점검 중에도 가능 — 3개**

| API | 성공 | API별 오류 | 설명 |
|---|---|---|---|
| `GET /api/v1/me` | 200 | — | §2.4, 10.1 |
| `POST /api/v1/me/logout-all` | 204 | 503 `RESOURCE_BUSY` | §9.2 |
| `PUT /api/v1/me/password` | 204 | 400 `CURRENT_PASSWORD_MISMATCH`·`INVALID_REQUEST`, 409 `CONCURRENT_MODIFICATION`, 429 `TOO_MANY_REQUESTS`, 503 `RESOURCE_BUSY` | §9.2 |

**로그인, 이메일 인증 전에도 가능, 점검 중에도 가능(인증 메일 재요청) — 1개**

| API | 성공 | API별 오류 | 설명 |
|---|---|---|---|
| `POST /api/v1/auth/email-verification/request` | 202·204 | 429 `TOO_MANY_REQUESTS`, 503 `RESOURCE_BUSY` | §9.2 |

**로그인, 이메일 인증 전에도 가능, 점검 중 차단 — 5개**

| API | 성공 | API별 오류 | 설명 |
|---|---|---|---|
| `PATCH /api/v1/me` | 200 | 400 `INVALID_REQUEST`, 409 `CONCURRENT_MODIFICATION`, 503 `RESOURCE_BUSY` | §10.2 |
| `GET /api/v1/me/profile-image` | 200·204 | — | §10.3 |
| `DELETE /api/v1/me/profile-image` | 200 | 400 `INVALID_REQUEST`, 409 `CONCURRENT_MODIFICATION`, 503 `RESOURCE_BUSY` | §10.3 |
| `POST /api/v1/me/withdrawal` | 204 | 400 `CURRENT_PASSWORD_MISMATCH`·`INVALID_REQUEST`, 409 `LAST_ADMIN_REQUIRED`·`CONCURRENT_MODIFICATION`, 429 `TOO_MANY_REQUESTS`, 503 `RESOURCE_BUSY` | §10.4 |
| `POST /api/v1/me/password-verification` | 204 | 400 `CURRENT_PASSWORD_MISMATCH`·`INVALID_REQUEST`, 429 `TOO_MANY_REQUESTS` | §10.6 |

**로그인 + 이메일 인증, 점검 중 차단 — 21개** 자기 데이터만 다룬다.

| API | 성공 | API별 오류 | 설명 |
|---|---|---|---|
| `GET /api/v1/me/financial-profile` | 200 | 404 `RESOURCE_NOT_FOUND` | §3 |
| `PUT /api/v1/me/financial-profile` | 200·201 | 400 `INVALID_REQUEST`, 409 `CONCURRENT_MODIFICATION` | §3 |
| `POST /api/v1/me/imports` | 200·202 | 400 `INVALID_REQUEST`·`INVALID_FILE_FORMAT`, 409 `IMPORT_IN_PROGRESS`·`IDEMPOTENCY_KEY_REUSED`, 413 `FILE_TOO_LARGE` | §4.1 |
| `GET /api/v1/me/imports/{importId}` | 200 | 400 `INVALID_REQUEST`, 404 `RESOURCE_NOT_FOUND` | §4.2 |
| `GET /api/v1/me/imports` | 200 | 400 `INVALID_REQUEST` | §4.3 |
| `GET /api/v1/me/transactions` | 200 | 400 `INVALID_REQUEST` | §4.4 |
| `POST /api/v1/me/transactions` | 201 | 400 `INVALID_REQUEST`, 409 `IDEMPOTENCY_KEY_REUSED` | §4.4 |
| `GET /api/v1/me/transactions/{transactionId}` | 200 | 400 `INVALID_REQUEST`, 404 `RESOURCE_NOT_FOUND` | §4.4 |
| `PATCH /api/v1/me/transactions/{transactionId}` | 200 | 400 `INVALID_REQUEST`, 404 `RESOURCE_NOT_FOUND`, 409 `CONCURRENT_MODIFICATION`·`TRANSACTION_NOT_EDITABLE` | §4.4 |
| `DELETE /api/v1/me/transactions/{transactionId}` | 204 | 400 `INVALID_REQUEST`, 404 `RESOURCE_NOT_FOUND`, 409 `CONCURRENT_MODIFICATION`·`TRANSACTION_NOT_EDITABLE` | §4.4 |
| `PATCH /api/v1/me/transactions/{transactionId}/expense-type` | 200 | 400 `INVALID_REQUEST`, 404 `RESOURCE_NOT_FOUND`, 409 `CONCURRENT_MODIFICATION` | §4.4 |
| `GET /api/v1/me/forecast` | 200 | 409 `DATA_CHANGED`, 422 `PROFILE_REQUIRED`·`INSUFFICIENT_TRANSACTION_DATA`·`AMOUNT_OUT_OF_RANGE`, 503 `ANALYSIS_IN_PROGRESS` | §5.1 |
| `GET /api/v1/me/runway` | 200 | 409 `DATA_CHANGED`, 422 `PROFILE_REQUIRED`·`INSUFFICIENT_TRANSACTION_DATA`·`AMOUNT_OUT_OF_RANGE`, 503 `ANALYSIS_IN_PROGRESS` | §5.2 |
| `POST /api/v1/me/runway/simulations` | 200 | 400 `INVALID_REQUEST`, 409 `DATA_CHANGED`, 422 `PROFILE_REQUIRED`·`INSUFFICIENT_TRANSACTION_DATA`·`AMOUNT_OUT_OF_RANGE`, 503 `ANALYSIS_IN_PROGRESS` | §5.3 |
| `POST /api/v1/me/income-simulations` | 200 | 400 `INVALID_REQUEST`, 409 `DATA_CHANGED`, 422 `PROFILE_REQUIRED`·`INSUFFICIENT_TRANSACTION_DATA`·`AMOUNT_OUT_OF_RANGE`, 503 `ANALYSIS_IN_PROGRESS` | §5.4 |
| `GET /api/v1/me/spending/summary` | 200 | 400 `INVALID_REQUEST`, 422 `AMOUNT_OUT_OF_RANGE` | §5.6 |
| `GET /api/v1/me/spending/anomalies` | 200 | 400 `INVALID_REQUEST` | §5.7 |
| `GET /api/v1/me/budget/daily` | 200 | 409 `DATA_CHANGED`, 422 `PROFILE_REQUIRED`·`INSUFFICIENT_TRANSACTION_DATA`·`AMOUNT_OUT_OF_RANGE`, 503 `ANALYSIS_IN_PROGRESS` | §5.8 |
| `GET /api/v1/me/alerts` | 200 | 400 `INVALID_REQUEST` | §6 |
| `PATCH /api/v1/me/alerts/{alertId}/read` | 204 | 400 `INVALID_REQUEST`, 404 `RESOURCE_NOT_FOUND` | §6 |
| `PUT /api/v1/me/profile-image` | 200 | 400 `INVALID_REQUEST`, 409 `CONCURRENT_MODIFICATION`, 413 `FILE_TOO_LARGE`, 429 `TOO_MANY_REQUESTS`, 503 `RESOURCE_BUSY` | §10.3 |

**관리자(`ROLE_ADMIN`) — 19개** 점검 중에도 쓸 수 있다.

| API | 성공 | API별 오류 | 설명 |
|---|---|---|---|
| `GET /api/v1/admin/admins` | 200 | — | §9.3 |
| `GET /api/v1/admin/audit-logs` | 200 | 400 `INVALID_REQUEST` | §9.3 |
| `GET /api/v1/admin/ops/summary` | 200 | — | §9.3 |
| `GET /api/v1/admin/users/{userId}` | 200 | 400 `INVALID_REQUEST`, 404 `RESOURCE_NOT_FOUND`, 429 `TOO_MANY_REQUESTS` | §9.3 |
| `PUT /api/v1/admin/users/{userId}/role` | 200 | 400 `INVALID_REQUEST`·`TARGET_EMAIL_NOT_VERIFIED`, 404 `RESOURCE_NOT_FOUND`, 409 `LAST_ADMIN_REQUIRED`, 503 `RESOURCE_BUSY` | §9.3 |
| `GET /api/v1/admin/maintenance-windows` | 200 | 400 `INVALID_REQUEST` | §9.4 |
| `POST /api/v1/admin/maintenance-windows` | 201 | 400 `INVALID_REQUEST` | §9.4 |
| `GET /api/v1/admin/maintenance-windows/{id}` | 200 | 400 `INVALID_REQUEST`, 404 `RESOURCE_NOT_FOUND` | §9.4 |
| `PUT /api/v1/admin/maintenance-windows/{id}` | 200 | 400 `INVALID_REQUEST`, 404 `RESOURCE_NOT_FOUND`, 409 `CONCURRENT_MODIFICATION` | §9.4 |
| `POST /api/v1/admin/maintenance-windows/{id}/cancel` | 200 | 400 `INVALID_REQUEST`, 404 `RESOURCE_NOT_FOUND`, 409 `CONCURRENT_MODIFICATION` | §9.4 |
| `GET /api/v1/admin/notices` | 200 | 400 `INVALID_REQUEST` | §9.4 |
| `POST /api/v1/admin/notices` | 201 | 400 `INVALID_REQUEST` | §9.4 |
| `GET /api/v1/admin/notices/{id}` | 200 | 400 `INVALID_REQUEST`, 404 `RESOURCE_NOT_FOUND` | §9.4 |
| `PUT /api/v1/admin/notices/{id}` | 200 | 400 `INVALID_REQUEST`, 404 `RESOURCE_NOT_FOUND`, 409 `CONCURRENT_MODIFICATION`·`NOTICE_PIN_LIMIT_EXCEEDED` | §9.4 |
| `DELETE /api/v1/admin/notices/{id}` | 204 | 400 `INVALID_REQUEST`, 404 `RESOURCE_NOT_FOUND`, 409 `CONCURRENT_MODIFICATION` | §9.4 |
| `POST /api/v1/admin/notices/{id}/publish` | 200 | 400 `INVALID_REQUEST`, 404 `RESOURCE_NOT_FOUND`, 409 `CONCURRENT_MODIFICATION`·`NOTICE_PIN_LIMIT_EXCEEDED` | §9.4 |
| `POST /api/v1/admin/notices/{id}/unpublish` | 200 | 400 `INVALID_REQUEST`, 404 `RESOURCE_NOT_FOUND`, 409 `CONCURRENT_MODIFICATION` | §9.4 |
| `GET /api/v1/admin/service-mode` | 200 | — | §9.4 |
| `PUT /api/v1/admin/service-mode` | 200 | 400 `INVALID_REQUEST`, 409 `CONCURRENT_MODIFICATION` | §9.4 |

- 번호가 숫자가 아닌 경로와 형식이 틀린 거래 삭제 `If-Match`는 `400`이다. 회원가입과, `/api/v1/me` 아래에서 내 정보 조회·모든 기기 로그아웃·비밀번호 변경을 뺀 26개는 점검 중 `503`이다. 2026-12-29에 Swagger에도 빠진 설명을 채웠고 `MaintenanceOpenApiContractIntegrationTest`가 실제 차단 규칙과 비교한다.
- `503 ANALYTICS_UNAVAILABLE`은 코드에 정의돼 있지만 지금 구조에서는 나오지 않는다. 분석 서버가 멈추면 저장된 스냅샷이나 단순 평균으로 `200`을 주고, 앞 단계 분석이 끝나지 않았으면 `503 ANALYSIS_IN_PROGRESS`를 준다.
- `GET /api/v1/me/profile-image`의 `204`는 등록한 사진이 없다는 뜻이다.
- 비밀번호 재설정 요청은 가입 여부를 알리지 않도록 계정이 없거나 잠금 대기를 넘겨도 `202`다(§9.2).
### 11.3 `GET /api/health` — 서버 기동 확인 (인증 불필요)
- 요청 값은 없다. `200`과 `{"status":"ok"}`를 준다. DB나 분석 서버의 상태는 확인하지 않는다.
- `/api/v1` 아래가 아니며 화면에서는 쓰지 않는다. 분석 서버의 확인 주소는 내부 전용 `GET /internal/v1/health`(§7.5)다.
