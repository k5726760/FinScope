# P6-7c 실제 FastAPI 연동·금액 정합성·성능 검증 (2026-12-02)

승인 범위: 실제 FastAPI(loopback) 연동, P6 공개 API, G4 실제 Python 금액 정합성, 송신 트랜잭션 경계, 실제 장애·폴백, relay와 공개 API 동시 실행, 실제 Python 성능과 WireMock 대조. **테스트 코드만 추가**(운영 코드·설정·DB·의존성·기존 테스트 변경 없음). DB는 `soloproject_test`, 데이터는 합성 데이터뿐(실제 사용자 데이터·D1·P3 사본 미접근). 전체 회귀·verify는 다시 실행하지 않았다.

증거(저장소 밖, 영구 보관 보장 없음): `%TEMP%\p67d\` — `real2\`(중단 직전 실행: 3 PASS·1 FAIL), `real3\`·`real4\`(겹침 테스트 수정 재실행), `real5\`(최종 4/4), `perf2\`(성능 결과·요청 본문·Python 단독 시간), `selected-xml\`, 실행 로그. 이전 증거 `%TEMP%\p67b-full`·`%TEMP%\p67c`는 그대로.

## 1. 환경과 안전

- Git: main, HEAD `ff3ce29`, 추적 수정 12, 미추적 77 → 81(신규 테스트 3·보고서 1), 스테이징 0.
- 테스트 DB: `soloproject_test`/`soloproject_test`, 소유자, 슈퍼유저·DB 생성·역할 생성 없음, 개발 DB CONNECT 없음, `max_connections` 100·예약 3, Flyway V1~V6, outbox 인덱스 8, `p66a*` 0, 테스트 컨텍스트 캐시 `maxSize=8` 유지.
- Python 3.12.10, FastAPI 0.165.0, uvicorn 0.54.0, pydantic 2.14.4(`analytics/.venv`, 설치·변경 없음). 진입점 `app.main:app`, 인증 헤더 `X-Internal-Token`, 엔드포인트 `/internal/v1/classifications`·`/anomaly-detections`·`/forecasts`·`/health`.
- 실행: 테스트가 `python -m uvicorn app.main:app --host 127.0.0.1 --port <빈 포트> --log-level warning`으로 직접 띄움(실행마다 임의 토큰, 기존 `ANALYTICS_*` 환경 변수 제거, P5 `PipelineEndToEndMeasurement`와 같은 방식). 실제 포트: 55083(중단 직전), 58954·56923(겹침 재실행), 60540(최종 연동), 61270(성능). 기존 8000·8080 포트에 리스너 없음 확인. 끝나면 이 테스트가 띄운 프로세스와 자식만 종료(매번 `alive=false descendantsAlive=0`).
- Spring: 기존 테스트 프로필의 `@SpringBootTest` 내장 서버(`HttpApiTest`). 컨텍스트의 운영 `HttpAnalyticsClient`(운영 timeout 1s/3s·재시도 2회·대기 1s·서킷 20/50%/30s) 주소·토큰만 uvicorn으로 맞춤. bootRun·개발 프로필 미사용.

## 2. 신규 테스트 (모두 선택 실행, 클래스 단위 조건이라 비활성 때 컨텍스트·Python을 만들지 않음)

| 파일 | 역할 |
|---|---|
| `analysis/anomaly/RealAnalyticsSupport.java` | uvicorn 기동·정지·재시작, 컨텍스트의 `analyticsClient` 빈을 같은 인터페이스의 기록기로 감싸는 테스트 전용 `BeanPostProcessor`(호출을 그대로 넘김). 호출마다 송신 스레드·Spring 트랜잭션 상태(같은 스레드에서 `TransactionSynchronizationManager` 직접 읽음)·다른 세션 열린 트랜잭션 수·시간·결과·요청 크기·본문 표본 |
| `analysis/anomaly/P6RealAnalyticsIntegrationTest.java` (`P6_REAL_ANALYTICS=true`, 4건) | 실제 연동 검증 |
| `analysis/anomaly/P6RealAnalyticsMeasurement.java` (`P6_REAL_PERF=true`, 1건) | 성능 측정 |

비활성 확인: 변수 없이 실행 → 4건·1건 모두 SKIP, 컨텍스트 시작 0, Python 프로세스 0. 일반 실행의 의도적 SKIP은 11 → **16**(P5 6·P6 10).

## 3. 실제 연동 결과 (`P6RealAnalyticsIntegrationTest`, 최종 실행 4/4 PASS, 63.8초)

### 3.1 실제 파이프라인 + P6 공개 API (기대값은 테스트가 독립 계산)

- P5 시나리오 재사용: 가입·로그인(실제 JWT) → 프로필 → 수동 거래·같은 키 재전송 → CSV 업로드(실제 `ImportWorker`, A 2019-01-01~10-15 고정비 2종·매일 식료품·3일마다 식당·큰 식료품 2건, B 다른 금액) → **실제 CLASSIFY·ANOMALY·FORECAST**(운영 처리기·relay) → 수정·소프트 삭제·사용자 분류 확정·이웃 재분류·기준 기간 신규 거래 → 같은 결과 재처리. 사용자 A 407~408행, B 142행. 환불 거래는 이 시나리오에 없다.
- 실제 Python 결과를 단계마다 독립 기대값(카테고리 규칙·`FakeDetector.judge`·`ForecastOracle`·SPEC §3.F)과 비교: 분류·판정·스냅샷(예측·장기·고정비·일평균·이상 합계·관측 일수·수집 비율·낮은 신뢰·고정비 일정·세 버전)·Provider·알림이 모두 일치. 사용자 B의 데이터가 A에 섞이지 않음, 다른 사용자 거래·업로드 404, 같은 요청 재전송·같은 값 PUT은 버전·이벤트 불변, 같은 결과 재처리는 버전 불변·다음 단계 기록. 모든 이벤트 PUBLISHED(테스트가 상태를 직접 바꾸지 않음).
- 실제 HTTP 29회(CLASSIFY 7·ANOMALY 11·FORECAST 11), 송신 스레드 `Test worker`(relay를 테스트 스레드에서 실행), Spring 트랜잭션 활성 0, 다른 세션 열린 트랜잭션 0.
- 공개 API(사용자 A, 실제 Python):
  - `GET /forecast` 200 `ANALYTICS`, 예측 2,645,602·장기 2,623,955·고정비 1,452,600·변동 일평균 38,483.91·이상 합계 672,500·관측 일수·수집 비율·고정비 일정이 독립 기대값과 일치, `degraded=false`·`analysisIntegrity=OK`·`forecastRefreshFailed=false`·`fallbackReason=null`. 실제 HTTP 1회(요청 스레드 `http-nio`), 트랜잭션 없음.
  - `GET /runway` = SPEC §3.D를 그대로 옮긴 독립 일자별 계산(`simulate`)과 상태·`netCashflow`·시작일·부족/회복/소진일·최저 잔액·월말 잔액 60개·`runwayDays` 모두 일치: SUSTAINABLE, net +376,045, 최저 4,507,560.
  - `POST /runway/simulations {"currentBalance":300000}`: CASH_SHORTAGE, 부족 2019-10-20·회복 2019-10-25(25일 급여일), 최저 −192,439 — 독립 계산과 일치.
  - `POST /salary-simulations {"newMonthlyIncome":3500000,"targetSavings":100000}`: incomeDelta 500,000·deficitOffset 0·extraMonthly 400,000·extraDaily 12,903(400,000 ÷ 31 버림)·remaining 0·newStatus SUSTAINABLE — SPEC §3.E 직접 계산과 일치.
  - 네 조회 뒤 DB 전체 테이블 불변(조회 부작용 없음).
  - 알림: 실제 파이프라인이 만든 A의 알림 6건(이상 2·예산 초과 4)이 독립 기대값 집합과 같음, 읽음 204·반복 204·다른 사용자 404, `unreadOnly` 5건, B의 목록에 A 알림 없음. 알림 API는 Python 호출 0.
- 역할 구분: Python은 분류·판정·예측(월 지출·일평균·고정비 일정)만, 런웨이·급여 시뮬레이션은 Java 계산기. WireMock 기존 테스트는 Core 정합성 검증이고, 이번 결과가 실제 Python 분석 결과 검증이다.

### 3.2 G4 실제 Python 금액 정합성

- (a) 최대 입력 금액: 고정비 999,999,999,999원 × 3개월 + 변동비 999,999,999,999원 1건 + 일반 변동비 92일(96행). 실제 Python 응답·API = 독립 오라클: 예측 **1,336,956,904,924**, 장기 **1,330,842,767,536**, 고정비 999,999,999,999, 일평균 **10,869,577,578.22**(소수 2자리 문자열 그대로). Java→Python JSON 정수, Python 정수·Decimal 계산, Java BigDecimal/long, PostgreSQL BIGINT를 거쳐 값이 1원도 달라지지 않았다(2^31 초과·2^53 미만). 런웨이 DEPLETING, 최저 −78,695,489,571,675(독립 계산과 일치, 안전 정수 안). 요청 19,351바이트. DB 불변.
- (b) AGENTS §9.3 9,008건: 999,999,999,999원 × 9,008행을 **테스트 DB에 SQL로 직접 삽입**(API 경유 아님), 수집 30일. PostgreSQL 정확 합계 **9,007,999,999,990,992**(> 2^53 − 1 = 9,007,199,254,740,991). 기대 31일 예측 ⌈합 × 31 ÷ 30⌉ = 9,308,266,666,657,359. `GET /forecast`가 실제 Python에 1회 도달(1,816,742바이트, 92~125ms, **Python은 200으로 계산값을 돌려줌 — Python 쪽 범위 검사 없음**), Java 응답 범위 검사가 **422 `AMOUNT_OUT_OF_RANGE`**. 런웨이·런웨이 시뮬레이션·급여 시뮬레이션도 실제 Python 호출 뒤 422(호출 4회), DB 불변. 타임아웃·다른 오류를 422로 세지 않았다(호출 결과 OK 기록).

### 3.3 송신 트랜잭션 경계

- 방식: 감싼 클라이언트가 **실제 송신 스레드(동기 호출 = `HttpAnalyticsClient.send`를 실행할 스레드)에서 Spring 트랜잭션 상태를 직접** 읽는다(ThreadLocal 직접 계측, P6-7a의 스택 관찰과 다른 방식). 운영 클라이언트 안(재시도·서킷 안쪽, 소켓 입출력)은 감싸지 않았으므로 그 안쪽은 관찰 대상이 아니다. JDK HttpClient 내부 스레드는 관찰하지 않는다. P6-7a의 트랜잭션 프레임 판별 감도 미실행 한계는 그대로다.
- 결과: 연동 테스트의 모든 실제 호출(파이프라인 29·공개 API·relay·장애·겹침)과 성능 측정 A·C·D 구간의 모든 호출에서 트랜잭션 활성 0(성능 B 구간은 기록했지만 보고서에 따로 출력하지 않음). 순차 경로에서 다른 세션 열린 트랜잭션 0. 공개 예측의 응답 뒤 재확인·재계산·409 경로는 P6-7a에서 확인했고 이번 실제 연동에서는 버전 변경 재계산을 따로 만들지 않았다(④-c의 대기 해소는 실제 파이프라인).

### 3.4 실제 서버 장애·폴백·자연 복구

- 실제 FORECAST 단계로 스냅샷을 만든 뒤 **이 테스트가 띄운 uvicorn만 정지**. 요청마다 실제 연결 실패 2회(재시도 1회, 대기 1초) → 약 1.03~1.07초에 `SNAPSHOT` 200, `fallbackReason=ANALYTICS_OUTAGE`, `degraded=true`. 9번째 요청(실패 18건 + 앞선 성공 2건 = 20건)에서 서킷이 **자연히 OPEN**. OPEN 중 예측 13~21ms·HTTP 없음(`CircuitOpen`), 자기 분석 대기 사용자는 OPEN이어도 503 `ANALYSIS_IN_PROGRESS`. 폴백 조회 뒤 DB 불변.
- 같은 포트로 재시작 → 31초 대기(명시 전환 없음) → 다음 요청에서 **자연 HALF_OPEN** → 허용 3건 성공(ANALYTICS) → CLOSED. P6-7a의 명시 전환과 구분된다.
- 미검증: 실제 서버의 5xx·읽기 타임아웃(운영 앱에 장애용 엔드포인트를 추가하지 않음). 이 경로는 기존 WireMock 증거(P6-6·P6-7a)만 있다.

### 3.5 실제 relay와 공개 API 동시 실행

- relay = 운영 처리기로 만든 relay를 전용 스레드(`p67c-relay`)에서 실행(테스트 컨텍스트 스케줄러는 끔).
- (a) 다른 사용자 FORECAST, (b) 자기 FORECAST: barrier로 relay의 실제 HTTP와 공개 요청의 실제 HTTP를 함께 출발시켜 **두 실제 HTTP 구간이 겹침**(호출 시작·끝 시각으로 확인). 공개 예측 200 `ANALYTICS`, 이벤트 PUBLISHED 1회. barrier를 지난 뒤(둘 다 읽기 트랜잭션 종료) 다른 세션 중 `idle in transaction` 0 — 그 순간 보인 세션은 상대 스레드의 관찰 SELECT(`active`)뿐.
- (c) 자기 CLASSIFY를 relay가 처리 중(실제 HTTP 직전에 붙잡음, 이벤트 PROCESSING) → 공개 예측 503 `ANALYSIS_IN_PROGRESS`, 예측 HTTP 0 → 놓으면 **실제 CLASSIFY→ANOMALY→FORECAST 3건 처리로 대기 해소**(테스트가 상태를 바꾸지 않음) → 200 `ANALYTICS`. 다른 사용자 거래 수 불변.
- 실패와 수정(테스트 코드만): 첫 실행에서 (a)의 "다른 세션 열린 트랜잭션 0" 단정이 1로 실패 — barrier 앞 관찰 시점에 상대 작업자가 자기 읽기 트랜잭션 안에 있을 수 있어 송신 쪽 상태로 볼 수 없는 측정 설계 결함. barrier 뒤 관찰로 옮긴 재실행에서도 1 — 두 스레드가 동시에 관찰하며 상대의 관찰 SELECT 자체가 보임(상태 기록으로 확인). `idle in transaction`만 세도록 고쳐 통과. 운영 결함 아님. 실패 XML·로그 보존(`real2`·`real3`).

## 4. 성능 (`P6RealAnalyticsMeasurement`, 1회 실행 185.8초, Analytics 호출 1,373회·실패 0, 서킷 CLOSED 유지)

조건: 로컬 PC(8 논리 CPU, 측정 전 시스템 CPU 2~59%·가용 메모리 약 2.0GB, 다른 앱 실행 중, 종료하지 않음), 테스트 JVM 힙 512MB, Hikari 10, uvicorn 1개 프로세스(기본 워커 1), 합성 데이터(P6-6 분포 1천·1만·5만 사용자, relay 부하 100명 × 20건, outbox backlog 125,000행). 측정 중에는 호출마다 DB 관찰을 끄고(지연 방지) 송신 스레드 트랜잭션 상태만 기록(활성 0). p99는 표본 100개 이상에서만.

### 4.1 데이터 규모별 단일 예측 (실제 FastAPI, 준비 5회)

| 거래 | n | 결과 | API e2e p50 / p95 / max | Java→Python HTTP p50 / p95 | 요청 크기 | Python 단독(같은 본문, TestClient) p50 / p95 | Python CPU |
|---|---|---|---|---|---|---|---|
| 1,000 | 30 | 200 ANALYTICS 30 | 19 / 50 / 52 ms | 8 / 21 ms | 192,589 B (950건) | 8.7 / 10.5 ms | 250 ms |
| 10,000 | 30 | 200 ANALYTICS 30 | 79 / 111 / 116 ms | 52 / 81 ms | 1,935,287 B (9,500건) | 44.9 / 61.5 ms | 1,407 ms |
| 50,000 | 20 | 200 ANALYTICS 20 | 524 / 568 / 575 ms | 336 / 372 ms | 9,718,559 B (47,500건) | 251.4 / 293.9 ms | 5,563 ms |

- 50,000건도 읽기 제한 3초 안(타임아웃·폴백 0). Python 메모리(단계 끝 한 시점) 62 → 87MB.
- Python 단독 시간은 같은 본문을 앱 안에서(네트워크 없이) 처리한 값이며 검증·계산·직렬화를 포함한다. HTTP 왕복과의 차이(1만 약 7ms, 5만 약 85ms)를 "네트워크 비용"으로 확정하지 않는다(측정 방식이 다름).

### 4.2 같은 데이터·같은 Provider 경로: 실제 FastAPI vs WireMock 오라클 (n=20)

| 거래 | 실제 p50 / p95 | WireMock p50 / p95 |
|---|---|---|
| 10,000 | 77 / 97 ms | 58 / 75 ms |
| 50,000 | 504 / 572 ms | 293 / 389 ms |

- WireMock 대조군의 응답 계산(Java `ForecastOracle`)도 같은 JVM CPU를 쓴다(JVM CPU 2,312·4,421ms). 차이(1만 약 19ms, 5만 약 211ms)는 Python 처리·직렬화·전송을 포함한 대략적인 실제 Python 몫이다.
- 기존 P6-6b 재측정(WireMock, 5만 거래, 다른 데이터·다른 날) 단일 p50 67~83ms와 직접 비교하지 않는다(그 측정의 5만 사용자는 기준 기간 입력 규칙이 달라 요청 크기가 다르다). 같은 실행의 위 대조가 비교 기준이다.

### 4.3 1만 건 동시성 × relay 끔/켬 (2라운드, 모든 응답 200 ANALYTICS)

| 조건 | n | 200 p50 / p95 / p99 | API HTTP p50 | 처리량 | relay 구간 처리(HTTP) | Hikari 최대 | 시스템 CPU 평균 | Python CPU |
|---|---|---|---|---|---|---|---|---|
| 끔 c=1 | 30 | 76~82 / 95~99 | 47~57 | 12.3~12.4/s | — | 1 | 21~27% | 1.4 s |
| 끔 c=5 | 50 | 279~285 / 350~367 | 250~256 | 16.7~16.9/s | — | 2~3 | 31~35% | 2.5 s |
| 끔 c=10 | 100 | 610~622 / 671~680 / 700~764 | 578~588 | 15.8~16.1/s | — | 3~6 | 33~35% | 5.2 s |
| 켬 c=1 | 30 | 85~93 / 101~120 | 58~62 | 10.8~11.7/s | 50 (54~60) | 2 | 33~35% | 1.5 s |
| 켬 c=5 | 50 | 311~316 / 364 | 283~285 | 15.6~15.8/s | 40 (44) | 3 | 34~36% | 2.6 s |
| 켬 c=10 | 100 | 620~642 / 686~690 / 703~722 | 587~609 | 15.5~15.9/s | 40 (44) | 3~5 | 33~34% | 5.1~5.4 s |

- 동시성을 올려도 처리량이 약 16 req/s에서 멈추고 지연이 동시성에 비례해 늘며, 요청 지연의 대부분이 Python HTTP 구간이다(c=10 p50 610ms 중 HTTP 588ms). 시스템 CPU는 35% 안팎이고 Hikari 대기 0이므로, **uvicorn 단일 프로세스가 요청을 사실상 하나씩 처리하는 것이 이 조건의 주된 한계로 보인다**(동기 엔드포인트 스레드풀 + Python GIL 추정, 내부 계측 없음 → 원인 미확정).
- relay 켬: relay가 다른 사용자 FORECAST를 구간마다 40~50건 실제로 처리하는 동안 공개 예측 p50은 약 10~30ms 늘었다. 연결 대기·잠금 대기·서킷 전환 없음.
- 측정 중 `idle in transaction` 표본 최대 1~2: 50ms 표본 시점에 짧은 트랜잭션(선점·읽기)의 문장 사이를 잡은 것으로, 모든 송신 시점의 트랜잭션 활성은 0이었다.

### 4.4 실제 파이프라인 단계 비용 (CSV 업로드 → CLASSIFY → ANOMALY → FORECAST)

| CSV | 적재 | 파이프라인 | CLASSIFY | ANOMALY | FORECAST | Python CPU |
|---|---|---|---|---|---|---|
| 1,000행 | 421 ms | 2,069 ms (이벤트 3) | 2회 합 58 ms | 6회 합 678 ms (p50 79) | 1회 3 ms | 594 ms |
| 10,000행 | 3,874 ms | **50,846 ms** (이벤트 3) | 21회 합 480 ms | **98회 합 41,511 ms (p50 446, p95 478)** | 1회 32 ms | 39,515 ms |

- **새 병목 후보(P8):** 1만 행 CSV에서 ANOMALY 단계가 98회 호출·41.5초로 파이프라인의 82%를 차지하고 그 시간 대부분이 Python CPU다. 마지막 ANOMALY 요청 본문(333,553B)의 Python 단독 처리는 p50 136.5ms였다(호출마다 본문 크기가 달라 HTTP p50 446ms와 직접 비교하지 않는다). 기존 P8 후보 "CLASSIFY 저장 비용"과 별개로 "ANOMALY 호출 수·호출당 Python 비용"을 추가한다. 개선은 구현하지 않았다.
- 모든 이벤트 PUBLISHED, 거래 1,000·10,000건 저장, 스냅샷 1, 알림 7(각 사용자).

### 4.5 미측정·한계

- Python 메모리는 단계 끝 한 시점 값(최대값 아님). OS 단위 PostgreSQL CPU·IO 미측정. Python 내부 단계(검증·계산·직렬화) 분리 미측정. Java 입력 조회·직렬화·응답 검증 비용은 따로 나누지 않았다(Provider 전체와 HTTP 구간만).
- `pg_stat_database.deadlocks` 138은 서버 통계의 **누적값**(기존 교착 재현 테스트 포함)이며 이번 측정 구간의 증가분을 기록하지 않았다 → 이번 측정의 교착 여부는 미측정(잠금 대기 표본 0, 서킷·응답 오류 0).
- 1회 실행·로컬 PC·합성 데이터, 다른 앱 부하 변동. 운영 처리량으로 일반화하지 않는다. uvicorn 워커 수 등 Python 서버 구성은 바꾸지 않았다.

## 5. 선택 실행 (일반 실행, 옵트인 변수 없음)

- 명령: `cd backend; ./gradlew.bat test --rerun --tests` 신규 2개 클래스 + `PipelineEndToEndIntegrationTest`·Forecast·Runway·Salary API·`alert.*`·`G4AmountInputBoundaryIntegrationTest`·`ForecastProvider*`·`analytics.client.*`·`outbox.*`·`RelayApiConcurrencyIntegrationTest`·`AnalyticsSendThreadTransactionIntegrationTest`·`TestDatabaseGuardTest` (태스크 `:test`).
- 결과: 결과 파일 41개, **260건 / PASS 254 / FAIL 0 / ERROR 0 / SKIP 6**(신규 옵트인 5 + 기존 `ForecastProviderMeasurement` 1), exit 0, 94초.
- 실제 연동 실행: `P6_REAL_ANALYTICS=true ./gradlew.bat test --rerun --tests '...P6RealAnalyticsIntegrationTest'` 최종 4/4(exit 0), `P6_REAL_PERF=true ... P6RealAnalyticsMeasurement` 1/1(exit 0). 처음 한 번은 `--rerun` 없이 실행해 Gradle이 이전 결과를 재사용(`UP-TO-DATE`, 실제 실행 아님 — 증거로 쓰지 않음), 성능 클래스 첫 실행은 `-Werror` 컴파일 경고(테스트 코드 `close()` 예외 선언)로 실패 → 테스트 코드만 고쳐 재실행.
- 기존 P5 실제 Python 측정(`PipelineEndToEndMeasurement`)은 같은 시나리오를 3.1에서 실제 Python으로 실행했으므로 따로 다시 돌리지 않았다.

## 6. 정리·보호

- uvicorn 매 실행 종료(`alive=false`, 자식 0), Python 프로세스 0, 테스트 JVM 없음(Gradle 데몬만), WireMock 정지 OK, 테스트 DB 업무 테이블 0행·다른 세션 0, Flyway V1~V6(체크섬 그대로), outbox 인덱스 8, `p66a*` 0. 업로드 파일은 테스트 설정의 `build/test-import-storage`(빌드 산출물).
- 해시 불변: V1~V6, `application*.yml`, `application-test.yml`, `spring.properties`(`A230DD47DFEA88EA`), `build.gradle`, `TestDatabaseGuard`, `MoneyRounding`, `ErrorCode`, `JsonIntegerAmountDeserializer`, `HttpAnalyticsClient`, verify 두 스크립트, npm·Python 의존성 파일.

## 7. 판정

- **G4 완료**: 입력 형식·필드별 범위·거부 시 DB 불변(P6-7a·후속), 계산기 BigDecimal·반올림·안전 정수(P6-1), 계산 결과 422(예측·런웨이·시뮬레이션·급여), PostgreSQL 대량 합산(9,008건, SQL 직접 삽입 한계 유지), **실제 Python 연동의 금액 정밀도와 범위 초과 422**(이번), 전체 회귀 800건(P6-7b). 남은 G4 조건 없음.
- **P6-6 DONE**: 6-6 검증 항목 중 남았던 "조회 API와 relay 동시 실행"(P6-7a WireMock·이번 실제)과 "Python CPU·HTTP 호출 비용"(이번)을 측정했고, 병목 ①은 V6(P6-6b)로 처리. 여러 화면 API의 중복 예측 비용: 예측·런웨이·런웨이 시뮬레이션·급여 시뮬레이션이 각각 Python을 1회씩 부름(3.1에서 확인) → 화면이 세 API를 부르면 1만 건 기준 약 3 × 52ms의 Python HTTP. 한계(OS·PostgreSQL 자원, 로컬 단일 실행)는 그대로.
- **P6-7c DONE.** P6 전체는 P6-7d(Swagger·pgAdmin 수동 확인)와 G5·D1이 남아 IN_PROGRESS.
- P8 후보(구현 안 함): 기존 목록 + **ANOMALY 호출 수·호출당 Python 비용(1만 행 CSV 41.5초)**, **uvicorn 단일 프로세스 처리량 약 16 req/s**, 화면당 중복 예측 호출.
