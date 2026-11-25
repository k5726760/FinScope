package com.soloproject.backend.ingestion;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 카드 취소 행의 원거래 선택 규칙 (SPEC §2.2 규칙 5, 2026-11-25 승인 D5). 순수 로직이다.
 * <ul>
 *   <li>기간: [취소일 − 90일, 취소일] (당일 포함).</li>
 *   <li>후보: 같은 계좌·정규화 가맹점의 CSV 일반 지출(카드대금 제외, 조회 쿼리가 거른다) 중 같은 금액이고 아직 집계 제외되지 않은 것.
 *       같은 금액 = 외화면 원통화·원금액, 원화면 원화 금액.</li>
 *   <li>여러 건이면 거래일이 가장 최근, 같으면 id가 가장 작은 것.</li>
 *   <li>실패 사유: ① 같은 금액 후보가 모두 이미 취소와 연결 → ALREADY_REFUNDED, ② 같은 금액은 없고 다른 금액이 있음 → AMOUNT_MISMATCH,
 *       ③ 그 밖 → ORIGINAL_NOT_FOUND.</li>
 * </ul>
 */
public final class RefundMatching {

    public static final int WINDOW_DAYS = 90;

    /** 금액 비교 키: 외화면 (통화, 원금액), 원화면 (null, 원화 금액) */
    public record Money(long amountKrw, String originalCurrency, BigDecimal originalAmount) {
        boolean sameAs(Money other) {
            if (originalCurrency == null || other.originalCurrency == null) {
                return originalCurrency == null && other.originalCurrency == null && amountKrw == other.amountKrw;
            }
            return originalCurrency.equals(other.originalCurrency)
                    && originalAmount.compareTo(other.originalAmount) == 0;
        }
    }

    /** 원거래 후보 (같은 사용자·계좌·정규화 가맹점의 CSV 일반 지출). refunded = 이미 취소 행과 연결됨(REFUND_MATCHED) */
    public record Candidate(long id, LocalDate transactedOn, Money money, boolean refunded) {
    }

    public enum UnmatchedReason { ALREADY_REFUNDED, AMOUNT_MISMATCH, ORIGINAL_NOT_FOUND }

    /** 매칭 결과: matchedId가 있으면 성공, 없으면 reason */
    public record Decision(Optional<Long> matchedId, UnmatchedReason reason) {
        public static Decision matched(long id) {
            return new Decision(Optional.of(id), null);
        }

        public static Decision unmatched(UnmatchedReason reason) {
            return new Decision(Optional.empty(), Objects.requireNonNull(reason));
        }
    }

    private RefundMatching() {
    }

    public static LocalDate windowStart(LocalDate refundDate) {
        return refundDate.minusDays(WINDOW_DAYS);
    }

    public static Decision decide(LocalDate refundDate, Money refundMoney, List<Candidate> candidates) {
        LocalDate from = windowStart(refundDate);
        List<Candidate> inWindow = candidates.stream()
                .filter(c -> !c.transactedOn().isBefore(from) && !c.transactedOn().isAfter(refundDate))
                .toList();
        List<Candidate> sameAmount = inWindow.stream().filter(c -> c.money().sameAs(refundMoney)).toList();
        Optional<Candidate> best = sameAmount.stream()
                .filter(c -> !c.refunded())
                .min(Comparator.comparing(Candidate::transactedOn).reversed().thenComparingLong(Candidate::id));
        if (best.isPresent()) {
            return Decision.matched(best.get().id());
        }
        if (!sameAmount.isEmpty()) {
            return Decision.unmatched(UnmatchedReason.ALREADY_REFUNDED);
        }
        if (!inWindow.isEmpty()) {
            return Decision.unmatched(UnmatchedReason.AMOUNT_MISMATCH);
        }
        return Decision.unmatched(UnmatchedReason.ORIGINAL_NOT_FOUND);
    }
}
