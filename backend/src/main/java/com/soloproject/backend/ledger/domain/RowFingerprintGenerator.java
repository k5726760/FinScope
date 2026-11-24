package com.soloproject.backend.ledger.domain;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Locale;

/**
 * 행 단위 중복 판정 해시 (SPEC §2.4). 계산식은 이 클래스 한 곳에서만 구현한다 (AGENTS §4.2).
 * 값 사이 구분자는 U+001F(Unit Separator), 결과는 SHA-256 소문자 16진수 64자.
 */
public final class RowFingerprintGenerator {

    private static final char SEP = '\u001F';

    private RowFingerprintGenerator() {
    }

    /** 키 생성 시각 문자열: UTC, 마이크로초 6자리 고정 (예: 2026-11-24T06:31:00.123456Z) */
    private static final DateTimeFormatter KEY_CREATED_AT = DateTimeFormatter
            .ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withZone(ZoneOffset.UTC);

    /**
     * 수동 등록 거래: SHA-256(user_id, "MANUAL", idem_key, created_at) (SPEC §2.4, 2026-11-24 변경).
     * created_at은 이 요청이 선점한 멱등성 키의 생성 시각이다. 유효기간 안의 재전송은 같은 키 행을 쓰므로 거래가 새로 생기지 않고,
     * 만료된 키를 재사용할 때만 새 created_at이 부여되어 이전 거래와 다른 fingerprint가 된다.
     */
    public static String manual(long userId, String idempotencyKey, Instant keyCreatedAt) {
        return sha256(userId + String.valueOf(SEP) + "MANUAL" + SEP + idempotencyKey + SEP
                + formatKeyCreatedAt(keyCreatedAt));
    }

    /** UTC, 마이크로초로 자른 고정 길이 문자열 */
    public static String formatKeyCreatedAt(Instant keyCreatedAt) {
        return KEY_CREATED_AT.format(keyCreatedAt.truncatedTo(ChronoUnit.MICROS));
    }

    /**
     * 변경 전 수동 거래 식 SHA-256(user_id, "MANUAL", idem_key). 새 거래에는 쓰지 않는다.
     * 이미 저장된 거래의 fingerprint는 일괄 변경하지 않으므로, 호환성 검증(이전 식 행과 새 식 행의 공존)에만 쓴다.
     */
    public static String legacyManual(long userId, String idempotencyKey) {
        return sha256(userId + String.valueOf(SEP) + "MANUAL" + SEP + idempotencyKey);
    }

    /**
     * CSV 거래: SHA-256(user_id, transacted_on, tx_type, entry_kind, normalized_description, amount_key,
     * account_name, occurrence_index). account_name이 NULL이면 빈 문자열.
     */
    public static String csv(long userId, LocalDate transactedOn, String txType, String entryKind,
                             String normalizedDescription, String amountKey, String accountName, int occurrenceIndex) {
        return sha256(String.join(String.valueOf(SEP),
                Long.toString(userId), transactedOn.toString(), txType, entryKind, normalizedDescription, amountKey,
                accountName == null ? "" : accountName, Integer.toString(occurrenceIndex)));
    }

    /** 원화 거래 amount_key: "KRW:" + amount_krw */
    public static String krwAmountKey(long amountKrw) {
        return "KRW:" + amountKrw;
    }

    /** 외화 거래 amount_key: 통화 + ":" + 원금액(소수 둘째 자리 고정, 지수 표기 없음). 환율과 무관하다. */
    public static String foreignAmountKey(String currency, BigDecimal originalAmount) {
        return currency.toUpperCase(Locale.ROOT) + ":" + originalAmount.setScale(2).toPlainString();
    }

    static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
