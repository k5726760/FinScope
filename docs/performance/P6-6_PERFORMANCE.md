# P6-6 SQL 실행 계획·쿼리 수·로컬 성능 측정 (2026-12-02)

> 로컬 PC·테스트 전용 DB `soloproject_test`·합성 데이터·WireMock 가짜 Analytics로 측정한 기록이다. 운영 서버 성능이나 최대 처리량이 아니다.
> 원문: `backend/build/reports/p6-performance.txt`(요약 800행)·`p6-explain.txt`(실행 계획 5,029행). build 폴더는 저장소에 들어가지 않는다.
> 근거로 쓴 실행은 **3차 실행**(정상 종료)이다. 1·2차 실행은 아래 "실행 이력"에 기록했다.

## 1. 측정 방법

| 항목 | 내용 |
|---|---|
| 코드 | `backend/src/test/java/.../analysis/forecast/P6PerformanceMeasurement.java`(선택 실행), `P6SqlRecorder.java`(테스트 전용 JDBC 계측) |
| 실행 | `cd backend; $env:P6_PERF_MEASURE='true'; .\gradlew.bat test --rerun --tests 'com.soloproject.backend.analysis.forecast.P6PerformanceMeasurement'`(이번에는 Git Bash에서 `P6_PERF_MEASURE=true ./gradlew.bat ...`). 환경 변수가 없으면 일반 `test`에서 **SKIP 1건** |
| SQL 수 | `dataSource` 빈을 테스트에서만 감싸 JDBC `execute*`·`commit`·`rollback`·`setAutoCommit(false)`·`setReadOnly`·`setTransactionIsolation`을 실제 실행 경계에서 기록. JdbcTemplate·JPA 모두 포함. Tomcat 요청 스레드만 집계(픽스처·가짜 예측기 스레드 제외) |
| EXPLAIN | 기록한 SQL·파라미터를 그대로 `EXPLAIN (ANALYZE, BUFFERS)`로 다시 실행(트랜잭션 안, 끝에 ROLLBACK — UPDATE도 실제 실행 후 되돌림). 계측 오버헤드 포함 |
| 통계 | 데이터 생성 직후 8개 테이블 `ANALYZE`(테스트 DB). 그 전 상태(`last_analyze` null, autoanalyze 시각)는 원문에 있음 |
| Analytics | WireMock + 기존 `FakeForecaster`(ForecastOracle 계산). 실제 FastAPI·Python 처리 시간이 아니다. 타임아웃·재시도·서킷은 운영 기본값(connect 1s, read 3s, 최대 2회·대기 1s, 창 20·실패율 50%·OPEN 30s) |
| 시간 | 클라이언트(JDK HttpClient)에서 잰 HTTP 왕복. 워밍업 20회(5만 규모 5회) 뒤 100회(5만 규모 30회). 표본 30회의 p95·p99는 대표성이 낮다 |
| 환경 | Windows 11, 8 CPU, 물리 메모리 15.9GB, JDK 21.0.13, 테스트 JVM `-Xmx512m`, PostgreSQL 16.16(shared_buffers 128MB, work_mem 4MB, jit on), Hikari 최대 10 |

## 2. 데이터 (결정적 규칙: `generate_series`·`md5`, 규모마다 TRUNCATE 후 새로 생성)

| 규모 | 측정 사용자 U 거래 | 다른 사용자 O 거래 | U 기준 기간(2019-07-01~09-30) 행 / 예측 입력 | 알림 U / O | Analytics 요청 |
|---|---|---|---|---|---|
| 1천 | 1,000 | 1,000 | 276 / 261 | 1,002 / 1,000 | 261건, ≈53KB |
| 1만 | 10,000 (+ 동시성용 사용자 10명 × 1,000) | 10,000 | 3,190 / 3,034 | 10,002 / 10,000 | 3,034건, ≈618KB |
| 5만 | 50,000 | 50,000 | 16,008 / 15,206 | 1,002 / 1,000 | 15,206건, ≈3.1MB |

- 거래 분포(g % 100): 수입 3%, FIXED 5%, UNCLASSIFIED 1%, 이상 지출 1%, 수동 삭제 2%, 수동 유지 2%, 나머지 CSV VARIABLE. 날짜 2019-01-01~10-14.
- 알림: 이상 지출·예산 초과 반반, **읽음 80% / 안 읽음 20%**(대부분 읽힌 상태에서 `unreadOnly`가 부분 인덱스를 쓰는지 보려는 선택), `created_at`은 3건씩 같은 마이크로초·묶음끼리 7µs 차이(대부분 같은 초). writer로도 2건 생성.
- 다른 사용자 backlog(모든 규모 공통): 사용자 200명, `outbox_events` 126,055행(PUBLISHED 101,000 — U 1,000 포함, PENDING 20,000 — 절반 미래 재시도, PROCESSING 50, DEAD 5,005 — U 5), `outbox_recoveries` 1,005행(WAITING 300·COMPLETED 505·MANUAL 200), 스냅샷 4,800행(+ U·O 대상 월·직전 월).
- 측정 사용자 U에는 PENDING·PROCESSING 이벤트가 없고 DEAD 5건은 COMPLETED 복구에 연결돼 UNRESOLVED가 아니다. 503 측정 때만 U의 PENDING 1건을 넣었다가 지웠다.

## 3. SQL 호출 수 (실제 JDBC 경계, 1회 호출)

| API·경로 | 업무 SQL | 트랜잭션 | Analytics HTTP |
|---|---|---|---|
| `GET /alerts` (limit 1·50·100, 커서 중간·깊은, unreadOnly, 결과 없음 — 모든 경우) | **1** | 1 (readOnly) | 0 |
| `PATCH /alerts/{id}/read` (안 읽음·이미 읽음·없음·다른 사용자) | **1** (UPDATE) | 1 (204는 COMMIT, 404는 ROLLBACK) | 0 |
| `GET /forecast` ANALYTICS | 10 | 2 (prepare·확인) | 1 |
| `GET /runway`, `POST /runway/simulations`, `POST /salary-simulations` | 11 (+ 프로필 사본 1) | 3 | 1 |
| 예측 SNAPSHOT(같은 달·직전 달, 서킷 OPEN) | 12 | 2 | 0 |
| 예측 SIMPLE_AVERAGE(서킷 OPEN) | 13 | 2 | 0 |
| 예측 503 ANALYSIS_IN_PROGRESS | 3 | 1 | 0 |
| 예측 409 DATA_CHANGED | 20 (계산 2회 × 10) | 4 | 2 |

- 알림 목록은 결과 1건·50건·100건 모두 1문장이다. 전체 COUNT와 알림별 추가 조회(N+1)는 없다(실측).
- 예측 경로의 다단계 조회(버전·프로필·분석 대기·관측 일수·크기 추정·입력·정합성, 응답 뒤 재확인)는 ForecastProvider 설계(D10 재확인)대로이며 행 수에 비례해 늘지 않는다(N+1 아님).
- 분석 대기 확인 `PendingAnalysis`는 정상 경로에서 요청당 **2회**(prepare·응답 뒤 확인), 폴백에서도 2회 실행된다.
- 서킷이 OPEN이어도 prepare 단계가 거래 입력 전체를 읽고 직렬화한 뒤에야 HTTP 단계에서 OPEN을 알고 폴백한다(SNAPSHOT·SIMPLE_AVERAGE 경로에 입력 SELECT가 포함됨).

## 4. 실행 계획 요약 (3차 실행, ANALYZE 뒤)

| SQL | 1천 | 1만 | 5만 | 계획 |
|---|---|---|---|---|
| 알림 목록 첫 페이지 limit 50 | 0.10 ms | 0.12 ms | 0.10 ms | `Index Scan using idx_alerts_user_created`(Index Cond: `user_id`) → `Nested Loop Left Join`(Memoize) → `transactions_pkey`(Filter `user_id`), `Limit 51`. Sort 없음 |
| 알림 목록 커서 중간 limit 50 | 0.21 | 0.24 | 0.14 | 같은 인덱스, **Index Cond: `user_id = ? AND ROW(created_at, id) < ROW(?, ?)`** (Filter 아님), Buffers hit 116 |
| 알림 목록 커서 깊은 / 결과 없음 | 0.06 / 0.02 | 0.04 / 0.05 | 0.04 / 0.02 | 같은 인덱스, 다른 사용자 알림 1만 건이 있어도 읽은 행 0~2 |
| 알림 `unreadOnly` 첫 페이지 / 커서 | 0.19 / 0.11 | 0.12 / 0.15 | 0.12 / 0.03 | **`Index Scan using idx_alerts_unread`**(부분 인덱스 `is_read = FALSE`와 SQL `a.is_read = FALSE` 일치), Index Cond에 user·커서 |
| 읽음 UPDATE (안 읽음·이미 읽음·없음·다른 사용자) | 0.18·0.05·0.01·0.01 | 0.26·0.07·0.04·0.02 | 0.22·0.07·0.02·0.02 | `Index Scan using alerts_pkey`, 다른 사용자는 `Rows Removed by Filter: 1`, 0건 |
| **분석 대기 `PendingAnalysis` EXISTS** | **18.9~28.8** | **27.9~42.6** | **12.9~15.8** | **`Seq Scan on outbox_events`, Rows Removed by Filter 126,055**, Buffers hit ≈2,857. U의 행이 0건이어도 다른 사용자 backlog·PUBLISHED 전체를 읽는다 |
| 분석 정합성 `AnalysisIntegrityReader` | 1.3~2.3 | 2.1~6.3 | 1.3~2.7 | 복구 행은 `idx_recovery_open`(Bitmap), DEAD는 `idx_outbox_dead`(id) 전체 순회 후 user 필터(Rows Removed 5,000~5,005) × 3회 |
| 관측 일수(coverage CTE) | 0.24~0.55 | 1.8~7.4 | 6.4~7.6 | import_batches Seq Scan(1~12행), 수동 거래는 1천 Seq Scan / 1만·5만 Bitmap |
| 크기 추정 count | 0.12~0.25 | 1.3~2.8 | 4.0~5.1 | `Bitmap Index Scan on idx_tx_user_date` → Bitmap Heap(Rows Removed 9 / 94 / 482) |
| 예측 입력 거래 | 0.13~0.17 | 1.4~4.9 | 5.8~11.8 | 같은 인덱스 + `Sort`(quicksort 47kB / 357kB / 1,691kB, 메모리 안). `idx_tx_user_expense_active`는 이상 지출을 제외하는 부분 인덱스라 이 SQL(이상 지출 포함)에는 맞지 않음 → 쓰지 않음 |
| 단순 평균 합계 | 0.13 | 1.7 | 10.2 | 같은 인덱스 Bitmap |
| 스냅샷 후보 | 0.03~0.04 | 0.06~0.09 | 0.03~0.04 | `Bitmap Index Scan on uq_snapshot_user_month`, 다른 사용자 스냅샷 4,800행과 무관 |
| 버전(users) / 프로필 | 0.02~0.06 | 0.02~0.06 | 0.02~0.03 | `Seq Scan`(users 203~213행, financial_profiles 2~12행) — 작은 테이블이라 플래너 선택. 1행 반환 |

## 5. API 응답 시간 (단일 요청 순차, ms)

| 경로 | 1천 p50 / p95 | 1만 p50 / p95 | 5만 p50 / p95 (n=30) |
|---|---|---|---|
| `GET /forecast` ANALYTICS | 75.6 / 80.8 | 93.8 / 149.0 | 113.0 / 129.3 |
| `GET /runway` | 74.2 / 77.8 | 96.5 / 155.8 | 118.3 / 180.3 |
| `POST /runway/simulations` | 73.9 / 123.4 | 89.2 / 99.9 | 109.7 / 153.9 |
| `POST /salary-simulations` | 73.4 / 80.9 | 86.6 / 140.1 | 115.5 / 185.8 |
| 예측 SNAPSHOT 같은 달 (서킷 OPEN) | 70.3 / 94.2 | 81.9 / 134.2 | 111.7 / 156.6 |
| 예측 SNAPSHOT 직전 달 (서킷 OPEN) | 68.3 / 74.7 | 83.1 / 133.6 | 108.3 / 148.5 |
| 예측 503 | 33.5 / 38.9 | 32.3 / 34.1 | 15.9 / 17.2 |
| 예측 409 (n=30, 가짜 HTTP 2회) | 151.0 / 229.7 | 171.4 / 193.8 | 245.0 / 307.0 |
| `GET /alerts` limit 50 | 5.2 / 9.3 | 2.1 / 3.1 | 2.1 / 2.6 |
| `GET /alerts` 깊은 커서 / unreadOnly / 결과 없음 | 2.5 / 2.7 / 2.4 | 2.2 / 2.4 / 1.8 | 1.9 / 2.1 / 1.6 |
| `PATCH read` 안 읽음 / 이미 읽음 / 없음 | 3.0 / 3.4 / 3.2 | 2.0 / 1.7 / 1.6 | 1.7 / 2.4 / 1.6 |

- 모든 시간 측정에서 기대 상태 코드 100%(예: 1만 알림 PATCH 100/100 → 204).
- **오염된 행(그대로 보고):** 서킷 OPEN 30초 뒤 HALF_OPEN으로 바뀌어 "SIMPLE_AVERAGE (CB open)" 시간 측정 일부가 실제로는 ANALYTICS 경로였다 — 1천 `GET /runway SIMPLE_AVERAGE`(가짜 HTTP 61회), 1만 `GET /forecast SIMPLE_AVERAGE`(36회)·`GET /runway SIMPLE_AVERAGE`(100회). 5만은 OPEN 유지(HTTP 0). 그래서 SIMPLE_AVERAGE 시간은 위 표에 넣지 않았다(원문에는 있음). SQL 수·실행 계획(서킷 OPEN 직후 1회 캡처)은 영향 없음.
- 응답 시간 대부분은 `PendingAnalysis` Seq Scan 2회(요청당 약 26~85ms, EXPLAIN 기준)다. 5만 규모가 1만보다 이 SQL이 빠른 것은 캐시·버퍼 상태 차이로 보이며 원인을 따로 검증하지 않았다.

## 6. 동시 요청 (1만 규모, 동시성 1·5·10 — 연결 풀 10이 상한)

| 시나리오 | c | n | 성공 | p50 / p95 / max | 가짜 HTTP | Hikari 최대 활성 / 대기 |
|---|---|---|---|---|---|---|
| 같은 사용자 `GET /forecast` | 1 / 5 / 10 | 20 / 100 / 200 | 100% | 83.1/123.8/135.5 · 112.6/194.8/280.1 · 183.2/286.1/386.6 | 20 / 100 / 200 | 1·5·10 / 0 |
| 다른 사용자(각 1천 거래) `GET /forecast` | 1 / 5 / 10 | 20 / 100 / 200 | 100% | 38.9/42.7 · 50.7/98.3 · 151.7/230.4 (max 298.3) | 20 / 100 / 200 | 1·5·10 / 0 |
| 같은 사용자 예측+런웨이+급여 혼합 | 3 / 9 | 60 / 180 | 100% | 57.8/69.5 · 144.2/221.1 (max 361.7) | 60 / 180 | 3·9 / 0 |
| 알림 목록 + 읽음 혼합 | 10 | 200 | 200·204 각 100 | 3.1 / 8.8 / 52.9 | 0 | 7 / 0 |

- 같은 사용자 동시 요청은 요청마다 Analytics HTTP를 1번씩 보낸다(요청 병합·캐시 없음, 200요청 → 200 HTTP). 동시성 10에서 p50이 약 2.2배가 됐다.
- 다른 사용자 동시 응답 50건이 각 사용자 단독 응답과 같았다(`computedAt` 제외, 불일치 0).
- 연결 풀 대기·타임아웃 0. 가짜 예측기가 요청을 받는 순간 측정한 `idle in transaction` 세션은 최대 1, Hikari 활성은 최대 4(측정 쿼리 자신의 연결 포함). 이 1개가 HTTP를 기다리는 요청의 연결인지 다른 동시 요청의 읽기 트랜잭션 문장 사이인지는 구분하지 못했다(ForecastProvider는 트랜잭션 밖에서 HTTP를 보내며, 송신 스레드 자체의 트랜잭션 상태는 P6-7 항목).

## 7. 장애·폴백 (1만 규모, WireMock)

| 시나리오 | 결과 |
|---|---|
| 5xx 연속 | 요청마다 HTTP 2회(재시도 1회, 대기 1s) → 약 1,060ms에 SNAPSHOT 폴백 200. 서킷은 시도 20회(요청 10번째)에서 OPEN, 그 뒤 요청 43~51ms·HTTP 0 |
| 서킷 OPEN 중 예측 50회 | p50 46.1 / p95 53.0 ms, HTTP 0, SNAPSHOT |
| 읽기 타임아웃(가짜 응답 3.5s) | 요청 3번 모두 HTTP 2회 → 약 7,070ms에 SNAPSHOT 폴백 200. 실패 6회라 서킷 CLOSED 유지(최소 20건) |
| 서킷 초기화 뒤 정상 | p50 47.8 ms, 30/30 |
| 503 / 409 | 위 표 (503은 HTTP 0, 409는 HTTP 정확히 2회) |

- 서킷 `analytics`는 relay 처리기와 같은 `HttpAnalyticsClient` 빈의 객체 하나다(빈 식별 확인·코드 정적 확인). 위처럼 조회 API의 5xx·타임아웃이 서킷을 OPEN시키면 그 30초 동안 relay의 분석 호출도 막힌다(반대도 같음). 연결 풀(10)도 공유한다. **relay와 조회 API를 실제로 동시에 돌린 측정은 하지 않았다**(P6-7 또는 P8).

## 8. 시스템 자원 (측정한 범위)

- 측정: JVM 프로세스 CPU(구간 평균 1~40%, 8코어 기준), 힙 사용 62~250MB(최대 512MB), Hikari 활성·대기, `pg_stat_activity` idle in transaction.
- 측정 안 함: OS 전체 CPU·디스크 IO, PostgreSQL 서버 프로세스 CPU·메모리, 네트워크. 새 모니터링 도구는 설치하지 않았다.

## 9. 병목과 개선 후보 (구현하지 않음, 별도 승인 필요)

1. **`PendingAnalysis` EXISTS의 `outbox_events` 전체 Seq Scan** — 재현: 3개 규모 모두 Rows Removed 126,055, 18.9~42.6ms × 요청당 2회. 조건: 다른 사용자 backlog·보존 중인 PUBLISHED(30일 보존)가 많을수록 선형 증가. 원인: `user_id`로 시작하는 PENDING용 인덱스가 없다(`idx_outbox_pending`은 `next_retry_at`, `idx_outbox_user_processing`은 PROCESSING만). 후보: 부분 인덱스 `(user_id) WHERE status IN ('PENDING', 'PROCESSING')`(또는 `event_type` 포함) — V6 필요. 예상: 인덱스 조회로 1ms 미만(미검증). 비용: PENDING 등록·상태 전이마다 인덱스 갱신(상태 열은 이미 다른 부분 인덱스 조건이라 HOT 갱신 이점은 원래 없음). 정합성 계약 영향 없음(같은 술어). 추가 검증: 같은 데이터로 EXPLAIN 비교, relay 처리량·INSERT 비용 측정.
2. **정합성 조회의 DEAD 순회** — `idx_outbox_dead`(id) 전체 DEAD를 읽고 user 필터(5,005행 × 3회, 1~6ms). DEAD가 쌓이면 증가. 후보: `(user_id) WHERE status = 'DEAD'` 또는 기존 인덱스 교체 — V6, 정리 배치 인덱스 사용(id 순서)과 함께 검토.
3. **서킷 OPEN에서도 입력 전체를 읽음** — 5만 규모에서 입력 SELECT 5.8~8.1ms·크기 추정 4ms·직렬화 비용이 폴백 전에 쓰인다. 후보: prepare 전에 서킷 상태 확인 — ForecastProvider 변경(P5 정책·D7·D10 영향 검토 필요).
4. **같은 사용자 동시 예측의 중복 HTTP** — 동시성 10에서 HTTP 10배, p50 약 2.2배. 실제 Python 비용은 이번에 측정하지 않았다(WireMock). 후보: 요청 병합·짧은 캐시 — 정합성(T1·버전 확인) 영향 큼, 별도 설계.
5. **이미 읽은 알림의 반복 PATCH도 새 행 버전을 쓴다** — ctid `(0,1)` → `(69,19)`·xmin 변경으로 확인(값은 그대로 TRUE). 논리 상태·204 계약은 그대로지만 쓰기·WAL·VACUUM 비용이 있다. 후보: `AND is_read = FALSE` + 0건이면 존재 확인 — 404/204 판정 SQL이 2문장이 되므로 계약·동시성 재검토 필요.

- **인덱스 판단:** 알림 목록·읽음·스냅샷·예측 입력은 기존 인덱스(`idx_alerts_user_created`, `idx_alerts_unread`, `alerts_pkey`, `transactions_pkey`, `uq_snapshot_user_month`, `idx_tx_user_date`, `idx_recovery_open`)를 실제로 사용했고 추가 인덱스가 필요 없다. 작은 테이블(users·financial_profiles)의 Seq Scan은 문제가 아니다. 추가 후보는 위 1·2(outbox)뿐이며 이번에 만들지 않았다.

## 10. 실행 이력 (같은 코드·같은 데이터 규칙)

| 실행 | 결과 | 처리 |
|---|---|---|
| 1차 (12:01 시작, 본문 12:07 종료) | 측정 본문 완료(348.7초)·JUnit 결과 PASS 기록. `@AfterAll`의 `SERVER.stop()`이 Jetty `ManagedSelector.doStop`의 무기한 대기에 걸려 테스트 JVM이 끝나지 않음 | 결과 파일을 저장소 밖에 보존(SHA-256 `1348701f…`·`ae3419e4…`), 사용자 승인으로 PID 21964만 강제 종료 → Gradle exit 1("Test process encountered an unexpected problem", 단정 실패 아님) |
| 2차 | `containerThreads(40)` 제거·정지 감시(60초 넘으면 실패) 적용. 1만 규모 동시성 10에서 테스트 JVM `OutOfMemoryError: Java heap space`(-Xmx512m) → 측정 실패, Gradle exit 1. WireMock 정지 31ms 정상 | WireMock 요청 기록(journal)이 받은 요청 본문을 계속 보관하는 것을 원인으로 보고 `disableRequestJournal()` 적용 |
| **3차** | 측정 완료 324.9초, WireMock 정지 8ms, Gradle exit 0, JUnit tests 1·failures 0·errors 0·skipped 0, 테스트 JVM 잔류 없음, DB 0행·세션 0 | 이 문서의 근거 |

- 1차 멈춤의 내부 원인은 확정하지 못했다: 덤프에서 남은 선택기 스레드 1개가 `WEPoll.wait`에 있고 정지 요청을 처리하지 않았다. 같은 WireMock 설정으로 독립 재현 3종(타임아웃 응답 후 정지 2회, 시작·부하·정지 40회, 70초 유휴 후 정지 3회)에서는 재현되지 않았다. 메모리 압박(2차의 OOM)과의 관련 여부도 확인하지 못했다. 정지 감시는 멈춤을 숨기지 않고 스레드 상태를 남긴 뒤 실패로 보고한다.
- 1차와 3차의 같은 항목은 비슷한 크기였다(예: 1천 예측 p50 69.9 → 75.6ms, PATCH 이미 읽음 1.4 → 3.4ms). 1차는 WireMock 스레드 40·journal 켬이라 조건이 완전히 같지 않다.
- P5 측정(실제 uvicorn·Python)과는 Analytics가 달라 직접 비교하지 않는다.

## 11. 측정하지 않은 것

- 실제 FastAPI·Python 처리 시간과 실제 장애, relay와 조회 API 동시 실행, PostgreSQL 서버 자원·OS IO, 인덱스 추가 효과(만들지 않음), 운영 데이터 분포, 원격 DB·네트워크 지연.
