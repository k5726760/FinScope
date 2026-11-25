package com.soloproject.backend.importbatch;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.idempotency.IdempotencyStore;

import tools.jackson.databind.json.JsonMapper;

/**
 * 업로드 접수 트랜잭션 (SPEC §2.5 ①-3, AGENTS §4.1). 키 기록·접수·응답 기록은 한 트랜잭션이다.
 * 잠금 순서: ⓪ 멱등성 키 UPSERT → ④ import_batches INSERT, 키 행 응답 기록. users는 잠그지 않는다
 * (import_batches INSERT의 FK 확인이 users에 KEY SHARE를 걸 뿐이며, 이 트랜잭션은 다른 잠금을 기다리며 users를 쥐고 있지 않다).
 */
@Service
public class ImportAcceptance {

    /** 접수 결과. created = 이번 요청이 새 import를 만들었는가 (false면 저장한 파일을 지운다) */
    public record Result(int status, String body, long importId, boolean created) {
    }

    private final IdempotencyStore idempotency;
    private final ImportBatchRepository imports;
    private final JsonMapper jsonMapper;

    public ImportAcceptance(IdempotencyStore idempotency, ImportBatchRepository imports, JsonMapper jsonMapper) {
        this.idempotency = idempotency;
        this.imports = imports;
        this.jsonMapper = jsonMapper;
    }

    @Transactional
    public Result accept(long userId, String idempotencyKey, String sourceType, BigDecimal exchangeRate,
                         String originalFilename, String fileSha256, String filePath) {
        String requestHash = requestHash(fileSha256, sourceType, exchangeRate);
        Optional<Instant> acquired = idempotency.tryAcquire(userId, idempotencyKey, requestHash);              // ⓪
        if (acquired.isEmpty()) {
            IdempotencyStore.StoredKey stored = idempotency.find(userId, idempotencyKey)
                    .orElseThrow(() -> new IllegalStateException("idempotency key vanished"));
            if (!stored.requestHash().equals(requestHash)) {
                throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REUSED, ImportErrorMessages.KEY_REUSED);
            }
            long storedId = jsonMapper.readTree(stored.responseBody()).get("importId").asLong();
            return new Result(stored.responseStatus(), stored.responseBody(), storedId, false);
        }

        Optional<Long> completed = imports.findCompletedBySha(userId, fileSha256);
        if (completed.isPresent()) {
            String body = body(completed.get(), "COMPLETED", completed.get());
            idempotency.saveResponse(userId, idempotencyKey, 200, body);                                       // ④
            return new Result(200, body, completed.get(), false);
        }

        long id = imports.insertPending(userId, sourceType, originalFilename, fileSha256, exchangeRate, filePath,
                acquired.get());                                                                              // ④
        String body = body(id, "PENDING", null);
        idempotency.saveResponse(userId, idempotencyKey, 202, body);
        return new Result(202, body, id, true);
    }

    private String body(long importId, String status, Long duplicateOf) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("importId", importId);
        m.put("status", status);
        m.put("duplicateOf", duplicateOf);
        return jsonMapper.writeValueAsString(m);
    }

    /** API §4.1: 파일 SHA-256 + sourceType + exchangeRate(끝자리 0 제거). 엔드포인트도 넣어 다른 API의 같은 키와 구분한다 */
    static String requestHash(String fileSha256, String sourceType, BigDecimal exchangeRate) {
        String canonical = String.join("\u001F", "POST /api/v1/me/imports", fileSha256, sourceType,
                exchangeRate == null ? "\u0000" : exchangeRate.stripTrailingZeros().toPlainString());
        return sha256Hex(canonical.getBytes(StandardCharsets.UTF_8));
    }

    static String sha256Hex(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
