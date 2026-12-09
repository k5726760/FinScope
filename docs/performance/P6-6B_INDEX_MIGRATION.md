# P6-6b outbox 부분 인덱스 V6 적용·검증 (2026-12-02)

> 테스트 전용 DB `soloproject_test`에만 적용했다. **개발 DB `soloproject`에는 적용하지 않았다**(접속도 하지 않음). 로컬 PC·합성 데이터·WireMock 결과이며 운영 성능이 아니다.
> P6-6a 비교 결과(`P6-6A_INDEX_COMPARISON.md`)와 이번 V6 실제 적용 결과를 구분해 적는다.

## 1. 채택과 마이그레이션

- 채택: P6-6a **후보 A**. 후보 B(`(user_id, event_type)`)는 크기만 크고 이점 없음, C(`event_type` 술어 포함)는 성능 차이 없이 SQL 술어와 정확히 같아야만 쓰이는 위험, D(DEAD)는 API 효과 없음 → 적용하지 않음.
- 파일: `backend/src/main/resources/db/migration/V6__outbox_user_pending_index.sql` (신규 1개, V1~V5 미수정)

```sql
CREATE INDEX idx_outbox_user_pending ON outbox_events (user_id) WHERE status IN ('PENDING', 'PROCESSING');
```

- 이름은 기존 `idx_outbox_*` 규칙을 따랐다(P6-6a 측정 때는 `p66a_a_user_pending`). `IF NOT EXISTS`·`CONCURRENTLY`를 쓰지 않았다(기존 Flyway 트랜잭션 방식 유지, 같은 이름이 있으면 실패하게 둠).
- 실제 정의(`pg_get_indexdef`): `CREATE INDEX idx_outbox_user_pending ON public.outbox_events USING btree (user_id) WHERE ((status)::text = ANY ((ARRAY['PENDING'::character varying, 'PROCESSING'::character varying])::text[]))`, `indisvalid = true`, `indisready = true`, `indisunique = false`, 키 열 `user_id` 하나.

## 2. 마이그레이션 검증

| 경로 | 방법 | 결과 |
|---|---|---|
| 기존 테스트 DB V5 → V6 | V6 파일 추가 뒤 첫 테스트 컨텍스트 시작(Flyway 자동 migrate) | 로그 "Current version of schema public: 5" → "Successfully applied 1 migration … now at version v6". V1~V5의 `installed_on`(2026-12-01)·체크섬 그대로, V6 checksum −1085243037 success |
| V5 → V6 업그레이드(데이터 있음) | 신규 `V6OutboxPendingIndexMigrationTest`: clean → target 5 → PENDING·PROCESSING·PUBLISHED·DEAD 행 → migrate·validate | 행 전체·전체 제약 정의 동일, V1~V5 체크섬 동일, 인덱스 = 기존 7개 + 새 1개, 정의·유효 상태 확인, 다시 migrate 시 실행 0건 |
| 빈 스키마 V1~V6 | 기존 `FlywayMigrationTest`(clean 후 전체 적용·validate) | 5/5 PASS |
| 실제 바인딩·generic plan | `V6OutboxPendingIndexMigrationTest`: 다른 사용자 20,000행 + ANALYZE | PreparedStatement EXPLAIN과 `PREPARE` + `plan_cache_mode = force_generic_plan`(세션 설정) 모두 `idx_outbox_user_pending` 사용, Seq Scan 없음 |

- 검증 종료 후 테스트 DB 상태: Flyway V1~V6 성공, outbox 인덱스 8개(기존 7 + V6), `p66a_*` 0개, 데이터 0행, 세션 0. V6 인덱스는 Flyway 관리 인덱스라 지우지 않았다.

## 3. 정합성 세 값과 분석 대기

`AnalysisIntegrityReader.State`의 세 값(클래스 Javadoc 정의):
- `analysisUnresolved`: 현재 단계가 분류·이상 판정이고 WAITING·IN_PROGRESS·MANUAL·EXHAUSTED인 복구 행, 또는 연결되지 않은 분류·이상 판정 DEAD.
- `forecastRefreshFailed`: 현재 단계가 FORECAST이고 WAITING·MANUAL·EXHAUSTED인 행, `forecast_requests >= 2`인 AWAITING_FORECAST 행, 또는 연결되지 않은 FORECAST DEAD.
- `forecastRecoveryOpen`: 현재 단계가 FORECAST인 미완료(COMPLETED 아님) 행 또는 연결되지 않은 FORECAST DEAD.

P6-6a 지문은 `queryForMap`이 이름 없는 세 열을 한 키로 합쳐 **세 값 중 하나만** 담았다(한계 그대로 유지). 이번에 신규 `AnalysisStateContractIntegrationTest`(9건, V6가 있는 스키마)가 상태마다 대기 여부와 세 값을 각각 단정했다. 기대값은 위 정의에서 독립적으로 정했다. **9/9 PASS**:

| 상태 | 대기 | 세 값 |
|---|---|---|
| PUBLISHED만 | false | F·F·F |
| 분류 PENDING / 이상 판정 PROCESSING / 미래 재시도 PENDING | true | F·F·F |
| FORECAST PENDING·PROCESSING만 | false | F·F·F |
| 연결 안 된 분류 DEAD | **false**(DEAD는 대기를 막지 않음) | T·F·F |
| 분류 DEAD + COMPLETED 복구 | false | F·F·F |
| 이상 판정 복구 WAITING·MANUAL·EXHAUSTED | false | T·F·F |
| 복구 IN_PROGRESS(활성 이벤트 PENDING) | true | T·F·F |
| 연결 안 된 FORECAST DEAD, FORECAST 복구 WAITING·MANUAL·EXHAUSTED | false | F·T·T |
| FORECAST 복구 COMPLETED | false | F·F·F |
| AWAITING_FORECAST `forecast_requests` 1 / 2 | false | F·F·T / F·T·T |
| 다른 사용자가 위 상태 + PENDING 2,000건 | 그 사용자 true·T·T·T, **나 false·F·F·F** | |

- 인덱스 적용 "전" 세 값 전체의 비교 기준은 없다(삭제 금지라 같은 세션 비교 불가). 대신 정의에서 도출한 기대값과 실제 SQL 결과가 일치함을 확인했다.
- 503(`ANALYSIS_IN_PROGRESS`)·409(`DATA_CHANGED`)·사용자 격리·버전 정합성: 기존 `ForecastApiIntegrationTest` 15/15, `ForecastProvider*` 37/37(V6 스키마) PASS. V6 측정의 사용자 PENDING 시 503 100/100.

## 4. V6 적용 후 대표 성능 (`P6V6IndexMeasurement`, 옵트인 `P6_V6_MEASURE=true`)

데이터·방법은 P6-6a와 같다(outbox 126,055행, backlog 사용자 200명, 측정 사용자 거래 5만·작은 사용자 1천·다른 사용자 5만, WireMock, 워밍업 20회 뒤 100회). 후보를 만들지 않고 Flyway V6 인덱스를 그대로 쓴다. 측정 코드는 P6-6a 코드를 복사해 변형 루프만 없앴다(그래서 원문 첫 줄 제목과 "(no candidate index)" 표기가 P6-6a 문구 그대로 남았다 — V6 인덱스가 있는 상태다, 인덱스 목록으로 확인). 2회 실행했다.

| 항목 | P6-6a baseline / baseline2 | P6-6a 후보 A | **V6 1회차** | **V6 2회차** |
|---|---|---|---|---|
| `PendingAnalysis` JDBC p50 / p95 (500회) | 29.26 / 31.43 · 29.31 / 31.19 | 0.04 / 0.08 | **0.06 / 0.17** | **0.09 / 0.28** |
| `GET /forecast` 5만 p50 / p95 | 132.5 / 157.5 · 110.0 / 155.3 | 63.8 / 99.3 | **74.1 / 115.6** | **90.8 / 137.3** |
| `GET /runway` 5만 p50 | 132.3 · 112.2 | 64.4 | 85.6 | 92.5 |
| `POST /runway/simulations` 5만 p50 | 132.2 · 110.8 | 64.2 | 75.9 | 87.4 |
| `POST /salary-simulations` 5만 p50 | 134.1 · 114.1 | 67.1 | 80.8 | 87.7 |
| `GET /forecast` 1천 p50 / p95 | 68.2 · 34.9 | 8.1 / 9.2 | 9.5 / 48.6 | 12.2 / 19.7 |
| 503 p50 | 18.2 · 16.7 | 4.6 | 6.6 | 5.9 |
| 같은 사용자 동시 10, 5만 p50 / p95 | 304.5 / 437.7 · 297.4 / 418.3 | 221.2 / 313.4 | **484.3 / 681.9** | **495.7 / 665.5** |
| 실제 요청의 V6 `idx_scan` (API 구간) | — | 1,955 | 1,455 | 1,477 |
| 인덱스 크기 | — | 152 kB (데이터 뒤 CREATE) | 172 kB (인덱스가 있는 상태에서 데이터 INSERT) | 같음 |

- 모든 시간 측정 100% 성공, Analytics HTTP 요청 수 = 요청 수(가짜 예측기 호출 카운터), 업무 SQL 10문장(그중 `PendingAnalysis` 2·정합성 1)으로 P6-6a와 같다. 정합성 지문 `caae2498`이 P6-6a 6개 변형과 같다.
- EXPLAIN(원문 `p6b-v6-explain.txt`): 상태 5종·backlog 사용자 모두 `Index Scan using idx_outbox_user_pending`(Index Cond `user_id`), generic plan `Index Cond: (user_id = $1)`.
- **해석:** SQL 단위 개선(29ms → 0.06~0.09ms)은 그대로 재현됐다. 단일 요청 API p50은 P6-6a 기준선보다 낮지만 P6-6a 후보 A보다 10~27ms 높았고, **동시 10 요청은 P6-6a 기준선보다도 느렸다**(약 490ms vs 300ms). 두 V6 실행 모두 다른 데스크톱 앱이 돌고 있었고(측정 직후 CPU 부하 약 50%), 정합성 SQL(V6와 무관) p95도 3.5~5.8ms로 P6-6a(3.1ms)보다 높았다. 인덱스가 동시 처리에 영향을 주는 경로는 코드·계획상 보이지 않지만, V6 인덱스를 지운 같은 세션 기준선을 만들 수 없어(삭제 금지) **원인은 확정하지 못했다**. 동시 요청 성능 개선은 이번에 확인되지 않았다.
- 쓰기 비용(V6 1·2회차 p50): INSERT 0.53·0.64, claim 40.2·37.1, publish 1.25·0.98, →PENDING 1.48·1.33, →DEAD 1.54·1.32ms. P6-6a(0.40~0.76 / 37.6~38.3 / 0.63~0.80 / 0.78~0.99 / 0.81~0.98ms)보다 약간 높지만 같은 환경 변동이 섞여 인덱스 비용으로 단정할 수 없다.

## 5. 기존 테스트 (V6 스키마)

선택 실행 44개 결과 파일·256건: **PASS 255 / FAIL 1 / ERROR 0 / SKIP 0**. 실패: `OutboxRelayConfigTest$Enabled.schedulerExistsWithOneWorkerAndProcessesWithTheProductionHandlers`(이벤트가 PUBLISHED가 아니라 PENDING). 같은 클래스 단독 재실행 3회: PASS·PASS·**FAIL** → 간헐 실패. 실패 로그에 relay 처리 기록이 없다. 테스트가 `submitIdleWorkers() <= 1`(0 허용) 뒤 활성 작업자가 0이 될 때까지만 기다리므로, 컨텍스트 시작 직후 `@Scheduled` tick의 작업자가 이벤트 INSERT 전에 선점을 끝낸 경우 이벤트가 처리되지 않은 채 단정에 도달할 수 있다(코드 분석, 재현 확정 아님). V6 없이 같은 테스트를 돌릴 수 없어 기존 결함이라고 확정하지 못했다. 테스트 수정은 승인 범위 밖이라 하지 않았다.

## 6. 남은 것

- `OutboxRelayConfigTest$Enabled` 간헐 실패 원인 확정·수정(별도 승인).
- 동시 요청 p50이 P6-6a보다 느린 원인(환경 통제된 재측정 필요).
- 마이그레이션 폴더 `README.md` 표에 V6 행 추가(이번 승인 범위 밖).
- relay 선점 SELECT 약 35~38ms(PK 순회) — P8 성능 검토 후보 유지.
- 개발 DB V6 적용(다음 `bootRun` 때 자동 적용되므로 별도 승인 필요), relay·조회 API 동시 실행, 실제 FastAPI 비용 — 미검증 유지.

## 7. 후속 보완 (2026-12-02, 사용자 승인: 간헐 실패 분석·테스트 수정, 동시 요청 재측정, README)

위 §1~§6 기록은 그대로 둔다. 아래는 같은 날 후속 실행 결과다. 증거 사본: `%TEMP%\p66c\`(evidence·classruns·fixedruns·sel256-xml·conc-result·임시 테스트 사본).

### 7.1 `OutboxRelayConfigTest$Enabled` 간헐 실패

- 실패: `schedulerExistsWithOneWorkerAndProcessesWithTheProductionHandlers`, `OutboxRelayConfigTest.java:128`의 `isEqualTo("PUBLISHED")`(실제 PENDING), `AssertionFailedError`. 당시 JUnit XML은 이후 측정 실행이 `build/test-results`를 덮어써 남아 있지 않다(Gradle 로그 `run2.log`·`relaycfg3.log`만 보존). 로그에 relay 처리 기록이 없었다.
- 확인한 사실: `poll-interval=1h`인 `fixedDelay` `@Scheduled` tick은 컨텍스트가 시작되면 곧바로 한 번 실행된다. 임시 진단에서 8개 새 컨텍스트 모두 tick `SUCCESS`, 테스트 본문보다 111~551ms 앞섰다(`ScheduledTaskHolder`의 마지막 실행 결과).
- 원인(테스트의 잘못된 실행 순서 가정): 원래 테스트는 이벤트 INSERT 뒤 `submitIdleWorkers()`를 한 번만 부르고 0도 허용(`<= 1`)한 다음, 활성 작업자가 0이 될 때까지만 기다렸다. 시작 tick의 작업자가 INSERT 전에 빈 선점을 마친 뒤 ① 아직 실행 중이면 제출은 0(칸 사용 중), ② 칸 표시는 지웠지만 스레드가 실행기(스레드 1·`SynchronousQueue`)로 돌아가기 전이면 제출은 거절되어 0이다. 어느 쪽이든 이벤트를 처리할 작업자가 없어 PENDING으로 단정에 도달한다. 운영 계약은 둘 다 "다음 polling에서 다시 시도"이고 이벤트는 DB에 남는다 → **운영 코드 결함 아님**(운영 코드 변경 없음).
- P5 사례와 관계: ②는 P5 `OutboxRelaySchedulerUnitTest` 안정화(PLAN P5 기록)와 같은 메커니즘이다. ①(앞 tick이 빈 선점 뒤 아직 실행 중)은 이번에 따로 확인한 경우다. 원래 실패가 ①·② 중 어느 것이었는지는 당시 진단 정보가 없어 **확정하지 못했다**. V6와 관계된 경로(SQL·인덱스)는 없지만, V6 없이 같은 조건을 돌리지 않았으므로 V6 이전부터 있던 문제라고 확정하지 않는다.
- 자연 재현: 실패하지 않았다(새 컨텍스트 40회 ×2 = 80/80, 클래스 단독 12/12 PASS). 원래 실패 때는 다른 앱 부하가 있었다.
- 결정적 재현(임시 테스트, 삭제): 실제 relay 빈(운영 처리기)과 운영 실행기 설정으로 스케줄러를 만들고 latch로 ① 구간과 ② 구간(P5와 같은 `TaskDecorator` 방식)을 붙잡았다. 원래 절차: ① 20/20 PENDING(`submitted=0`), ② 20/20 PENDING. 수정 절차: ①·② 각각 20/20 PUBLISHED(첫 제출 0, 다음 polling에서 1).
- 수정(테스트 1개 메서드): INSERT 뒤 polling(제출)을 반복하며 10초 안에 PUBLISHED가 되는지 본다. 매 polling마다 `submitIdleWorkers() <= 1`·`activeWorkers() <= 1`을 단정하고, 원래 단정 `PUBLISHED`와 스냅샷 0건은 그대로, 추가로 끝난 뒤 활성 작업자 0·해당 행 `retry_count = 0`·`last_error`/`claim_token` NULL·`published_at` 있음을 확인한다. 시간 초과면 실패(제출 수락·거절 횟수를 메시지에 남김). 스케줄러를 끄지 않았고 `@Disabled`·예외 무시·무제한 대기 없음. 다른 테스트(비활성 구성·바인딩·풀 4·작업자 상한 단위 테스트)는 바꾸지 않았다.
- 반복 검증: 클래스 단독 10회(각각 새 JVM) 10/10 exit 0(3건씩 실패 0), 임시 `@RepeatedTest(50)`·`@DirtiesContext`로 새 컨텍스트(실제 시작 tick 포함) 50/50 PASS, 강제 인터리빙 수정 절차 40/40. 임시 테스트 3개는 삭제(사본만 보존)했고 기본 테스트 수에 포함하지 않는다. 이 반복 결과는 이 조건의 근거이며 모든 환경에서 간헐 실패가 없다는 보장이 아니다.

### 7.2 선택 실행 256건 재실행

P6-6b §5와 같은 명령(`./gradlew.bat test --rerun --tests` V6·Flyway·V5·Hibernate·SchemaConstraint·TestDatabaseGuard·계약·ForecastProvider 4종·Forecast/Runway/Salary API·`outbox.*`·`recovery.*`·Recovery 5종·ThreeRelayPipeline·CleanupJobs·OutboxRetentionConcurrency·ForecastSafetyBatch): 결과 파일 44개, **256건 PASS 256 / FAIL 0 / ERROR 0 / SKIP 0**, Gradle exit 0. 새 테스트 없음(같은 256건).

### 7.3 동시 요청 재측정 (`P6V6IndexMeasurement.concurrencyRecheck`, 옵트인 `P6_V6_CONC=true`)

- 조건: V6 유지, P6-6a·P6-6b와 같은 데이터 규칙(거래 101,000 = 5만·1천·5만, outbox 126,055, 복구 1,005, backlog 사용자 200), 같은 WireMock 가짜 예측기, Hikari 10, 테스트 JVM 힙 512MB(설정 변경 없음), 8 논리 CPU. 측정 전 시스템 CPU 28~62%(다른 데스크톱 앱 실행 중, 종료하지 않음), 가용 메모리 약 2.3GB. 준비 요청 30회 뒤 3라운드. 다른 사용자 동시 측정은 마지막에 5만 사용자 8명을 더 넣어(거래 501,000) 2라운드.
- 계측(테스트 코드만): 50ms 표본(시스템·JVM CPU, Hikari 활성·대기, 힙), 구간 차이(스레드 묶음별 CPU 시간, GC 횟수·시간, `pg_stat_database.active_time`·커밋, 통계 반영을 위해 11초 뒤 읽음), WireMock serve 이벤트(본문 크기·처리 시간). 결과 `build/reports/p6b2-concurrency.txt`(기존 `p6b-v6-index.txt`를 덮어쓰지 않음).

| 구간 | n | 성공 | p50 | p95 | p99 | max (ms) | 처리량 | 시스템 CPU 평균/최대 |
|---|---|---|---|---|---|---|---|---|
| 단일 5만 R1/R2/R3 | 50 | 100% | 82.7 / 74.6 / 67.5 | 118.7 / 104.2 / 94.6 | 129.7 / 119.0 / 105.8 | 129.7 / 119.0 / 105.8 | 11.4~13.8/s | 43~49% / 50~67% |
| 같은 사용자 c=5 R1/R2/R3 | 50 | 100% | 133.9 / 114.8 / 123.3 | 204.9 / 185.5 / 192.7 | 263.6 / 233.8 / 248.6 | 같음 | 34.0~39.1/s | 72~73% / 99~100% |
| 같은 사용자 c=10 R1/R2/R3 | 100 | 100% | **236.7 / 278.3 / 249.8** | 421.4 / 482.6 / 376.7 | 563.8 / 597.2 / 474.8 | 614.8 / 646.5 / 503.3 | 33.1~36.5/s | 76~84% / 100% |
| 단일 5만(사용자 o) D1/D2 | 50 | 100% | 69.1 / 67.0 | 98.7 / 92.8 | 112.4 / 149.4 | 같음 | 13.3~14.0/s | 42~48% |
| 다른 사용자 c=10 D1/D2 | 100 | 100% | 236.9 / 244.7 | 362.5 / 381.0 | 411.8 / 463.6 | 448.8 / 505.0 | 37.5~39.3/s | 82~88% / 100% |

- 모든 구간 Analytics HTTP 수 = 요청 수, 서킷 CLOSED.
- 비교(같은 사용자 c=10 p50): P6-6a 기준선 297~305ms, P6-6a 후보 A 221ms, V6 1·2차 484·496ms → **이번 236.7~278.3ms**. 같은 V6 인덱스·같은 데이터에서 앞선 V6 측정보다 약 2배 빨라졌으므로, 앞선 484·496ms를 V6 인덱스 탓으로 볼 근거는 없다(앞선 측정의 정확한 원인은 기록이 없어 미확정). 단일 p50 67~83ms는 P6-6a 기준선 110~132보다 낮고 후보 A 63.8과 비슷하다(R1은 준비 직후라 높음).
- 자원 계측:
  - 동시 요청은 **CPU 포화**: c=5·c=10 모두 처리량이 약 33~39 req/s에서 멈추고 시스템 CPU 최대 100%(평균 72~88%, 다른 앱 포함). c=10 지연 ≈ 10 ÷ 처리량(약 0.27초)으로 대기열 지연과 맞는다.
  - 같은 사용자 c=10과 다른 사용자 c=10의 p50이 같은 수준(237~278 vs 237~245ms)이고 Hikari 대기 스레드는 모든 구간 최대 0 → **같은 사용자 잠금 경합·연결 풀 대기는 관찰되지 않았다**.
  - 요청당 JVM CPU 105~153ms: Spring 요청 스레드 16~28ms, WireMock Jetty 16~27ms, 부하 클라이언트 1~7ms, 분류되지 않은 Java 스레드 10~58ms, 스레드 밖(GC·JIT 등) 약 35~80ms/req. Analytics 요청 본문은 요청당 약 3.1MB(거래 5만 건 직렬화).
  - GC: c=10 구간마다 79~118회·451~692ms, 힙 최대 469~490MB/512MB. 단일 구간은 31~60회·82~142ms. 큰 요청 본문의 생성·파싱이 힙과 GC 부담의 주된 후보다(직렬화 비용 자체는 운영 코드 계측 없이 분리 측정하지 않았다 → 미측정).
  - DB `active_time`: 단일 31~44ms/req, c=5 55~62ms/req, c=10 118~194ms/req. DB도 같은 PC에서 CPU를 나눠 쓰므로 동시 구간에서 늘어난다. `blks_read` 거의 0(캐시 안).
  - WireMock 처리 시간: serve 이벤트의 `processTime`·`serveTime`이 대부분 0ms(정밀도 ms, 본문 수신·변환 시간이 포함되지 않는 것으로 보임) → **유효한 측정으로 보지 않는다**. WireMock 비용은 Jetty 스레드 CPU 시간으로만 본다.
- 확인하지 못한 것: OS 단위 프로세스별 CPU(다른 앱·PostgreSQL 분리), PostgreSQL 내부 대기 이벤트, JSON 직렬화 단독 비용, V6 없는 같은 세션 기준선(인덱스 삭제 금지). 이번 결과는 V6가 동시 요청을 느리게 한다는 근거가 없다는 것까지이며, V6 덕분에 동시 요청이 빨라졌다는 인과도 같은 세션 기준선이 없어 확정하지 않는다.
- 실행: `P6_V6_CONC=true ./gradlew.bat test --tests 'com.soloproject.backend.analysis.forecast.P6V6IndexMeasurement'` → exit 0, `concurrencyRecheck` PASS(`compare`는 옵트인 없음 SKIP), 238.4초, WireMock 정지 17ms, TRUNCATE 정리, 남은 Java 프로세스는 기존 Gradle 데몬뿐.

### 7.4 README와 남은 것

- 마이그레이션 폴더 `README.md` 표에 V6 행 추가(V1~V5 행 그대로, 개발 DB 미적용 명시).
- 남은 것: relay 선점 SELECT 약 35~38ms(P8 후보), 개발 DB V6 적용(별도 승인), relay·조회 API 동시 실행, 실제 FastAPI 비용, HTTP 송신 스레드 트랜잭션 상태, 큰 Analytics 요청 본문(약 3.1MB)·GC 부담(성능 개선은 별도 승인), P6-6a의 세 값 전체 적용 전후 직접 비교 없음(V6 뒤 9건 독립 계약 검증과 구분).
