package com.soloproject.backend.ingestion;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 어댑터 공통 내부 모델 (SPEC §2.1). 소스 형식과 무관하게 이 모양으로 바꾼 뒤 정규화·검증·적재는 공통 로직을 쓴다.
 *
 * @param rowNumber    헤더를 뺀 CSV 레코드 순번(1부터, SPEC §2.5 ⑤)
 * @param amount       원본 단위의 양수 금액(USD면 달러, KRW면 원). 방향은 txType·refund가 나타낸다
 * @param currency     원본 통화 코드 ({@code USD}, {@code KRW})
 * @param txType       {@code EXPENSE} 또는 {@code INCOME}
 * @param refund       카드 취소 행 여부 (SPEC §2.2 규칙 5)
 * @param category     표준 카테고리 코드
 * @param accountName  계좌·카드명 (없으면 null)
 */
public record RawTransaction(int rowNumber, LocalDate transactedOn, String description, BigDecimal amount,
                             String currency, String txType, boolean refund, String category, String accountName) {
}
