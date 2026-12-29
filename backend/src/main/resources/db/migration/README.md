# Flyway 마이그레이션

- `V1__init.sql`부터 추가한다 (SCHEMA §0).
- 검증은 `FlywayMigrationTest`가 테스트 전용 DB에서 한다. Gradle `flywayValidate`는 쓰지 않는다.

| 버전 | 파일 | 내용 |
|---|---|---|
| V1 | `V1__init.sql` | 9개 테이블·제약·인덱스 (P1) |
| V2 | `V2__import_warnings.sql` | `import_batches.warnings JSONB` + CHECK (P3) |
| V3 | `V3__widen_analysis_precision.sql` | `transactions.anomaly_score` `NUMERIC(8,3)` → `NUMERIC(18,3)`, `monthly_pattern_snapshots.variable_daily_average` `NUMERIC(15,2)` → `NUMERIC(17,2)` (P5 5-1). 정수부만 넓히고 scale·NULL 여부·제약·인덱스는 그대로. 기존 값 보존 |
| V4 | `V4__extend_forecast_snapshots.sql` | `monthly_pattern_snapshots`에 `long_term_monthly_expense BIGINT NULL`(0 ~ 2^53 − 1)·`coverage_ratio NUMERIC(5,2) NULL`(0.00 ~ 1.00) + 범위 CHECK 2개 + 둘 다 NULL이거나 둘 다 값인 `ck_snapshot_v4_pair` (P5 5-6 F7). 목적: 외부 예측 API·런웨이에 필요한 Analytics 응답 값을 그대로 저장(반올림된 일평균으로 다시 계산하지 않음). 기존 행은 NULL로 남고 0·계산값을 채우지 않는다(NULL = V4 전 스냅샷, 5-7 폴백이 완전한 결과로 보지 않음). 기존 UNIQUE·CHECK·FK·인덱스 그대로. 검증: `FlywayMigrationTest`(빈 스키마 V1~V4, V3 → V4 업그레이드에서 기존 값·NULL·제약·인덱스·V1~V3 체크섬 보존, validate), `SchemaConstraintTest`(경계·범위 밖·한쪽 NULL 거부). |
| V5 | `V5__outbox_recovery.sql` | `outbox_events.dead_at TIMESTAMPTZ NULL` + `ck_outbox_dead_at`(DEAD에만) + `uq_outbox_event_user (event_id, user_id)` + `idx_outbox_dead`, 신규 `outbox_recoveries`(root당 1행, 복합 FK로 같은 사용자 이벤트만, 상태별 NULL CHECK, `idx_recovery_due`·`idx_recovery_open`) (P5 5-8 M1). 기존 DEAD의 `dead_at`은 소급하지 않는다(NULL). 기존 컬럼 의미·데이터 그대로. 검증: `FlywayMigrationTest`(빈 스키마 V1~V5), `V5RecoveryMigrationTest`(V4 → V5 업그레이드에서 기존 DEAD·PUBLISHED·체크섬 보존, 모든 CHECK의 NULL 경계, 복합 FK·NO ACTION·연쇄 삭제). |
| V6 | `V6__outbox_user_pending_index.sql` | `outbox_events`에 사용자별 분석 대기 부분 인덱스 `idx_outbox_user_pending (user_id) WHERE status IN ('PENDING', 'PROCESSING')` 1개만 추가 (P6-6b). 목적: 예측 조회의 분석 대기 확인(`PendingAnalysis`) SQL이 outbox 전체를 Seq Scan하지 않고 사용자 조건으로 찾게 한다(근거 `docs/performance/P6-6A_INDEX_COMPARISON.md` 후보 A). 테이블·컬럼·제약·데이터·기존 인덱스는 바꾸지 않는다. 검증: `FlywayMigrationTest`(빈 스키마 V1~V6), `V6OutboxPendingIndexMigrationTest`(V5 → V6 업그레이드에서 기존 행·제약·V1~V5 체크섬·기존 인덱스 7개 보존, 인덱스 정의·유효 상태, 실제 바인딩·generic plan 사용). |
| V7 | `V7__users_token_version.sql` | 회원의 `token_version`(이전 로그인 토큰 거부)과 이메일 인증 시각 |
| V8 | `V8__account_tokens.sql` | 이메일 인증과 비밀번호 재설정 토큰(해시만 저장) |
| V9 | `V9__admin_audit_logs.sql` | 관리자 감사 기록 |
| V10 | `V10__notices.sql` | 공지사항 |
| V11 | `V11__maintenance.sql` | 점검 안내와 점검 모드 |
| V12 | `V12__income_types.sql` | 주급, 일급, 소득 없음 유형과 근무 요일 |
| V13 | `V13__irregular_income.sql` | 비정기 소득과 예상 월 소득 |
| V14 | `V14__users_nickname.sql` | 닉네임과 프로필 버전 |
| V15 | `V15__users_profile_image.sql` | 프로필 사진 키와 변경 시각 |
| V16 | `V16__admin_audit_logs_account_withdrawal.sql` | 감사 기록에 회원 탈퇴 추가 |

- 적용된 마이그레이션 파일은 고치지 않는다(체크섬이 바뀌면 `validate`가 실패한다). 변경은 새 버전으로 추가한다.
