package com.soloproject.backend.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import com.soloproject.backend.support.PostgresIntegrationTest;

/**
 * V1 스키마의 제약이 잘못된 행을 거부하는지 확인한다 (SCHEMA §1~9, AGENTS §8 "CHECK 작성 규칙", §9.2 제약).
 * 특히 NULL이 들어가 CHECK 결과가 NULL이 되는 경우(v3 허점)를 각각 넣어 본다.
 * 거부 사유는 오류 메시지에 들어 있는 제약 이름으로 확인한다(서버 메시지 언어와 무관).
 */
class SchemaConstraintTest extends PostgresIntegrationTest {

    private NamedParameterJdbcTemplate named;
    private long userId;

    @BeforeEach
    void setUp() {
        named = new NamedParameterJdbcTemplate(jdbcTemplate);
        userId = insertUser("owner@example.com");
    }

    // ===================================================================== helpers

    private long insertUser(String email) {
        return jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES (?, 'x', 'ROLE_USER') RETURNING id", Long.class, email);
    }

    private long insert(String table, Map<String, Object> values) {
        String cols = String.join(", ", values.keySet());
        String params = values.keySet().stream().map(k -> ":" + k).collect(Collectors.joining(", "));
        String returning = table.equals("financial_profiles") ? "user_id" : "id";
        return named.queryForObject("INSERT INTO " + table + " (" + cols + ") VALUES (" + params + ") RETURNING "
                + returning, values, Long.class);
    }

    private static Map<String, Object> with(Map<String, Object> base, Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>(base);
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private void assertRejected(String constraint, String table, Map<String, Object> values) {
        assertThatThrownBy(() -> insert(table, values))
                .as("expected %s to reject %s", constraint, values)
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining(constraint);
    }

    /** NUMERIC 정밀도 초과: PostgreSQL SQLSTATE 22003 (numeric_value_out_of_range) */
    private void assertNumericOverflow(String table, Map<String, Object> values) {
        assertThatThrownBy(() -> insert(table, values))
                .as("expected numeric overflow for %s", values)
                .isInstanceOf(DataAccessException.class)
                .satisfies(e -> assertThat(sqlState(e)).isEqualTo("22003"));
    }

    private static String sqlState(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql) {
                return sql.getSQLState();
            }
        }
        return null;
    }

    private void assertAccepted(String table, Map<String, Object> values) {
        assertThatCode(() -> insert(table, values)).as("valid row %s", values).doesNotThrowAnyException();
    }

    // ===================================================================== users

    @Nested
    class Users {
        @Test
        void rejectsInvalidRoleAndCaseInsensitiveDuplicateEmail() {
            assertThatThrownBy(() -> jdbcTemplate.update(
                    "INSERT INTO users (email, password_hash, role) VALUES ('r@example.com', 'x', 'ROLE_ROOT')"))
                    .hasMessageContaining("ck_users_role");
            assertThatThrownBy(() -> insertUser("OWNER@Example.com")).hasMessageContaining("uq_users_email_lower");
        }

        /**
         * PY Y1 V14 (SCHEMA §13.1, AGENTS §8): nickname은 NULL 허용, 2~12자·공백 없음만 DB가 확인한다(허용 문자·예약어는 앱). profile_version은
         * NOT NULL·0 이상. NULL을 넣어도 CHECK가 통과시키지 않는지(NOT NULL)·경계 행을 직접 넣어 확인한다.
         */
        @Test
        void nicknameCheckAllowsNullAndTwoToTwelveCharactersWithoutSpaces() {
            jdbcTemplate.update("UPDATE users SET nickname = NULL WHERE id = ?", userId);
            for (String ok : new String[] {"가나", "ab", "핀플래너", "a".repeat(12), "가".repeat(12), "a_b-1", "admin"}) {
                assertThatCode(() -> jdbcTemplate.update("UPDATE users SET nickname = ? WHERE id = ?", ok, userId))
                        .as(ok).doesNotThrowAnyException();
            }
            for (String bad : new String[] {"", "a", "가", "a b", "가\t나", "가\n나", " ab", "ab "}) {
                assertThatThrownBy(() -> jdbcTemplate.update("UPDATE users SET nickname = ? WHERE id = ?", bad, userId))
                        .as("[" + bad + "]").hasMessageContaining("ck_users_nickname_format");
            }
            // 13자 이상은 CHECK보다 먼저 컬럼 타입 VARCHAR(12)가 거부한다(SQLSTATE 22001 string_data_right_truncation)
            for (String tooLong : new String[] {"a".repeat(13), "가".repeat(13)}) {
                Throwable t = org.assertj.core.api.Assertions.catchThrowable(
                        () -> jdbcTemplate.update("UPDATE users SET nickname = ? WHERE id = ?", tooLong, userId));
                assertThat(t).as(tooLong).isNotNull();
                assertThat(((java.sql.SQLException) org.springframework.core.NestedExceptionUtils.getMostSpecificCause(t)).getSQLState())
                        .as(tooLong).isEqualTo("22001");
            }
            assertThat(jdbcTemplate.queryForObject("SELECT nickname FROM users WHERE id = ?", String.class, userId)).isEqualTo("admin");   // 마지막 허용 값 그대로(거부된 UPDATE는 반영 안 됨)
            assertThatThrownBy(() -> jdbcTemplate.update(
                    "INSERT INTO users (email, password_hash, role, nickname) VALUES ('n1@example.com', 'x', 'ROLE_USER', 'x')"))
                    .hasMessageContaining("ck_users_nickname_format");
            // 중복 허용: 같은 닉네임 두 사용자
            jdbcTemplate.update("UPDATE users SET nickname = '같은이름' WHERE id = ?", userId);
            assertThatCode(() -> jdbcTemplate.update(
                    "INSERT INTO users (email, password_hash, role, nickname) VALUES ('n2@example.com', 'x', 'ROLE_USER', '같은이름')"))
                    .doesNotThrowAnyException();
        }

        @Test
        void profileVersionIsNotNullAndNonNegative() {
            assertThat(jdbcTemplate.queryForObject("SELECT profile_version FROM users WHERE id = ?", Long.class, userId)).isZero();
            assertThatThrownBy(() -> jdbcTemplate.update("UPDATE users SET profile_version = -1 WHERE id = ?", userId))
                    .hasMessageContaining("ck_users_profile_version");
            assertThatThrownBy(() -> jdbcTemplate.update("UPDATE users SET profile_version = NULL WHERE id = ?", userId))
                    .hasMessageContaining("profile_version");
            assertThatThrownBy(() -> jdbcTemplate.update(
                    "INSERT INTO users (email, password_hash, role, profile_version) VALUES ('p1@example.com', 'x', 'ROLE_USER', NULL)"))
                    .hasMessageContaining("profile_version");
            assertThatCode(() -> jdbcTemplate.update("UPDATE users SET profile_version = 9223372036854775807 WHERE id = ?", userId))
                    .doesNotThrowAnyException();
        }

        /**
         * PY Y2 V15 (SCHEMA §13.2, AGENTS §8): 사진 키는 NULL이거나 소문자 UUID + .jpg, 키와 등록 시각은 함께 NULL이거나 함께 값이 있다.
         * NULL 조합(키만·시각만)과 형식 위반 행을 직접 넣어 CHECK가 거부하는지 확인한다(NULL 결과로 통과하는 허점 없음).
         */
        @Test
        void profileImageKeyFormatAndPairAreEnforcedIncludingNulls() {
            String ok = "0f8fad5b-d9cb-469f-a165-70867728950e.jpg";
            assertThat(jdbcTemplate.queryForObject("SELECT num_nonnulls(profile_image_key, profile_image_updated_at) FROM users WHERE id = ?",
                    Integer.class, userId)).isZero();
            assertThatCode(() -> jdbcTemplate.update("UPDATE users SET profile_image_key = ?, profile_image_updated_at = now() WHERE id = ?",
                    ok, userId)).doesNotThrowAnyException();
            assertThatCode(() -> jdbcTemplate.update("UPDATE users SET profile_image_key = NULL, profile_image_updated_at = NULL WHERE id = ?",
                    userId)).doesNotThrowAnyException();
            // 짝 위반: 키만 / 시각만
            assertThatThrownBy(() -> jdbcTemplate.update("UPDATE users SET profile_image_key = ? WHERE id = ?", ok, userId))
                    .hasMessageContaining("ck_users_profile_image_pair");
            assertThatThrownBy(() -> jdbcTemplate.update("UPDATE users SET profile_image_updated_at = now() WHERE id = ?", userId))
                    .hasMessageContaining("ck_users_profile_image_pair");
            assertThatThrownBy(() -> jdbcTemplate.update("INSERT INTO users (email, password_hash, role, profile_image_key) "
                    + "VALUES ('pi1@example.com', 'x', 'ROLE_USER', ?)", ok)).hasMessageContaining("ck_users_profile_image_pair");
            assertThatThrownBy(() -> jdbcTemplate.update("INSERT INTO users (email, password_hash, role, profile_image_updated_at) "
                    + "VALUES ('pi2@example.com', 'x', 'ROLE_USER', now())")).hasMessageContaining("ck_users_profile_image_pair");
            // 형식 위반(시각을 함께 넣어 짝 조건과 분리)
            for (String bad : new String[] {"", "x.jpg", ok.toUpperCase(), ok.replace(".jpg", ".png"), "../" + ok.substring(3),
                    ok.replace("-", ""), " " + ok.substring(1), ok.substring(0, 39) + "x", "0f8fad5b-d9cb-469f-a165-70867728950g.jpg"}) {
                assertThatThrownBy(() -> jdbcTemplate.update(
                        "UPDATE users SET profile_image_key = ?, profile_image_updated_at = now() WHERE id = ?", bad, userId))
                        .as("[" + bad + "]").hasMessageContaining("ck_users_profile_image_key");
            }
            // 40자 초과는 컬럼 타입이 먼저 거부(22001)
            Throwable t = org.assertj.core.api.Assertions.catchThrowable(() -> jdbcTemplate.update(
                    "UPDATE users SET profile_image_key = ?, profile_image_updated_at = now() WHERE id = ?", "a" + ok, userId));
            assertThat(((java.sql.SQLException) org.springframework.core.NestedExceptionUtils.getMostSpecificCause(t)).getSQLState())
                    .isEqualTo("22001");
            assertThat(jdbcTemplate.queryForObject("SELECT num_nonnulls(profile_image_key, profile_image_updated_at) FROM users WHERE id = ?",
                    Integer.class, userId)).isZero();   // 거부된 UPDATE는 반영 안 됨
        }
    }

    // ===================================================================== financial_profiles

    @Nested
    class FinancialProfiles {
        private Map<String, Object> monthly() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("user_id", userId);
            m.put("current_balance", 5_000_000L);
            m.put("balance_as_of", java.sql.Date.valueOf("2019-10-01"));
            m.put("pay_cycle", "MONTHLY");
            m.put("pay_amount", 2_000_000L);
            m.put("payday", 25);
            m.put("pay_anchor_date", null);
            return m;
        }

        @Test
        void acceptsValidMonthlyAndBiweekly() {
            assertAccepted("financial_profiles", monthly());
            long other = insertUser("bi@example.com");
            assertAccepted("financial_profiles", with(monthly(), "user_id", other, "pay_cycle", "BIWEEKLY",
                    "payday", null, "pay_anchor_date", java.sql.Date.valueOf("2019-09-27")));
        }

        @Test
        void rejectsPayCycleFieldMismatchIncludingNulls() {
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles", with(monthly(), "payday", null));
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles",
                    with(monthly(), "pay_anchor_date", java.sql.Date.valueOf("2019-09-27")));
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles",
                    with(monthly(), "pay_cycle", "BIWEEKLY", "payday", null, "pay_anchor_date", null));
        }

        @Test
        void rejectsOutOfRangeValues() {
            assertRejected("ck_fp_current_balance", "financial_profiles", with(monthly(), "current_balance", -1L));
            assertRejected("ck_fp_pay_amount", "financial_profiles", with(monthly(), "pay_amount", -1L));
            assertRejected("ck_fp_payday", "financial_profiles", with(monthly(), "payday", 29));
            assertRejected("ck_fp_pay_cycle", "financial_profiles", with(monthly(), "pay_cycle", "YEARLY"));   // X12: IRREGULAR는 허용됨
        }

        @Test
        void rejectsNegativeTargetSavings() {
            assertRejected("ck_fp_target_savings", "financial_profiles", with(monthly(), "target_savings", -1L));
            // 음수만 막고 0원(목표 없음)은 저장된다
            assertAccepted("financial_profiles", with(monthly(), "target_savings", 0L));
        }

        // ------------------------------------------------------------- V12 소득 유형 (PX X11, SCHEMA §12.6, AGENTS §8 NULL 규칙)

        private Map<String, Object> weekly() {
            return with(monthly(), "pay_cycle", "WEEKLY", "payday", null, "pay_anchor_date", java.sql.Date.valueOf("2019-09-27"),
                    "work_days", null);
        }

        private Map<String, Object> daily() {
            return with(monthly(), "pay_cycle", "DAILY", "payday", null, "pay_anchor_date", null, "work_days", 31);
        }

        private Map<String, Object> none() {
            return with(monthly(), "pay_cycle", "NONE", "pay_amount", 0L, "payday", null, "pay_anchor_date", null,
                    "work_days", null);
        }

        @Test
        void acceptsEveryX11TypeAndTheWorkDayMaskBoundaries() {
            assertAccepted("financial_profiles", weekly());
            for (int mask : new int[] {1, 127, 96}) {
                assertAccepted("financial_profiles", with(daily(), "user_id", insertUser("d" + mask + "@example.com"),
                        "work_days", mask));
            }
            assertAccepted("financial_profiles", with(none(), "user_id", insertUser("none@example.com")));
            // 기존 두 유형(MONTHLY 0원 포함)은 work_days NULL로 그대로 들어간다
            assertAccepted("financial_profiles", with(monthly(), "user_id", insertUser("m0@example.com"), "pay_amount", 0L,
                    "work_days", null));
            assertAccepted("financial_profiles", with(monthly(), "user_id", insertUser("bw@example.com"), "pay_cycle", "BIWEEKLY",
                    "payday", null, "pay_anchor_date", java.sql.Date.valueOf("2019-09-27"), "work_days", null));
        }

        @Test
        void rejectsWorkDayMasksOutsideOneTo127() {
            for (int mask : new int[] {0, 128, -1, 255}) {
                assertRejected("ck_fp_work_days", "financial_profiles", with(daily(), "work_days", mask));
            }
        }

        @Test
        void rejectsX11FieldMismatchesIncludingNulls() {
            // WEEKLY: anchor 필수, payday·work_days 없음
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles", with(weekly(), "pay_anchor_date", null));
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles", with(weekly(), "payday", 25));
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles", with(weekly(), "work_days", 31));
            // DAILY: work_days 필수, payday·anchor 없음
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles", with(daily(), "work_days", null));
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles", with(daily(), "payday", 25));
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles",
                    with(daily(), "pay_anchor_date", java.sql.Date.valueOf("2019-09-27")));
            // NONE: 지급 일정 필드 없음, 금액 0
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles", with(none(), "pay_amount", 1L));
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles", with(none(), "payday", 25));
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles",
                    with(none(), "pay_anchor_date", java.sql.Date.valueOf("2019-09-27")));
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles", with(none(), "work_days", 1));
            // 기존 두 유형에도 work_days를 넣을 수 없다
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles", with(monthly(), "work_days", 31));
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles", with(monthly(), "pay_cycle", "BIWEEKLY",
                    "payday", null, "pay_anchor_date", java.sql.Date.valueOf("2019-09-27"), "work_days", 31));
            // 모든 지급 일정 필드가 NULL인 행은 NONE·IRREGULAR(금액 0)만 통과한다 (NULL 비교로 CHECK를 우회할 수 없다, X12 IRREGULAR 추가)
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles", with(none(), "pay_cycle", "WEEKLY"));
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles", with(none(), "pay_cycle", "DAILY"));
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles", with(none(), "pay_cycle", "MONTHLY"));
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles", with(none(), "pay_cycle", "BIWEEKLY"));
        }

        // ------------------------------------------------------------- V13 비정기 소득 (PX X12, SCHEMA §12.7, AGENTS §8 NULL 규칙)

        private Map<String, Object> irregular(Long expected) {
            return with(none(), "pay_cycle", "IRREGULAR", "expected_monthly_income", expected);
        }

        @Test
        void acceptsIrregularWithNullZeroOrMaximumExpectedIncomeAndExistingTypesWithNull() {
            assertAccepted("financial_profiles", irregular(null));   // NULL = 입력 안 함 (범위 CHECK의 NULL 통과는 의도한 동작)
            assertAccepted("financial_profiles", with(irregular(0L), "user_id", insertUser("i0@example.com")));
            assertAccepted("financial_profiles", with(irregular(999_999_999_999L), "user_id", insertUser("imax@example.com")));
            // 기존 다섯 유형은 expected_monthly_income NULL로 그대로 들어간다
            assertAccepted("financial_profiles", with(monthly(), "user_id", insertUser("m13@example.com"),
                    "expected_monthly_income", null));
            assertAccepted("financial_profiles", with(weekly(), "user_id", insertUser("w13@example.com"),
                    "expected_monthly_income", null));
            assertAccepted("financial_profiles", with(daily(), "user_id", insertUser("d13@example.com"),
                    "expected_monthly_income", null));
            assertAccepted("financial_profiles", with(none(), "user_id", insertUser("n13@example.com"),
                    "expected_monthly_income", null));
        }

        @Test
        void rejectsIrregularScheduleFieldsAndNonZeroPay() {
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles", with(irregular(null), "pay_amount", 1L));
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles", with(irregular(5L), "payday", 25));
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles",
                    with(irregular(null), "pay_anchor_date", java.sql.Date.valueOf("2019-09-27")));
            assertRejected("ck_fp_pay_cycle_fields", "financial_profiles", with(irregular(0L), "work_days", 1));
        }

        @Test
        void rejectsExpectedIncomeOutOfRangeOrOnOtherTypes() {
            assertRejected("ck_fp_expected_monthly_income", "financial_profiles", irregular(-1L));
            assertRejected("ck_fp_expected_monthly_income", "financial_profiles", irregular(1_000_000_000_000L));
            assertRejected("ck_fp_expected_only_irregular", "financial_profiles", with(monthly(), "expected_monthly_income", 0L));
            assertRejected("ck_fp_expected_only_irregular", "financial_profiles", with(monthly(), "pay_cycle", "BIWEEKLY",
                    "payday", null, "pay_anchor_date", java.sql.Date.valueOf("2019-09-27"), "expected_monthly_income", 1L));
            assertRejected("ck_fp_expected_only_irregular", "financial_profiles", with(weekly(), "expected_monthly_income", 1L));
            assertRejected("ck_fp_expected_only_irregular", "financial_profiles", with(daily(), "expected_monthly_income", 1L));
            assertRejected("ck_fp_expected_only_irregular", "financial_profiles", with(none(), "expected_monthly_income", 0L));
        }
    }

    // ===================================================================== import_batches

    @Nested
    class ImportBatches {
        private Map<String, Object> pending() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("user_id", userId);
            m.put("source_type", "KAGGLE_SAMPLE");
            m.put("original_filename", "sample.csv");
            m.put("file_sha256", "a".repeat(64));
            m.put("file_path", "storage/imports/x.csv");
            m.put("status", "PENDING");
            m.put("claim_token", null);
            m.put("locked_until", null);
            m.put("period_start", null);
            m.put("period_end", null);
            return m;
        }

        @Test
        void claimInfoMustMatchProcessingStatusIncludingNulls() {
            assertRejected("ck_import_claim", "import_batches", with(pending(), "status", "PROCESSING"));
            assertRejected("ck_import_claim", "import_batches", with(pending(), "status", "PROCESSING",
                    "claim_token", UUID.randomUUID()));
            assertRejected("ck_import_claim", "import_batches", with(pending(), "claim_token", UUID.randomUUID(),
                    "locked_until", java.sql.Timestamp.valueOf("2026-11-24 10:00:00")));
        }

        @Test
        void completedImportNeedsValidPeriod() {
            assertRejected("ck_import_period", "import_batches", with(pending(), "status", "COMPLETED"));
            assertRejected("ck_import_period", "import_batches", with(pending(), "status", "COMPLETED",
                    "period_start", java.sql.Date.valueOf("2019-10-01"), "period_end", java.sql.Date.valueOf("2019-09-01")));
            assertAccepted("import_batches", with(pending(), "status", "COMPLETED",
                    "period_start", java.sql.Date.valueOf("2018-01-01"), "period_end", java.sql.Date.valueOf("2019-09-30")));
        }

        @Test
        void onlyOneImportInProgressPerUser() {
            assertAccepted("import_batches", pending());
            assertRejected("uq_import_in_progress", "import_batches", with(pending(), "file_sha256", "b".repeat(64)));
        }

        /** V2 ck_import_warnings_object: NULL(적재 전)과 객체만 허용, 배열·문자열 등은 거부 */
        @Test
        void warningsMustBeNullOrJsonObject() {
            String sql = "INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, "
                    + "status, warnings) VALUES (?, 'KAGGLE_SAMPLE', 's.csv', ?, 'x.csv', 'FAILED', CAST(? AS JSONB))";
            assertThatCode(() -> jdbcTemplate.update(sql, userId, "c".repeat(64), null)).doesNotThrowAnyException();
            assertThatCode(() -> jdbcTemplate.update(sql, userId, "d".repeat(64), "{\"totalCount\":0,\"items\":[]}"))
                    .doesNotThrowAnyException();
            for (String bad : new String[] {"[]", "\"x\"", "1", "null"}) {
                assertThatThrownBy(() -> jdbcTemplate.update(sql, userId, "e".repeat(64), bad)).as(bad)
                        .isInstanceOf(DataIntegrityViolationException.class)
                        .hasMessageContaining("ck_import_warnings_object");
            }
        }

        @Test
        void rejectsUnknownSourceTypeAndStatus() {
            assertRejected("ck_import_source_type", "import_batches", with(pending(), "source_type", "BANK"));
            assertRejected("ck_import_status", "import_batches", with(pending(), "status", "DONE"));
        }
    }

    // ===================================================================== transactions

    @Nested
    class Transactions {
        private Map<String, Object> csvExpense() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("user_id", userId);
            m.put("source", "CSV");
            m.put("transacted_on", java.sql.Date.valueOf("2019-09-22"));
            m.put("description", "Seafood Restaurant");
            m.put("normalized_description", "seafood restaurant");
            m.put("amount_krw", 176_330L);
            m.put("tx_type", "EXPENSE");
            m.put("entry_kind", "NORMAL");
            m.put("category", "Restaurants");
            m.put("account_name", "Platinum Card");
            m.put("expense_type", "VARIABLE");
            m.put("is_user_overridden", false);
            m.put("billing_day", null);
            m.put("is_excluded", false);
            m.put("exclusion_reason", null);
            m.put("deleted_at", null);
            m.put("is_anomaly", false);
            m.put("anomaly_reason", null);
            m.put("original_amount", null);
            m.put("original_currency", null);
            m.put("refund_of_id", null);
            m.put("row_fingerprint", UUID.randomUUID().toString().replace("-", "").repeat(2));
            return m;
        }

        private Map<String, Object> tx(Object... kv) {
            return with(csvExpense(), kv);
        }

        private Map<String, Object> unmatchedRefund(Object... kv) {
            return with(tx("entry_kind", "REFUND", "expense_type", null, "is_excluded", true,
                    "exclusion_reason", "REFUND_UNMATCHED"), kv);
        }

        private Map<String, Object> manualDeleted(Object... kv) {
            return with(tx("source", "MANUAL", "is_excluded", true, "exclusion_reason", "MANUAL_DELETED",
                    "deleted_at", java.sql.Timestamp.valueOf("2026-11-24 10:00:00")), kv);
        }

        @Test
        void acceptsValidRows() {
            assertAccepted("transactions", tx());
            assertAccepted("transactions", tx("tx_type", "INCOME", "expense_type", null, "category", "Paycheck"));
            assertAccepted("transactions", tx("expense_type", "FIXED", "billing_day", 31, "is_user_overridden", true));
            assertAccepted("transactions", tx("original_amount", new java.math.BigDecimal("131.10"), "original_currency", "USD"));
            assertAccepted("transactions", tx("expense_type", null, "is_excluded", true, "exclusion_reason", "CARD_PAYMENT"));
            assertAccepted("transactions", unmatchedRefund());
            assertAccepted("transactions", manualDeleted());
            assertAccepted("transactions", tx("is_anomaly", true, "anomaly_reason", "Z_SCORE"));
        }

        @Test
        void basicColumnChecks() {
            assertRejected("ck_tx_amount_positive", "transactions", tx("amount_krw", 0L));
            assertRejected("ck_tx_source", "transactions", tx("source", "API"));
            assertRejected("ck_tx_tx_type", "transactions", tx("tx_type", "TRANSFER", "expense_type", null));
            assertRejected("ck_tx_entry_kind", "transactions", tx("entry_kind", "VOID"));
            assertRejected("ck_tx_expense_type", "transactions", tx("expense_type", "OTHER"));
            assertRejected("ck_tx_billing_day_range", "transactions", tx("expense_type", "FIXED", "billing_day", 32));
            assertRejected("ck_tx_exclusion_reason_values", "transactions",
                    tx("is_excluded", true, "exclusion_reason", "OTHER"));
            assertRejected("ck_tx_anomaly_reason_values", "transactions", tx("anomaly_reason", "IQR"));
        }

        @Test
        void rejectsUnknownClassificationReason() {
            assertRejected("ck_tx_classification_reason", "transactions", tx("classification_reason", "MANUAL"));
            for (String reason : new String[]{"USER_OVERRIDE", "CATEGORY_RULE", "RECURRING_PATTERN", "DEFAULT"}) {
                assertAccepted("transactions", tx("classification_reason", reason));
            }
        }

        @Test
        void incomeHasNoExpenseType() {
            assertRejected("ck_tx_income_no_expense_type", "transactions", tx("tx_type", "INCOME", "expense_type", "FIXED"));
        }

        @Test
        void userOverrideMustBeConfirmedEvenWhenExpenseTypeIsNull() {
            assertRejected("ck_tx_override_confirmed", "transactions", tx("is_user_overridden", true, "expense_type", null));
            assertRejected("ck_tx_override_confirmed", "transactions",
                    tx("is_user_overridden", true, "expense_type", "UNCLASSIFIED"));
        }

        @Test
        void billingDayOnlyForFixedEvenWhenExpenseTypeIsNull() {
            assertRejected("ck_tx_billing_day_fixed", "transactions", tx("expense_type", null, "billing_day", 5));
            assertRejected("ck_tx_billing_day_fixed", "transactions", tx("expense_type", "VARIABLE", "billing_day", 5));
        }

        @Test
        void currencyPairAndExclusionReason() {
            assertRejected("ck_tx_currency_pair", "transactions", tx("original_amount", new java.math.BigDecimal("1.00")));
            assertRejected("ck_tx_currency_pair", "transactions", tx("original_currency", "USD"));
            assertRejected("ck_tx_exclusion_reason", "transactions", tx("is_excluded", true));
            assertRejected("ck_tx_exclusion_reason", "transactions",
                    tx("expense_type", null, "exclusion_reason", "CARD_PAYMENT"));
        }

        @Test
        void deletedAtAndReasonGoTogetherEvenWhenReasonIsNull() {
            assertRejected("ck_tx_deleted_reason", "transactions", manualDeleted("is_excluded", false, "exclusion_reason", null));
            assertRejected("ck_tx_deleted_reason", "transactions", manualDeleted("deleted_at", null));
            assertRejected("ck_tx_deleted_manual_only", "transactions", manualDeleted("source", "CSV"));
        }

        @Test
        void refundRowsComeFromCsvAndAreExpenseExcludedUnclassified() {
            assertRejected("ck_tx_refund_csv_only", "transactions", unmatchedRefund("source", "MANUAL"));
            assertRejected("ck_tx_refund_expense", "transactions", unmatchedRefund("tx_type", "INCOME"));
            assertRejected("ck_tx_refund_excluded", "transactions",
                    unmatchedRefund("is_excluded", false, "exclusion_reason", null));
            assertRejected("ck_tx_refund_excluded", "transactions", unmatchedRefund("exclusion_reason", "CARD_PAYMENT"));
            assertRejected("ck_tx_unclassifiable_rows", "transactions", unmatchedRefund("expense_type", "VARIABLE"));
            assertRejected("ck_tx_unclassifiable_rows", "transactions",
                    tx("is_excluded", true, "exclusion_reason", "CARD_PAYMENT", "expense_type", "VARIABLE"));
        }

        @Test
        void anomalyRules() {
            assertRejected("ck_tx_anomaly_reason", "transactions", tx("is_anomaly", true, "anomaly_reason", null));
            assertRejected("ck_tx_anomaly_reason", "transactions",
                    tx("is_anomaly", true, "anomaly_reason", "INSUFFICIENT_SAMPLES"));
            assertRejected("ck_tx_anomaly_active", "transactions", tx("is_anomaly", true, "anomaly_reason", "Z_SCORE",
                    "is_excluded", true, "exclusion_reason", "REFUND_MATCHED"));
        }

        /**
         * V3: anomaly_score NUMERIC(18,3) (P5 5-1). 이상 판정 계약의 이론 범위 |z| ≈ 7.21 × 10^13을 양수·음수 모두 담는다.
         * 문장마다 자동 커밋(JdbcTemplate)이라 거부된 INSERT가 다음 문장에 영향을 주지 않는다.
         */
        @Test
        void anomalyScorePrecisionBoundaries() {
            for (String v : new String[] {"12.345", "3118321.684", "70710678118513.331", "72104091423297.222",
                    "-72104091423297.222", "999999999999999.999", "-999999999999999.999", "0.000"}) {
                long id = insert("transactions", tx("anomaly_score", new BigDecimal(v)));
                assertThat(storedScore(id)).as("stored %s", v).isEqualTo(new BigDecimal(v));
                assertThat(storedScore(id).toPlainString()).isEqualTo(v);
            }
            long nullScore = insert("transactions", tx("anomaly_score", null));
            assertThat(storedScore(nullScore)).isNull();

            // 정수부 16자리: numeric field overflow (SQLSTATE 22003)
            assertNumericOverflow("transactions", tx("anomaly_score", new BigDecimal("1000000000000000.000")));
            assertNumericOverflow("transactions", tx("anomaly_score", new BigDecimal("-1000000000000000.000")));
        }

        /**
         * 소수 넷째 자리 이상은 PostgreSQL이 scale 3으로 반올림해 저장한다(0에서 먼 쪽). 앱 계약은 Analytics가 셋째 자리로
         * 반올림한 문자열을 그대로 저장하는 것이라 이 동작에 기대지 않는다. 반올림 결과가 정수부 16자리가 되면 거부된다.
         */
        @Test
        void anomalyScoreExtraFractionDigitsArePostgresRounded() {
            long up = insert("transactions", tx("anomaly_score", new BigDecimal("12.3455")));
            long down = insert("transactions", tx("anomaly_score", new BigDecimal("-12.3455")));
            assertThat(storedScore(up).toPlainString()).isEqualTo("12.346");
            assertThat(storedScore(down).toPlainString()).isEqualTo("-12.346");
            assertNumericOverflow("transactions", tx("anomaly_score", new BigDecimal("999999999999999.9995")));
        }

        private BigDecimal storedScore(long id) {
            return jdbcTemplate.queryForObject("SELECT anomaly_score FROM transactions WHERE id = ?", BigDecimal.class, id);
        }

        @Test
        void refundLinkRules() {
            long original = insert("transactions", tx());
            assertRejected("ck_tx_refund_link", "transactions", tx("refund_of_id", original));
            assertRejected("ck_tx_refund_link", "transactions", unmatchedRefund("exclusion_reason", "REFUND_MATCHED"));
            assertRejected("ck_tx_refund_link", "transactions", unmatchedRefund("refund_of_id", original));

            assertAccepted("transactions", unmatchedRefund("exclusion_reason", "REFUND_MATCHED", "refund_of_id", original));
            assertRejected("uq_tx_refund_of", "transactions",
                    unmatchedRefund("exclusion_reason", "REFUND_MATCHED", "refund_of_id", original));
        }

        @Test
        void refundCannotPointToItself() {
            assertThatThrownBy(() -> jdbcTemplate.update("""
                    INSERT INTO transactions (id, user_id, source, transacted_on, description, normalized_description,
                        amount_krw, tx_type, entry_kind, refund_of_id, category, is_excluded, exclusion_reason, row_fingerprint)
                    OVERRIDING SYSTEM VALUE
                    VALUES (900001, ?, 'CSV', DATE '2019-09-22', 'x', 'x', 100, 'EXPENSE', 'REFUND', 900001, 'Shopping',
                        TRUE, 'REFUND_MATCHED', ?)
                    """, userId, "f".repeat(64))).hasMessageContaining("ck_tx_refund_not_self");
        }

        @Test
        void duplicateFingerprintPerUser() {
            Map<String, Object> row = tx();
            assertAccepted("transactions", row);
            assertRejected("uq_tx_user_fingerprint", "transactions", new HashMap<>(row));
            long other = insertUser("other@example.com");
            assertAccepted("transactions", with(row, "user_id", other));
        }

        @Test
        void originalCannotBeDeletedAloneButUserDeletionCascades() {
            long original = insert("transactions", tx());
            insert("transactions", unmatchedRefund("exclusion_reason", "REFUND_MATCHED", "refund_of_id", original));

            assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM transactions WHERE id = ?", original))
                    .isInstanceOf(DataIntegrityViolationException.class);

            assertThat(jdbcTemplate.update("DELETE FROM users WHERE id = ?", userId)).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions", Integer.class)).isZero();
        }
    }

    // ===================================================================== monthly_pattern_snapshots

    @Nested
    class Snapshots {
        private Map<String, Object> snapshot() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("user_id", userId);
            m.put("target_month", java.sql.Date.valueOf("2019-10-01"));
            m.put("as_of_date", java.sql.Date.valueOf("2019-10-01"));
            m.put("ledger_version", 1L);
            m.put("analysis_version", 1L);
            m.put("profile_version", 1L);
            m.put("fixed_monthly_total", 1_969_874L);
            m.put("variable_daily_average", new java.math.BigDecimal("28044.30"));
            m.put("predicted_monthly_expense", 2_839_248L);
            m.put("basis_months", 3);
            m.put("observed_days", 92);
            m.put("analytics_version", "rules-v4.1");
            return m;
        }

        @Test
        void targetMonthAndAsOfDateRules() {
            // 1일이 아닌 target_month는 as_of 월 규칙(date_trunc 결과는 항상 1일)도 함께 어기므로 둘 중 하나로 거부된다
            assertThatThrownBy(() -> insert("monthly_pattern_snapshots",
                    with(snapshot(), "target_month", java.sql.Date.valueOf("2019-10-02"),
                            "as_of_date", java.sql.Date.valueOf("2019-10-02"))))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .satisfies(e -> assertThat(e.getMessage())
                            .containsAnyOf("ck_snapshot_target_month_first_day", "ck_snapshot_as_of_month"));
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM pg_constraint WHERE conname = 'ck_snapshot_target_month_first_day'",
                    Integer.class)).isEqualTo(1);
            assertRejected("ck_snapshot_as_of_month", "monthly_pattern_snapshots",
                    with(snapshot(), "as_of_date", java.sql.Date.valueOf("2019-09-30")));
            assertAccepted("monthly_pattern_snapshots", snapshot());
            assertRejected("uq_snapshot_user_month", "monthly_pattern_snapshots", snapshot());
        }

        /**
         * V3: variable_daily_average NUMERIC(17,2) (P5 5-1). 예측 금액이 안전 정수(2^53 − 1) 안일 때의 일평균 상한
         * (÷ 30.4375 ≈ 2.96 × 10^14, ÷ 28 ≈ 3.22 × 10^14)을 담는다. NOT NULL은 그대로이고, 이 컬럼의 부호 CHECK는
         * V1부터 없다(V3에서 추가·삭제하지 않음).
         */
        @Test
        void variableDailyAveragePrecisionBoundaries() {
            String[] values = {"28044.30", "10000000000000.00", "295924410833379.58", "321685687669321.11",
                    "999999999999999.99"};
            for (int i = 0; i < values.length; i++) {
                String month = String.format("2019-%02d-01", i + 1);
                long id = insert("monthly_pattern_snapshots", with(snapshot(),
                        "target_month", java.sql.Date.valueOf(month), "as_of_date", java.sql.Date.valueOf(month),
                        "variable_daily_average", new BigDecimal(values[i])));
                BigDecimal stored = jdbcTemplate.queryForObject(
                        "SELECT variable_daily_average FROM monthly_pattern_snapshots WHERE id = ?", BigDecimal.class, id);
                assertThat(stored).as("stored %s", values[i]).isEqualTo(new BigDecimal(values[i]));
                assertThat(stored.toPlainString()).isEqualTo(values[i]);
            }
            assertNumericOverflow("monthly_pattern_snapshots", with(snapshot(),
                    "variable_daily_average", new BigDecimal("1000000000000000.00")));
            assertThatThrownBy(() -> insert("monthly_pattern_snapshots", with(snapshot(), "variable_daily_average", null)))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .satisfies(e -> assertThat(sqlState(e)).isEqualTo("23502"));   // not_null_violation
            assertThat(jdbcTemplate.queryForObject("""
                    SELECT count(*) FROM pg_constraint
                     WHERE conrelid = 'monthly_pattern_snapshots'::regclass AND contype = 'c'
                       AND pg_get_constraintdef(oid) LIKE '%variable_daily_average%'
                    """, Integer.class)).isZero();
        }

        /**
         * V4 (P5 5-6 F7): long_term_monthly_expense 0 ~ 2^53 − 1, coverage_ratio 0.00 ~ 1.00, 둘 다 NULL(이전 스냅샷)이거나
         * 둘 다 값이 있어야 한다. NULL 한쪽만 있는 행과 범위 밖 값이 거부되는지 실제 행으로 확인한다(CHECK의 NULL 허점 회귀 방지).
         */
        @Test
        void v4LongTermAndCoverageRangesAndPairRule() {
            int[] month = {0};
            java.util.function.Function<Object[], Map<String, Object>> row = kv -> {
                String m = String.format("2018-%02d-01", ++month[0]);
                Map<String, Object> base = with(snapshot(), "target_month", java.sql.Date.valueOf(m),
                        "as_of_date", java.sql.Date.valueOf(m));
                return with(base, kv);
            };
            assertAccepted("monthly_pattern_snapshots", row.apply(new Object[] {}));   // 둘 다 NULL (이전 스냅샷)
            for (Object[] ok : new Object[][] {
                    {"long_term_monthly_expense", 0L, "coverage_ratio", new BigDecimal("0.00")},
                    {"long_term_monthly_expense", 9_007_199_254_740_991L, "coverage_ratio", new BigDecimal("1.00")},
                    {"long_term_monthly_expense", 2_823_473L, "coverage_ratio", new BigDecimal("0.97")}}) {
                assertAccepted("monthly_pattern_snapshots", row.apply(ok));
            }
            assertRejected("ck_snapshot_long_term_range", "monthly_pattern_snapshots",
                    row.apply(new Object[] {"long_term_monthly_expense", -1L, "coverage_ratio", new BigDecimal("1.00")}));
            assertRejected("ck_snapshot_long_term_range", "monthly_pattern_snapshots",
                    row.apply(new Object[] {"long_term_monthly_expense", 9_007_199_254_740_992L, "coverage_ratio",
                            new BigDecimal("1.00")}));
            assertRejected("ck_snapshot_coverage_range", "monthly_pattern_snapshots",
                    row.apply(new Object[] {"long_term_monthly_expense", 1L, "coverage_ratio", new BigDecimal("-0.01")}));
            assertRejected("ck_snapshot_coverage_range", "monthly_pattern_snapshots",
                    row.apply(new Object[] {"long_term_monthly_expense", 1L, "coverage_ratio", new BigDecimal("1.01")}));
            assertRejected("ck_snapshot_v4_pair", "monthly_pattern_snapshots",
                    row.apply(new Object[] {"long_term_monthly_expense", 1L, "coverage_ratio", null}));
            assertRejected("ck_snapshot_v4_pair", "monthly_pattern_snapshots",
                    row.apply(new Object[] {"long_term_monthly_expense", null, "coverage_ratio", new BigDecimal("0.50")}));
            assertNumericOverflow("monthly_pattern_snapshots",
                    row.apply(new Object[] {"long_term_monthly_expense", 1L, "coverage_ratio", new BigDecimal("1000.00")}));
        }
    }

    // ===================================================================== outbox_events

    @Nested
    class Outbox {
        private Map<String, Object> event() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("event_id", UUID.randomUUID());
            m.put("aggregate_type", "TRANSACTION");
            m.put("aggregate_id", 1L);
            m.put("user_id", userId);
            m.put("event_type", "ClassificationRequested");
            m.put("payload", "{}");
            m.put("status", "PENDING");
            m.put("claim_token", null);
            m.put("locked_until", null);
            return m;
        }

        private void insertEvent(Map<String, Object> m) {
            named.update("""
                    INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload,
                        status, claim_token, locked_until)
                    VALUES (:event_id, :aggregate_type, :aggregate_id, :user_id, :event_type, CAST(:payload AS JSONB),
                        :status, :claim_token, :locked_until)
                    """, m);
        }

        @Test
        void eventTypeStatusAndClaimRules() {
            assertThatCode(() -> insertEvent(event())).doesNotThrowAnyException();
            assertThatThrownBy(() -> insertEvent(with(event(), "event_type", "SnapshotRequested")))
                    .hasMessageContaining("ck_outbox_event_type");
            assertThatThrownBy(() -> insertEvent(with(event(), "status", "DONE")))
                    .hasMessageContaining("ck_outbox_status");
            assertThatThrownBy(() -> insertEvent(with(event(), "status", "PROCESSING")))
                    .hasMessageContaining("ck_outbox_claim");
            assertThatThrownBy(() -> insertEvent(with(event(), "claim_token", UUID.randomUUID(),
                    "locked_until", java.sql.Timestamp.valueOf("2026-11-24 10:00:00"))))
                    .hasMessageContaining("ck_outbox_claim");
            Map<String, Object> dup = event();
            insertEvent(dup);
            assertThatThrownBy(() -> insertEvent(dup)).hasMessageContaining("uq_outbox_event_id");
        }
    }

    // ===================================================================== alerts

    @Nested
    class Alerts {
        private Map<String, Object> alert(String type, Long transactionId) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("user_id", userId);
            m.put("transaction_id", transactionId);
            m.put("alert_type", type);
            m.put("alert_date", java.sql.Date.valueOf("2019-09-22"));
            m.put("message", "msg");
            return m;
        }

        @Test
        void typeAndDuplicateRules() {
            assertRejected("ck_alert_type", "alerts", alert("SOMETHING", null));

            assertAccepted("alerts", alert("DAILY_BUDGET_EXCEEDED", null));
            assertRejected("uq_alert_budget_daily", "alerts", alert("DAILY_BUDGET_EXCEEDED", null));

            long txId = jdbcTemplate.queryForObject("""
                    INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description,
                        amount_krw, tx_type, category, expense_type, row_fingerprint)
                    VALUES (?, 'CSV', DATE '2019-09-22', 'x', 'x', 100, 'EXPENSE', 'Shopping', 'VARIABLE', ?) RETURNING id
                    """, Long.class, userId, "e".repeat(64));
            assertAccepted("alerts", alert("ANOMALY_DETECTED", txId));
            assertRejected("uq_alert_anomaly_tx", "alerts", alert("ANOMALY_DETECTED", txId));
        }
    }

    // ===================================================================== admin_audit_logs (V9, PX X7, SCHEMA §12.3)

    @Nested
    class AdminAuditLogs {
        private Map<String, Object> valid() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("actor_user_id", userId);
            m.put("action", "ROLE_GRANT");
            m.put("target_type", "USER");
            m.put("target_id", userId);
            m.put("created_at", java.sql.Timestamp.from(java.time.Instant.parse("2026-12-11T00:00:00Z")));
            return m;
        }

        @Test
        void acceptsEveryPxActionAndNullableColumns() {
            for (String action : java.util.List.of("BOOTSTRAP_PROMOTE", "ROLE_GRANT", "ROLE_REVOKE", "NOTICE_CREATE", "NOTICE_UPDATE",
                    "NOTICE_DELETE", "NOTICE_PUBLISH", "NOTICE_UNPUBLISH", "MAINTENANCE_WINDOW_CREATE", "MAINTENANCE_WINDOW_UPDATE",
                    "MAINTENANCE_WINDOW_CANCEL", "SERVICE_MODE_ON", "SERVICE_MODE_OFF", "SERVICE_MODE_EMERGENCY_OFF",
                    "ACCOUNT_WITHDRAWAL")) {   // PY Y3 V16: ACCOUNT_WITHDRAWAL 추가
                assertAccepted("admin_audit_logs", with(valid(), "action", action));
            }
            for (String type : java.util.List.of("USER", "NOTICE", "MAINTENANCE_WINDOW", "SERVICE_MODE")) {
                assertAccepted("admin_audit_logs", with(valid(), "target_type", type));
            }
            assertAccepted("admin_audit_logs", with(valid(), "actor_user_id", null, "target_id", null));   // 보호된 명령·대상 없음
            assertThat(jdbcTemplate.update("INSERT INTO admin_audit_logs (action, target_type, detail, created_at) "
                    + "VALUES ('BOOTSTRAP_PROMOTE', 'USER', ?::jsonb, now())", "{\"toRole\":\"ROLE_ADMIN\"}")).isOne();
        }

        @Test
        void rejectsUnknownAndNullActionAndTargetType() {
            assertRejected("ck_admin_audit_logs_action", "admin_audit_logs", with(valid(), "action", "ROLE_DELETE"));
            assertRejected("ck_admin_audit_logs_action", "admin_audit_logs", with(valid(), "action", "role_grant"));
            assertRejected("ck_admin_audit_logs_action", "admin_audit_logs", with(valid(), "action", "account_withdrawal"));   // PY Y3 V16
            assertRejected("ck_admin_audit_logs_action", "admin_audit_logs", with(valid(), "action", "ACCOUNT_DELETE"));
            assertRejected("ck_admin_audit_logs_target_type", "admin_audit_logs", with(valid(), "target_type", "TRANSACTION"));
            assertRejected("action", "admin_audit_logs", with(valid(), "action", null));
            assertRejected("target_type", "admin_audit_logs", with(valid(), "target_type", null));
            assertRejected("created_at", "admin_audit_logs", with(valid(), "created_at", null));
            assertRejected("admin_audit_logs_actor_user_id_fkey", "admin_audit_logs", with(valid(), "actor_user_id", userId + 999_999));
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM admin_audit_logs", Long.class)).isZero();
        }

        @Test
        void deletingTheActorKeepsTheRecordWithNullActor() {
            long other = insertUser("actor@example.com");
            long id = insert("admin_audit_logs", with(valid(), "actor_user_id", other, "target_id", other));
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", other);
            Map<String, Object> row = jdbcTemplate.queryForMap("SELECT actor_user_id, target_id FROM admin_audit_logs WHERE id = ?", id);
            assertThat(row.get("actor_user_id")).isNull();
            assertThat(((Number) row.get("target_id")).longValue()).isEqualTo(other);   // 대상 id는 FK 없이 유지
        }
    }

    // ===================================================================== notices (V10, PX X8, SCHEMA §12.4)

    @Nested
    class Notices {
        private final java.sql.Timestamp t0 = java.sql.Timestamp.from(java.time.Instant.parse("2026-12-11T00:00:00Z"));
        private final java.sql.Timestamp t1 = java.sql.Timestamp.from(java.time.Instant.parse("2026-12-11T00:00:01Z"));
        private final String emoji = new String(Character.toChars(0x1F600));

        private Map<String, Object> valid() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("title", "공지");
            m.put("body", "본문");
            m.put("status", "DRAFT");
            m.put("created_by", userId);
            m.put("updated_by", userId);
            m.put("created_at", t0);
            m.put("updated_at", t0);
            return m;
        }

        private Map<String, Object> published() {
            return with(valid(), "status", "PUBLISHED", "published_at", t0, "sort_at", t0);
        }

        @Test
        void acceptsBoundaryLengthsInCodePointsAndOptionalColumns() {
            assertAccepted("notices", with(valid(), "title", "가".repeat(100), "body", "b".repeat(5000)));
            assertAccepted("notices", with(valid(), "title", emoji.repeat(100), "body", emoji.repeat(5000)));   // char_length = 코드 포인트
            assertAccepted("notices", with(valid(), "title", "t", "body", "b"));
            assertAccepted("notices", with(valid(), "title", " ", "body", " "));   // 공백만 거부는 API 규칙(DB는 길이만)
            assertAccepted("notices", with(valid(), "created_by", null, "updated_by", null));
            assertAccepted("notices", published());
            assertAccepted("notices", with(published(), "publish_starts_at", t0, "publish_ends_at", t1, "pinned", true));
            assertAccepted("notices", with(valid(), "publish_starts_at", t1, "publish_ends_at", null));
            assertAccepted("notices", with(valid(), "publish_starts_at", null, "publish_ends_at", t0));
            assertAccepted("notices", with(valid(), "published_at", t0, "sort_at", null));   // DRAFT는 게시 시각 조건 없음(게시 취소)
            Map<String, Object> d = jdbcTemplate.queryForMap("SELECT pinned, version, deleted_at FROM notices ORDER BY id LIMIT 1");
            assertThat(d.get("pinned")).isEqualTo(false);
            assertThat(((Number) d.get("version")).longValue()).isZero();
            assertThat(d.get("deleted_at")).isNull();
        }

        @Test
        void rejectsLengthStatusAndNullViolations() {
            assertRejected("ck_notices_title_length", "notices", with(valid(), "title", ""));
            assertRejected("ck_notices_body_length", "notices", with(valid(), "body", ""));
            assertRejected("ck_notices_body_length", "notices", with(valid(), "body", "b".repeat(5001)));
            assertRejected("ck_notices_body_length", "notices", with(valid(), "body", emoji.repeat(5001)));
            for (String title : new String[] {"가".repeat(101), emoji.repeat(101)}) {   // VARCHAR(100)이 먼저 거부(22001)
                assertThatThrownBy(() -> insert("notices", with(valid(), "title", title)))
                        .isInstanceOf(DataAccessException.class).satisfies(e -> assertThat(sqlState(e)).isEqualTo("22001"));
            }
            assertRejected("ck_notices_status", "notices", with(valid(), "status", "ARCHIVED"));
            assertRejected("ck_notices_status", "notices", with(valid(), "status", "draft"));
            for (String column : new String[] {"title", "body", "status", "created_at", "updated_at"}) {
                assertRejected(column, "notices", with(valid(), column, null));
            }
            assertRejected("pinned", "notices", with(valid(), "pinned", null));
            assertRejected("version", "notices", with(valid(), "version", null));
            assertRejected("notices_created_by_fkey", "notices", with(valid(), "created_by", userId + 999_999));
            assertRejected("notices_updated_by_fkey", "notices", with(valid(), "updated_by", userId + 999_999));
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM notices", Long.class)).isZero();
        }

        @Test
        void rejectsInvalidPeriodAndPublishedWithoutTimesIncludingNulls() {
            assertRejected("ck_notices_period", "notices", with(valid(), "publish_starts_at", t0, "publish_ends_at", t0));
            assertRejected("ck_notices_period", "notices", with(valid(), "publish_starts_at", t1, "publish_ends_at", t0));
            assertRejected("ck_notices_published", "notices", with(published(), "published_at", null));
            assertRejected("ck_notices_published", "notices", with(published(), "sort_at", null));
            assertRejected("ck_notices_published", "notices", with(published(), "published_at", null, "sort_at", null));
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM notices", Long.class)).isZero();
        }

        @Test
        void deletingTheAuthorKeepsTheNoticeWithNullAuthor() {
            long author = insertUser("author@example.com");
            long id = insert("notices", with(published(), "created_by", author, "updated_by", author));
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", author);
            Map<String, Object> row = jdbcTemplate.queryForMap("SELECT created_by, updated_by, title, status FROM notices WHERE id = ?", id);
            assertThat(row.get("created_by")).isNull();
            assertThat(row.get("updated_by")).isNull();
            assertThat(row.get("title")).isEqualTo("공지");
            assertThat(row.get("status")).isEqualTo("PUBLISHED");
        }
    }

    // ===================================================================== maintenance_windows · service_mode (PX X9 V11)

    @Nested
    class MaintenanceWindows {
        private final java.sql.Timestamp t0 = java.sql.Timestamp.from(java.time.Instant.parse("2026-12-13T00:00:00Z"));
        private final java.sql.Timestamp t1 = java.sql.Timestamp.from(java.time.Instant.parse("2026-12-13T00:00:01Z"));
        private final String emoji = new String(Character.toChars(0x1F600));

        private Map<String, Object> valid() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("title", "점검");
            m.put("body", "본문");
            m.put("scheduled_start_at", t0);
            m.put("scheduled_end_at", t1);
            m.put("status", "SCHEDULED");
            m.put("created_by", userId);
            m.put("updated_by", userId);
            m.put("created_at", t0);
            m.put("updated_at", t0);
            return m;
        }

        @Test
        void acceptsBoundaryLengthsInCodePointsAndBothStatuses() {
            assertAccepted("maintenance_windows", with(valid(), "title", "가".repeat(100), "body", "b".repeat(2000)));
            assertAccepted("maintenance_windows", with(valid(), "title", emoji.repeat(100), "body", emoji.repeat(2000)));   // char_length = 코드 포인트
            assertAccepted("maintenance_windows", with(valid(), "title", "t", "body", "b", "status", "CANCELLED"));
            assertAccepted("maintenance_windows", with(valid(), "created_by", null, "updated_by", null));
            assertThat(jdbcTemplate.queryForObject("SELECT version FROM maintenance_windows ORDER BY id LIMIT 1", Long.class)).isZero();
        }

        @Test
        void rejectsLengthPeriodStatusAndNullViolations() {
            assertRejected("ck_maintenance_windows_title_length", "maintenance_windows", with(valid(), "title", ""));
            assertRejected("ck_maintenance_windows_body_length", "maintenance_windows", with(valid(), "body", ""));
            assertRejected("ck_maintenance_windows_body_length", "maintenance_windows", with(valid(), "body", "b".repeat(2001)));
            assertRejected("ck_maintenance_windows_body_length", "maintenance_windows", with(valid(), "body", emoji.repeat(2001)));
            for (String title : new String[] {"가".repeat(101), emoji.repeat(101)}) {   // VARCHAR(100)이 먼저 거부(22001)
                assertThatThrownBy(() -> insert("maintenance_windows", with(valid(), "title", title)))
                        .isInstanceOf(DataAccessException.class).satisfies(e -> assertThat(sqlState(e)).isEqualTo("22001"));
            }
            assertRejected("ck_maintenance_windows_period", "maintenance_windows", with(valid(), "scheduled_end_at", t0));
            assertRejected("ck_maintenance_windows_period", "maintenance_windows", with(valid(), "scheduled_start_at", t1, "scheduled_end_at", t0));
            assertRejected("ck_maintenance_windows_status", "maintenance_windows", with(valid(), "status", "DONE"));
            assertRejected("ck_maintenance_windows_status", "maintenance_windows", with(valid(), "status", "scheduled"));
            for (String column : new String[] {"title", "body", "scheduled_start_at", "scheduled_end_at", "status", "created_at", "updated_at",
                    "version"}) {
                assertRejected(column, "maintenance_windows", with(valid(), column, null));
            }
            assertRejected("maintenance_windows_created_by_fkey", "maintenance_windows", with(valid(), "created_by", userId + 999_999));
            assertRejected("maintenance_windows_updated_by_fkey", "maintenance_windows", with(valid(), "updated_by", userId + 999_999));
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM maintenance_windows", Long.class)).isZero();
        }

        @Test
        void deletingTheAuthorKeepsTheWindowWithNullAuthor() {
            long author = insertUser("mw-author@example.com");
            long id = insert("maintenance_windows", with(valid(), "created_by", author, "updated_by", author));
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", author);
            Map<String, Object> row = jdbcTemplate.queryForMap("SELECT created_by, updated_by, title FROM maintenance_windows WHERE id = ?", id);
            assertThat(row.get("created_by")).isNull();
            assertThat(row.get("updated_by")).isNull();
            assertThat(row.get("title")).isEqualTo("점검");
        }
    }

    @Nested
    class ServiceModeTable {
        private final java.sql.Timestamp t0 = java.sql.Timestamp.from(java.time.Instant.parse("2026-12-13T00:00:00Z"));

        @Test
        void defaultRowExistsAndOnlyIdOneIsAllowed() {
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM service_mode WHERE id = 1 AND enabled = FALSE", Long.class)).isEqualTo(1);
            assertRejected("ck_service_mode_single_row", "service_mode", Map.of("id", 2, "enabled", true, "updated_at", t0));
            assertRejected("service_mode_pkey", "service_mode", Map.of("id", 1, "enabled", true, "updated_at", t0));
            Map<String, Object> nullId = new LinkedHashMap<>();
            nullId.put("id", null);
            nullId.put("enabled", true);
            nullId.put("updated_at", t0);
            assertRejected("id", "service_mode", nullId);
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM service_mode", Long.class)).isEqualTo(1);
        }

        @Test
        void rejectsNullsAndTooLongMessageOnTheSingleRow() {
            for (String column : new String[] {"enabled", "updated_at", "version"}) {
                assertThatThrownBy(() -> jdbcTemplate.update("UPDATE service_mode SET " + column + " = NULL WHERE id = 1"))
                        .as(column).isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining(column);
            }
            assertThatThrownBy(() -> jdbcTemplate.update("UPDATE service_mode SET message = ? WHERE id = 1", "m".repeat(501)))
                    .isInstanceOf(DataAccessException.class).satisfies(e -> assertThat(sqlState(e)).isEqualTo("22001"));
            assertThatThrownBy(() -> jdbcTemplate.update("UPDATE service_mode SET updated_by = ? WHERE id = 1", userId + 999_999))
                    .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("service_mode_updated_by_fkey");
            String emoji = new String(Character.toChars(0x1F600));
            assertThat(jdbcTemplate.update("UPDATE service_mode SET message = ?, expected_end_at = NULL WHERE id = 1", emoji.repeat(500))).isEqualTo(1);
            assertThat(jdbcTemplate.update("UPDATE service_mode SET message = NULL WHERE id = 1")).isEqualTo(1);
        }

        @Test
        void deletingTheUpdaterKeepsTheRowWithNullUpdater() {
            long admin = insertUser("sm-updater@example.com");
            jdbcTemplate.update("UPDATE service_mode SET updated_by = ?, enabled = TRUE WHERE id = 1", admin);
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", admin);
            Map<String, Object> row = jdbcTemplate.queryForMap("SELECT updated_by, enabled FROM service_mode WHERE id = 1");
            assertThat(row.get("updated_by")).isNull();
            assertThat(row.get("enabled")).isEqualTo(true);
        }
    }
}
