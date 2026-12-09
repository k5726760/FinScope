# P6-6a outbox 인덱스 후보 비교 측정 (2026-12-02)

> 로컬 PC·테스트 전용 DB `soloproject_test`·합성 데이터·WireMock 가짜 Analytics 결과다. 운영 성능이 아니다. 실제 Python 처리 비용은 포함하지 않았다.
> 원문: `backend/build/reports/p6a-index-comparison.txt`(161행)·`p6a-index-explain.txt`(1,708행). V6 마이그레이션은 만들지 않았다.

## 1. 대상 SQL과 기존 인덱스

**`PendingAnalysis.exists`** (`analysis/forecast/PendingAnalysis.java`, JdbcTemplate PreparedStatement, 파라미터는 `user_id` 하나)

```sql
SELECT EXISTS (SELECT 1 FROM outbox_events
                WHERE user_id = ? AND event_type IN ('ClassificationRequested', 'AnomalyCheckRequested')
                  AND status IN ('PENDING', 'PROCESSING'))
```

- `next_retry_at` 조건이 없다: 미래 재시도 예약 PENDING도 "대기"로 본다(기존 계약). DEAD·FORECAST 이벤트는 보지 않는다.
- ForecastProvider 호출 횟수: 정상(ANALYTICS) 경로 2회(prepare·응답 뒤 확인), 폴백 경로 2회(prepare·폴백 읽기), 503은 1회.

**`outbox_events` 인덱스 (V1·V5)**

| 인덱스 | 정의 | 목적 |
|---|---|---|
| `outbox_events_pkey` | `(id)` | PK, relay 선점 `ORDER BY id` |
| `uq_outbox_event_id` | `UNIQUE (event_id)` | 이벤트 ID |
| `uq_outbox_event_user` | `UNIQUE (event_id, user_id)` | 복구 FK 대상(V5) |
| `idx_outbox_pending` | `(next_retry_at) WHERE status = 'PENDING'` | relay 선점(재시도 시각) |
| `idx_outbox_lease` | `(locked_until) WHERE status = 'PROCESSING'` | relay 선점 만료 |
| `idx_outbox_user_processing` | `(user_id) WHERE status = 'PROCESSING'` | 같은 사용자 PROCESSING 확인 |
| `idx_outbox_dead` | `(id) WHERE status = 'DEAD'` | DEAD 발견·정리(V5) |

**기존 인덱스를 쓰지 못하는 이유:** `idx_outbox_user_processing`은 `status = 'PROCESSING'`만 담는 부분 인덱스라 `status IN ('PENDING', 'PROCESSING')`를 만족하는 행을 다 담지 못한다(술어 함의 불성립). `idx_outbox_pending`은 `next_retry_at` 열, `uq_outbox_event_user`는 `event_id`가 앞 열이라 `user_id` 조건으로 범위를 좁히지 못한다. 그래서 플래너가 `Seq Scan`(Rows Removed 126,055)을 골랐다. 기존 relay용 인덱스는 전역 선점(시각 순) 목적이고, 사용자별 분석 대기 확인용이 아니다.

**정합성 조회 `AnalysisIntegrityReader.state`의 DEAD 부분:** `idx_outbox_dead`(id)를 순회한 뒤 `user_id`·`event_type`으로 거른다(DEAD 5,005행 × 3개 하위 질의).

## 2. 방법

- 측정 코드: `backend/src/test/java/.../analysis/forecast/P6IndexComparisonMeasurement.java` (선택 실행 `P6_INDEX_COMPARE=true`, 없으면 SKIP). 기존 P6-6 코드는 바꾸지 않고 시드 규칙을 같은 내용으로 옮겨 썼다. `P6SqlRecorder`(P6-6 테스트 전용 계측)를 그대로 재사용.
- 변형 6개를 순서대로: `baseline` → A → B → C → D → `baseline2`. 변형마다 TRUNCATE → 같은 데이터 생성 → 7개 테이블 ANALYZE → 후보 인덱스 **하나만** `CREATE INDEX`(커밋해야 실제 HTTP 요청도 쓴다) → 측정 → `DROP INDEX`. 이름은 `p66a_` 접두어. `baseline2`는 순서·워밍업 영향 확인용 재측정.
- 데이터(변형마다 동일): outbox 126,055행(PUBLISHED 101,000 — 측정 사용자 1,000 / PENDING 20,000 — 절반 미래 재시도 / PROCESSING 50 / DEAD 5,005 — 측정 사용자 5, 모두 COMPLETED 복구에 연결), 복구 1,005행, backlog 사용자 200명, 거래 101,000행(측정 사용자 U 5만·작은 사용자 S 1천·다른 사용자 5만). P6-6 3차 실행 분포와 같다(그때는 규모별로 측정 사용자 거래만 달랐음).
- SQL 계획: 실제 바인딩(PreparedStatement `setLong`)으로 `EXPLAIN (ANALYZE, BUFFERS)`. 추가로 `PREPARE`/`EXECUTE`에 세션 설정 `plan_cache_mode = force_custom_plan`/`force_generic_plan`을 각각 걸어 generic plan에서도 부분 인덱스를 쓰는지 확인(서버 전역 설정 변경 없음). `enable_seqscan`은 건드리지 않았다.
- SQL 시간: 같은 연결에서 같은 PreparedStatement를 워밍업 20회 뒤 500회(정합성 SQL 300회) 실행(pgjdbc는 5회째부터 서버 측 prepared statement).
- API: WireMock 가짜 예측기, 운영 Retry·서킷 설정, 매 변형 시작에 서킷 초기화(측정 중 서킷 전부 CLOSED). 워밍업 20회 뒤 100회. 동시성은 같은 사용자 10스레드 × 10회.
- 실제 앱 요청이 후보 인덱스를 썼는지: `pg_stat_user_indexes.idx_scan` 증가량.
- 쓰기 비용: 운영 코드 경로 그대로 — `OutboxEventRecorder.record`(이벤트 2,000건, 각각 한 트랜잭션), `OutboxRepository.claim`(600회) 뒤 `publish`(→PUBLISHED 200)·`recordFailure`(SERVER_ERROR → PENDING 재시도 200, INVALID_REQUEST → DEAD 200). 변형마다 데이터를 새로 만들므로 서로 영향이 없다.
- Gradle: `cd backend; P6_INDEX_COMPARE=true ./gradlew.bat test --rerun --tests 'com.soloproject.backend.analysis.forecast.P6IndexComparisonMeasurement'` → exit 0, JUnit tests 1·failures 0·errors 0·skipped 0, 측정 602.7초, WireMock 정지 12ms.

## 3. 후보 DDL·크기·생성 비용

| 변형 | DDL (테스트 DB에서만 만들고 지움) | 크기 | CREATE |
|---|---|---|---|
| A | `CREATE INDEX p66a_a_user_pending ON outbox_events (user_id) WHERE status IN ('PENDING', 'PROCESSING')` | 152 kB | 115.6 ms |
| B | `CREATE INDEX p66a_b_user_type_pending ON outbox_events (user_id, event_type) WHERE status IN ('PENDING', 'PROCESSING')` | 168 kB | 112.5 ms |
| C | `CREATE INDEX p66a_c_user_analysis_pending ON outbox_events (user_id) WHERE status IN ('PENDING', 'PROCESSING') AND event_type IN ('ClassificationRequested', 'AnomalyCheckRequested')` | 152 kB | 100.5 ms |
| D | `CREATE INDEX p66a_d_user_dead ON outbox_events (user_id) WHERE status = 'DEAD'` | 56 kB | 103.3 ms |

테이블 크기 22 MB. C는 이 데이터에 FORECAST 대기 이벤트가 없어 A와 크기가 같다(실제 분포에서는 C가 더 작을 수 있음, 미측정).

## 4. `PendingAnalysis` 실행 계획 (측정 사용자 U, 대기 이벤트 없음)

| 변형 | 계획 | 실행 | Buffers | 비고 |
|---|---|---|---|---|
| baseline | `Seq Scan on outbox_events`, Rows Removed 126,055 | 28.3 ms | hit 2,857 | custom 28.1 / generic 29.4 ms, 둘 다 Seq Scan |
| A | `Index Scan using p66a_a_user_pending`, Index Cond `user_id = ?` | 0.013 ms | hit 2 | generic plan도 `Index Cond: (user_id = $1)`로 같은 인덱스 |
| B | `Index Only Scan using p66a_b_user_type_pending`, Index Cond `user_id AND event_type = ANY(...)`, Heap Fetches 0 | 0.023 ms | hit 4 | generic 같음 |
| C | `Index Only Scan using p66a_c_user_analysis_pending`, Heap Fetches 0 | 0.012 ms | hit 2 | generic 같음 |
| D | (대상 아님) Seq Scan | — | — | JDBC p50 29.28 ms(기준선과 같음) |

상태별(baseline → A): 사용자 PENDING(지금) 27.0 → 0.015ms, PROCESSING 27.2 → 0.015, PENDING(미래 재시도) 29.0 → 0.012, FORECAST 대기만 29.4 → 0.015(A는 인덱스에서 1행 읽고 `event_type` Filter로 제거), backlog 사용자(PENDING 보유) 21.9 → 0.009. C는 같은 상태에서 0.015~0.020ms(행이 있으면 Heap Fetches 1).

**JDBC 실제 반복 실행 (p50 / p95, 500회):** baseline 29.26 / 31.43, A **0.04 / 0.08**, B 0.04 / 0.09, C 0.07 / 0.13, D 29.28 / 31.43, baseline2 29.31 / 31.19 ms. → SQL 단위로 약 99.8% 감소(측정값 기준).

**실제 API가 인덱스를 쓴 증거:** API 측정 구간의 `idx_scan` 증가 A 1,955 · B 2,746 · C 1,400 · D 3,087(D는 정합성 조회).

## 5. API 응답 시간 (p50 / p95 ms, 각 100회, 성공 100%)

| API | baseline | baseline2 | A | B | C | D |
|---|---|---|---|---|---|---|
| `GET /forecast` 5만 | 132.5 / 157.5 | 110.0 / 155.3 | **63.8** / 99.3 | 67.8 / 90.3 | 65.0 / 89.6 | 109.6 / 125.3 |
| `GET /runway` 5만 | 132.3 / 157.1 | 112.2 / 170.4 | **64.4** / 92.1 | 67.7 / 84.6 | 63.8 / 89.8 | 109.0 / 122.2 |
| `POST /runway/simulations` 5만 | 132.2 / 162.5 | 110.8 / 137.4 | **64.2** / 84.3 | 68.0 / 97.3 | 69.2 / 100.5 | 111.3 / 140.8 |
| `POST /salary-simulations` 5만 | 134.1 / 151.8 | 114.1 / 167.6 | **67.1** / 91.5 | 66.5 / 91.5 | 61.8 / 83.5 | 109.7 / 121.6 |
| `GET /forecast` 1천 | 68.2 / 71.8 | 34.9 / 59.8 | **8.1** / 9.2 | 7.4 / 8.6 | 7.6 / 9.3 | 34.2 / 36.6 |
| `GET /forecast` 503 (사용자 PENDING) | 18.2 / 19.5 | 16.7 / 17.4 | **4.6** / 6.7 | 3.2 / 4.0 | 3.0 / 4.3 | 16.6 / 18.3 |
| 같은 사용자 동시 10 `GET /forecast` 5만 | 304.5 / 437.7 | 297.4 / 418.3 | **221.2** / 313.4 | 210.3 / 323.1 | 230.9 / 351.4 | 268.1 / 390.7 |

- 두 기준선 차이(첫 변형은 JVM·DB 워밍업 영향으로 보임, 원인 미검증)를 감안해, A의 5만 예측 p50 개선은 기준선 대비 약 46~69ms(약 42~52%), 1천 예측은 약 27~60ms다. A·B·C 사이 차이는 측정 변동 범위 안이다.
- 1천 예측의 개선 폭이 기준선에 따라 다른 것(27 vs 60ms)은 앱 경로에서 `PendingAnalysis` 1회 비용이 13~29ms 사이로 달랐기 때문으로 보이며 정확한 원인은 확인하지 못했다.
- 업무 SQL 수는 모든 변형에서 예측 10문장(그중 `PendingAnalysis` 2·정합성 1), Analytics HTTP 1회로 같다. 동시 10에서도 요청 100 → HTTP 100(병합 없음, 인덱스와 무관).

## 6. 쓰기 비용 (p50 / p95 ms)

| 작업 | baseline | baseline2 | A | B | C | D |
|---|---|---|---|---|---|---|
| INSERT `record()` (2,000) | 0.76 / 1.38 | 0.40 / 0.77 | 0.56 / 1.12 | 0.46 / 0.85 | 0.42 / 0.79 | 0.40 / 0.75 |
| `claim()` PENDING→PROCESSING (600) | 37.6 / 40.4 | 37.9 / 44.5 | 38.3 / 56.9 | 38.1 / 42.2 | 38.0 / 47.9 | 37.9 / 40.2 |
| `publish()` →PUBLISHED (200) | 0.80 / 1.24 | 0.64 / 0.96 | 0.73 / 1.17 | 0.63 / 0.95 | 0.68 / 1.03 | 0.65 / 0.98 |
| `recordFailure()` →PENDING (200) | 0.99 / 1.44 | 0.80 / 1.19 | 0.93 / 1.39 | 0.84 / 1.25 | 0.84 / 1.37 | 0.78 / 1.24 |
| `recordFailure()` →DEAD (200) | 0.98 / 1.38 | 0.81 / 1.22 | 0.90 / 1.40 | 0.83 / 1.19 | 0.84 / 1.33 | 0.82 / 1.23 |

- 후보 인덱스로 인한 쓰기 비용 증가는 이 표본에서 두 기준선의 차이(측정 변동)보다 작아 구분되지 않았다. A에서 `publish` 최대 75ms·`recordFailure` 최대 67ms가 한 번씩 있었고(p99는 1.7·2.0ms) 원인은 확인하지 않았다. 인덱스 유지 비용이 0이라는 뜻은 아니다(부분 인덱스 대상 상태로 들어가고 나갈 때 인덱스 항목이 추가된다).
- **relay 선점(`claim`) 자체가 약 38ms**: 선점 SELECT가 `outbox_events_pkey`를 id 순으로 훑으며 PUBLISHED·미래 재시도 행 약 10만 개를 Filter로 버린다(EXPLAIN 34.6~37.6ms, 모든 변형 같은 계획 — 후보 인덱스를 쓰지 않음, 영향 없음). 이번 범위 밖의 별도 병목 후보로 기록만 한다.

## 7. 정합성

변형 6개의 지문이 모두 같았다(`fingerprints identical: true`): `PendingAnalysis` 결과(대기 없음 false·PENDING true·PROCESSING true·미래 재시도 true·FORECAST만 false·backlog 사용자 true), 정합성 상태(없음 `[false]`·미발견 DEAD 추가 `[true]`, 변형 간 동일 — 단 측정 코드가 `queryForMap`을 써서 이름 없는 세 열이 한 키로 합쳐져 **세 값 중 하나만 지문에 들어갔다**. 세 값 전부의 동일성은 미검증), 예측·런웨이·급여 응답 본문(`computedAt` 제외), 사용자 PENDING 시 503. 다른 사용자 backlog는 측정 사용자 결과에 영향이 없었다. relay 선점 계획·순서(`ORDER BY o.id`)는 변형과 무관하게 같았다. 기존 자동 테스트는 Flyway 스키마(후보 인덱스 없음)에서 돌기 때문에 인덱스 영향을 검증하지 못하므로 이번에 다시 실행하지 않았다.

## 8. DEAD 인덱스(D)

정합성 SQL: baseline JDBC p50 2.59ms → D 0.13ms(EXPLAIN 1.39 → 0.12ms, Buffers 441 → 27). 그러나 예측 API p50은 baseline2 110.0 → D 109.6ms로 변동 범위 안이다. 현재 데이터(DEAD 5,005행)에서는 **필요성 낮음**. DEAD가 크게 쌓이는 운영 상황(정리 정책·복구 실패 누적)을 측정한 뒤 다시 판단한다.

## 9. 추천 (적용은 별도 승인)

**추천: 2번 — 사용자별 PENDING·PROCESSING 부분 인덱스 1개 (후보 A)**

```sql
CREATE INDEX idx_outbox_user_pending ON outbox_events (user_id) WHERE status IN ('PENDING', 'PROCESSING');
```

- 근거: `PendingAnalysis` SQL 29ms → 0.04ms(p50), 예측 계열 API p50 약 42~52% 감소(5만, 로컬·WireMock), generic plan에서도 사용, 실제 요청에서 사용 확인, 쓰기 비용 차이 측정 변동 안, 크기 152 kB(이 데이터), 결과 동일.
- A를 C보다 권하는 이유: 성능 차이가 없고(0.04 vs 0.07ms), C는 SQL의 `event_type` 목록과 술어가 정확히 같아야만 쓰여 분석 이벤트 종류가 바뀌면 조용히 Seq Scan으로 돌아갈 위험이 있다. B는 키가 하나 더 길어 크기만 크고 이점이 없었다.
- 중복 검토: A는 `idx_outbox_user_processing`(PROCESSING만)을 포함하는 범위다. 기존 인덱스를 지우거나 바꾸는 것은 relay 쿼리 계획 확인이 필요하므로 이번 추천에 넣지 않았다(relay 선점의 NOT EXISTS는 이번 측정에서 `idx_outbox_lease`를 썼다).
- 한계: 대기 이벤트가 많은 사용자(같은 사용자 PENDING 수천 건)에서는 EXISTS가 첫 행에서 멈추므로 문제가 없다고 보지만 측정하지 않았다. 운영 분포·실제 Python·relay 동시 실행은 미검증.
- V6 적용 순서 제안: 별도 승인 → V6 마이그레이션(위 DDL 하나) → `FlywayMigrationTest`·관련 통합 테스트·이 비교 측정 재실행 → 전체 회귀(P6-7).
