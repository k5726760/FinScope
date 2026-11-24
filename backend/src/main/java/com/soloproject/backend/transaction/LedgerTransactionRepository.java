package com.soloproject.backend.transaction;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

/** 사용자 데이터는 항상 user_id 조건으로 조회한다 (AGENTS §5). findById 후 주인 비교 방식은 쓰지 않는다. */
public interface LedgerTransactionRepository extends JpaRepository<LedgerTransaction, Long> {

    @Query("SELECT t FROM LedgerTransaction t WHERE t.id = :id AND t.userId = :userId AND t.deletedAt IS NULL")
    Optional<LedgerTransaction> findActive(@Param("id") long id, @Param("userId") long userId);

    /** 잠금 순서 ③: users를 먼저 잠근 뒤 호출한다. 삭제된 거래도 돌려준다(삭제 멱등 처리). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM LedgerTransaction t WHERE t.id = :id AND t.userId = :userId")
    Optional<LedgerTransaction> lockOwned(@Param("id") long id, @Param("userId") long userId);

    /** 분류 확정 applyToSimilar 대상 (id 순으로 잠근다) */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT t FROM LedgerTransaction t
             WHERE t.userId = :userId AND t.normalizedDescription = :normalized AND t.id <> :excludeId
               AND t.deletedAt IS NULL AND t.txType = 'EXPENSE' AND t.entryKind = 'NORMAL'
               AND (t.exclusionReason IS NULL OR t.exclusionReason <> 'CARD_PAYMENT')
             ORDER BY t.id
            """)
    List<LedgerTransaction> lockSimilar(@Param("userId") long userId, @Param("normalized") String normalized,
                                        @Param("excludeId") long excludeId);

    /** 같은 날짜·금액·정규화 가맹점의 기존 거래 (API §4.4 possibleDuplicates) */
    @Query("""
            SELECT t.id FROM LedgerTransaction t
             WHERE t.userId = :userId AND t.transactedOn = :date AND t.amountKrw = :amount
               AND t.normalizedDescription = :normalized AND t.deletedAt IS NULL AND t.id <> :excludeId
             ORDER BY t.id
            """)
    List<Long> findPossibleDuplicates(@Param("userId") long userId, @Param("date") LocalDate date,
                                      @Param("amount") long amount, @Param("normalized") String normalized,
                                      @Param("excludeId") long excludeId);
}
