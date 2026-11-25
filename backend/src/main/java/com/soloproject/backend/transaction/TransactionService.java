package com.soloproject.backend.transaction;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.idempotency.IdempotencyStore;
import com.soloproject.backend.ledger.domain.DescriptionNormalizer;
import com.soloproject.backend.ledger.domain.RowFingerprintGenerator;
import com.soloproject.backend.ledger.domain.StandardCategories;
import com.soloproject.backend.outbox.OutboxEventRecorder;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.transaction.dto.CreateTransactionRequest;
import com.soloproject.backend.transaction.dto.TransactionView;
import com.soloproject.backend.user.UserRepository;

import tools.jackson.databind.json.JsonMapper;

/**
 * 수동 거래 원장 (SPEC §2.4, §2.7, §3.0; API §4.4). 잠금 순서는 SPEC §3.0 표를 따른다:
 * <ul>
 *   <li>수동 등록: ⓪ 멱등성 키 INSERT → ① users FOR NO KEY UPDATE → ③ 거래 INSERT → 원장 버전 +1 → ④ 응답 기록, 이벤트</li>
 *   <li>수정·삭제·분류 확정: ① users FOR NO KEY UPDATE → ③ 거래 FOR UPDATE·UPDATE(@Version) → 바뀌었으면 원장 버전 +1 → ④ 이벤트</li>
 * </ul>
 * 원장 변경과 outbox 이벤트는 같은 트랜잭션에서 함께 커밋되거나 함께 롤백된다 (AGENTS §2).
 */
@Service
public class TransactionService {

    public record Stored(int status, String body, long transactionId) {
    }

    public record Updated(TransactionView transaction) {
    }

    public record ExpenseTypeResult(int updatedCount, TransactionView transaction) {
    }

    private final LedgerTransactionRepository transactions;
    private final UserRepository users;
    private final IdempotencyStore idempotency;
    private final OutboxEventRecorder outbox;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public TransactionService(LedgerTransactionRepository transactions, UserRepository users,
                              IdempotencyStore idempotency, OutboxEventRecorder outbox, JsonMapper jsonMapper,
                              Clock clock) {
        this.transactions = transactions;
        this.users = users;
        this.idempotency = idempotency;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    // ================================================================== 수동 등록

    /**
     * 같은 키·같은 요청이면 저장된 응답(같은 상태 코드)을, 같은 키·다른 요청이면 409 IDEMPOTENCY_KEY_REUSED.
     * 오류가 나면 트랜잭션이 롤백되어 키도 남지 않으므로 같은 키로 다시 시도할 수 있다.
     */
    @Transactional
    public Stored create(long userId, String idempotencyKey, CreateTransactionRequest request) {
        ManualFields fields = validateCreate(request);
        String requestHash = requestHash(fields);

        java.util.Optional<Instant> acquired = idempotency.tryAcquire(userId, idempotencyKey, requestHash);  // ⓪
        if (acquired.isEmpty()) {
            IdempotencyStore.StoredKey stored = idempotency.find(userId, idempotencyKey)
                    .orElseThrow(() -> new IllegalStateException("idempotency key vanished"));
            if (!stored.requestHash().equals(requestHash)) {
                throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
            }
            // 이미 처리된 요청의 재전송: users를 건드리지 않으므로 버전도 이벤트도 생기지 않는다
            long storedId = jsonMapper.readTree(stored.responseBody()).get("transaction").get("id").asLong();
            return new Stored(stored.responseStatus(), stored.responseBody(), storedId);
        }

        users.lockForLedgerUpdate(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));           // ①
        Instant now = clock.instant();
        LedgerTransaction tx = LedgerTransaction.manual(userId, fields,
                RowFingerprintGenerator.manual(userId, idempotencyKey, acquired.get()), now);
        transactions.saveAndFlush(tx);                                                                       // ③
        users.incrementLedgerVersion(userId);

        List<Long> duplicates = transactions.findPossibleDuplicates(userId, tx.getTransactedOn(), tx.getAmountKrw(),
                tx.getNormalizedDescription(), tx.getId());
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("transaction", TransactionView.from(tx));
        response.put("possibleDuplicates", duplicates);
        String body = jsonMapper.writeValueAsString(response);

        idempotency.saveResponse(userId, idempotencyKey, 201, body);                                         // ④
        outbox.record(userId, "TRANSACTION", tx.getId(), OutboxEventType.ClassificationRequested,
                payload("MANUAL_CREATED", List.of(tx.getId()), affected(Set.of(), tx)));
        return new Stored(201, body, tx.getId());
    }

    // ================================================================== 조회

    @Transactional(readOnly = true)
    public TransactionView get(long userId, long id) {
        return transactions.findActive(id, userId).map(TransactionView::from)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    // ================================================================== 수정

    @Transactional
    public Updated update(long userId, long id, long ifMatchVersion, PatchFields patch) {
        users.lockForLedgerUpdate(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));           // ①
        LedgerTransaction tx = transactions.lockOwned(id, userId)                                            // ③
                .filter(t -> !t.isDeleted())
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!tx.isManual()) {
            throw new ApiException(ErrorCode.TRANSACTION_NOT_EDITABLE);
        }
        if (tx.getVersion() != ifMatchVersion) {
            throw new ApiException(ErrorCode.CONCURRENT_MODIFICATION);
        }
        ManualFields before = tx.ledgerFields();
        ManualFields after = patch.applyTo(before);
        validateLedgerFields(after);
        if (after.equals(before)) {
            return new Updated(TransactionView.from(tx)); // 실제 변경 없음: 버전·이벤트 그대로
        }
        String beforeCategory = tx.getCategory();
        LocalDate beforeDate = tx.getTransactedOn();
        boolean wasExpense = LedgerTransaction.EXPENSE.equals(tx.getTxType());

        tx.applyLedgerFields(after, clock.instant());
        transactions.saveAndFlush(tx);                       // UPDATE ... WHERE version = ? → version + 1
        users.incrementLedgerVersion(userId);

        Set<Map<String, String>> affected = new LinkedHashSet<>();
        if (wasExpense) {
            affected.add(Map.of("category", beforeCategory, "date", beforeDate.toString()));                 // 수정 전
        }
        outbox.record(userId, "TRANSACTION", tx.getId(), OutboxEventType.ClassificationRequested,
                payload("MANUAL_UPDATED", List.of(tx.getId()), affected(affected, tx)));                    // ④
        return new Updated(TransactionView.from(tx));
    }

    // ================================================================== 삭제 (소프트 삭제, 멱등)

    /** 이미 삭제된 거래도 성공(204). 수정·조회는 404. */
    @Transactional
    public void delete(long userId, long id, Long ifMatchVersion) {
        users.lockForLedgerUpdate(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));           // ①
        LedgerTransaction tx = transactions.lockOwned(id, userId)                                            // ③
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!tx.isManual()) {
            throw new ApiException(ErrorCode.TRANSACTION_NOT_EDITABLE);
        }
        if (tx.isDeleted()) {
            return;
        }
        if (ifMatchVersion != null && tx.getVersion() != ifMatchVersion) {
            throw new ApiException(ErrorCode.CONCURRENT_MODIFICATION);
        }
        tx.softDelete(clock.instant());
        transactions.saveAndFlush(tx);
        users.incrementLedgerVersion(userId);
        outbox.record(userId, "TRANSACTION", tx.getId(), OutboxEventType.AnomalyCheckRequested,
                payload("MANUAL_DELETED", List.of(tx.getId()), affected(Set.of(), tx)));                    // ④
    }

    // ================================================================== 분류 확정

    /** 원장 값은 바꾸지 않고 분석 라벨만 확정한다 (모든 지출 거래, CSV 포함). 수입·카드대금·취소 행은 400. */
    @Transactional
    public ExpenseTypeResult confirmExpenseType(long userId, long id, long ifMatchVersion, String expenseType,
                                                boolean applyToSimilar) {
        users.lockForLedgerUpdate(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));           // ①
        LedgerTransaction target = transactions.lockOwned(id, userId)                                        // ③
                .filter(t -> !t.isDeleted())
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!target.isClassifiable()) {
            throw ApiException.invalid("expenseType", "income, card payment and refund rows cannot be classified");
        }
        if (target.getVersion() != ifMatchVersion) {
            throw new ApiException(ErrorCode.CONCURRENT_MODIFICATION);
        }
        Instant now = clock.instant();
        List<LedgerTransaction> changed = new ArrayList<>();
        if (target.confirmExpenseType(expenseType, now)) {
            changed.add(target);
        }
        if (applyToSimilar) {
            for (LedgerTransaction other : transactions.lockSimilar(userId, target.getNormalizedDescription(), id)) {
                if (other.confirmExpenseType(expenseType, now)) {
                    changed.add(other);
                }
            }
        }
        if (!changed.isEmpty()) {
            transactions.saveAllAndFlush(changed);
            users.incrementLedgerVersion(userId);
            Set<Map<String, String>> affected = new LinkedHashSet<>();
            changed.forEach(t -> affected.add(Map.of("category", t.getCategory(), "date", t.getTransactedOn().toString())));
            outbox.record(userId, "TRANSACTION", target.getId(), OutboxEventType.AnomalyCheckRequested,
                    payload("USER_OVERRIDE", changed.stream().map(LedgerTransaction::getId).toList(),
                            List.copyOf(affected)));                                                          // ④
        }
        return new ExpenseTypeResult(changed.size(), TransactionView.from(target));
    }

    // ================================================================== helpers

    /** 이벤트 페이로드: 대상 거래와 이상 판정 영향 범위(카테고리, 날짜) (SPEC §3.C) */
    private static Map<String, Object> payload(String trigger, List<Long> ids, List<Map<String, String>> affected) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("trigger", trigger);
        p.put("transaction_ids", ids);
        p.put("affected", affected);
        return p;
    }

    private static List<Map<String, String>> affected(Set<Map<String, String>> extra, LedgerTransaction tx) {
        Set<Map<String, String>> all = new LinkedHashSet<>(extra);
        if (LedgerTransaction.EXPENSE.equals(tx.getTxType())) {
            all.add(Map.of("category", tx.getCategory(), "date", tx.getTransactedOn().toString()));
        }
        return List.copyOf(all);
    }

    private ManualFields validateCreate(CreateTransactionRequest r) {
        ManualFields f = new ManualFields(r.transactedOn(), r.description(), r.amount(), r.txType(), r.category(),
                r.accountName());
        validateLedgerFields(f);
        return f;
    }

    private void validateLedgerFields(ManualFields f) {
        List<FieldErrorDetail> errors = new ArrayList<>();
        if (f.transactedOn().isAfter(LocalDate.now(clock.withZone(TimeConfig.BUSINESS_ZONE)))) {
            errors.add(new FieldErrorDetail("transactedOn", "must not be in the future"));
        }
        if (!StandardCategories.contains(f.category())) {
            errors.add(new FieldErrorDetail("category", "must be one of GET /api/v1/categories"));
        }
        if (DescriptionNormalizer.normalize(f.description()).isEmpty()) {
            errors.add(new FieldErrorDetail("description", "must contain a letter or digit"));
        }
        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }
    }

    /** 같은 키·다른 요청 판별용 해시 (필드 순서 고정, U+001F 구분) */
    static String requestHash(ManualFields f) {
        String canonical = String.join("\u001F", "POST /api/v1/me/transactions", f.transactedOn().toString(),
                f.description(), Long.toString(f.amount()), f.txType(), f.category(),
                f.accountName() == null ? "\u0000" : f.accountName());
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
