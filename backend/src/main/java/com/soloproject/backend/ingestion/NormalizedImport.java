package com.soloproject.backend.ingestion;

import java.time.LocalDate;
import java.util.List;

/**
 * 정규화 결과 (SPEC §2.5 ③-1: 트랜잭션을 열기 전에 만든다).
 *
 * @param rows        적재할 정상 행 (파일 순서, fingerprint는 파일 안에서 모두 다르다)
 * @param failures    실패 행 전체 (행 번호 순)
 * @param totalRows   헤더를 뺀 데이터 레코드 수
 * @param periodStart 정상 행의 최소 거래일 (정상 행이 없으면 null)
 * @param periodEnd   정상 행의 최대 거래일 (미래 날짜 행은 실패이므로 포함되지 않는다)
 */
public record NormalizedImport(List<NormalizedRow> rows, List<RowFailure> failures, int totalRows,
                               LocalDate periodStart, LocalDate periodEnd) {

    public NormalizedImport {
        rows = List.copyOf(rows);
        failures = List.copyOf(failures);
    }

    public int failedCount() {
        return failures.size();
    }

    /** 실패율이 50%를 넘는가 (실패 × 2 > 전체). 정확히 50%는 false (SPEC §2.5 ⑤) */
    public boolean exceedsFailureThreshold() {
        return (long) failures.size() * 2 > totalRows;
    }
}
