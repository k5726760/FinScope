package com.soloproject.backend.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import com.soloproject.backend.support.HttpApiTest;

/**
 * 원장·프로필 변경과 outbox 이벤트 기록의 원자성 (AGENTS §2).
 * 이벤트 INSERT가 실패하면 같은 트랜잭션의 거래·원장 버전·멱등성 키·프로필 변경도 모두 롤백되어야 한다.
 * 같은 키로 다시 보내면 정상 처리된다(키가 남지 않았으므로).
 */
class OutboxAtomicityIntegrationTest extends HttpApiTest {

    @MockitoSpyBean
    private OutboxEventRecorder recorder;

    private String token;
    private long userId;

    /** 주입된 빈은 @Transactional 프록시이고, 그 안쪽 대상이 Mockito spy다. stub은 spy에 건다. */
    private OutboxEventRecorder spy() {
        return AopTestUtils.getUltimateTargetObject(recorder);
    }

    @BeforeEach
    void setUp() {
        Mockito.reset(spy());
        token = signupVerifiedAndLogin("owner@example.com", "Passw0rd!demo");
        userId = jdbcTemplate.queryForObject("SELECT id FROM users", Long.class);
    }

    private void failOutbox() {
        doThrow(new IllegalStateException("simulated outbox failure"))
                .when(spy()).record(anyLong(), anyString(), anyLong(), any(), any());
    }

    private int count(String table) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private long ledgerVersion() {
        return jdbcTemplate.queryForObject("SELECT ledger_version FROM users WHERE id = ?", Long.class, userId);
    }

    private static String cash(long amount) {
        return json("transactedOn", "2019-09-28", "description", "현금", "amount", amount, "txType", "EXPENSE",
                "category", "Groceries");
    }

    @Test
    void createRollsBackTransactionVersionAndIdempotencyKeyWhenOutboxFails() {
        failOutbox();
        Res failed = postJson("/api/v1/me/transactions", cash(1_000), "Authorization", bearer(token),
                "Idempotency-Key", "k-1");

        assertThat(failed.status()).isEqualTo(500);
        assertThat(failed.json().get("code").asString()).isEqualTo("INTERNAL_ERROR");
        assertThat(count("transactions")).isZero();
        assertThat(count("idempotency_keys")).isZero();
        assertThat(count("outbox_events")).isZero();
        assertThat(ledgerVersion()).isZero();

        doCallRealMethod().when(spy()).record(anyLong(), anyString(), anyLong(), any(), any());
        Res retry = postJson("/api/v1/me/transactions", cash(1_000), "Authorization", bearer(token),
                "Idempotency-Key", "k-1");
        assertThat(retry.status()).isEqualTo(201);
        assertThat(count("transactions")).isEqualTo(1);
        assertThat(count("outbox_events")).isEqualTo(1);
        assertThat(ledgerVersion()).isEqualTo(1);
    }

    @Test
    void updateAndDeleteRollBackWhenOutboxFails() {
        long id = postJson("/api/v1/me/transactions", cash(1_000), "Authorization", bearer(token),
                "Idempotency-Key", "k-1").json().get("transaction").get("id").asLong();
        failOutbox();

        assertThat(patchJson("/api/v1/me/transactions/" + id, json("amount", 2_000), "Authorization", bearer(token),
                "If-Match", "\"0\"").status()).isEqualTo(500);
        assertThat(delete("/api/v1/me/transactions/" + id, "Authorization", bearer(token)).status()).isEqualTo(500);
        assertThat(patchJson("/api/v1/me/transactions/" + id + "/expense-type", json("expenseType", "FIXED"),
                "Authorization", bearer(token), "If-Match", "\"0\"").status()).isEqualTo(500);

        assertThat(jdbcTemplate.queryForMap("SELECT amount_krw, version, deleted_at, expense_type, is_user_overridden "
                + "FROM transactions WHERE id = ?", id))
                .containsEntry("amount_krw", 1_000L).containsEntry("version", 0L).containsEntry("deleted_at", null)
                .containsEntry("expense_type", "UNCLASSIFIED").containsEntry("is_user_overridden", false);
        assertThat(ledgerVersion()).isEqualTo(1);
        assertThat(count("outbox_events")).isEqualTo(1);
    }

    @Test
    void profileCreateRollsBackWhenOutboxFails() {
        failOutbox();
        Res res = putJson("/api/v1/me/financial-profile", json("currentBalance", 1, "balanceAsOf", "2019-10-01",
                "payCycle", "MONTHLY", "payAmount", 1, "payday", 25), "Authorization", bearer(token));

        assertThat(res.status()).isEqualTo(500);
        assertThat(count("financial_profiles")).isZero();
        assertThat(count("outbox_events")).isZero();
    }

    @Test
    void recorderRefusesToRunOutsideTransaction() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> recorder.record(userId, "TRANSACTION", 1L,
                OutboxEventType.ClassificationRequested, java.util.Map.of()))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        assertThat(count("outbox_events")).isZero();
    }
}
