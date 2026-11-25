package com.soloproject.backend.ingestion;

/**
 * 소스별 CSV 어댑터 (SPEC §2.1, AGENTS §1.1). 새 카드사 형식은 이 인터페이스의 구현체를 Spring 빈으로 추가하면 지원된다.
 * 구현체는 형식 검증과 {@link RawTransaction} 변환만 하고, 환율·fingerprint·집계 제외 같은 정규화는 공통 로직이 한다.
 */
public interface TransactionIngestionAdapter {

    /** {@code import_batches.source_type} 값 */
    String sourceType();

    /**
     * 파일 전체를 파싱한다. 인코딩·헤더·CSV 구조가 잘못됐으면 {@link InvalidFileFormatException},
     * 개별 행의 문제는 {@link ParseResult#failures()}로 돌려준다.
     */
    ParseResult parse(byte[] content);
}
