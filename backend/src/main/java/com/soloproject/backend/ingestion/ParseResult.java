package com.soloproject.backend.ingestion;

import java.util.List;

/**
 * 어댑터 파싱 결과.
 *
 * @param rows      형식 검증을 통과한 행 (파일 순서)
 * @param failures  형식 검증에 실패한 행
 * @param totalRows 헤더를 뺀 전체 데이터 레코드 수 (= rows + failures)
 */
public record ParseResult(List<RawTransaction> rows, List<RowFailure> failures, int totalRows) {

    public ParseResult {
        rows = List.copyOf(rows);
        failures = List.copyOf(failures);
    }
}
