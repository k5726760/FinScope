package com.soloproject.backend.analysis.classify;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;

import com.soloproject.backend.analytics.client.dto.ClassificationRequest;

/**
 * CLASSIFY prepare 결과: 하나의 읽기 스냅샷(REPEATABLE READ)에서 만든 입력 (P5 5-4).
 *
 * @param snapshotLedgerVersion prepare 때 읽은 {@code users.ledger_version}. apply에서 같아야 저장한다
 * @param targets               분류 대상(사용자 확정 제외), id 순
 * @param requests              분할 요청. 각 대상은 정확히 한 요청에만 대상으로 들어가고, 필요한 이력은 모두 들어 있다
 * @param source                원래 이벤트에서 다음 단계로 넘길 정보
 */
public record ClassificationInput(long userId, long snapshotLedgerVersion, LocalDate asOfDate, List<Row> targets,
                                  List<ClassificationRequest> requests, Source source, Stats stats) {

    public ClassificationInput {
        targets = List.copyOf(targets);
        requests = List.copyOf(requests);
    }

    /** 분류에 쓰는 거래 한 행 (스냅샷 값) */
    public record Row(long id, long version, LocalDate transactedOn, String normalizedDescription, String category,
                      long amountKrw, boolean userOverridden, String expenseType, String classificationReason,
                      Integer billingDay, boolean anomaly, boolean anomalyResultPresent, Long importId) {

        public YearMonth month() {
            return YearMonth.from(transactedOn);
        }
    }

    /**
     * 원래 이벤트의 업무 정보 (다음 ANOMALY 이벤트로 넘긴다).
     *
     * @param affected 원래 {@code affected[{category, date}]} (순서 유지, 중복 제거 전)
     * @param csv      CSV 이벤트의 import 정보 (수동 이벤트면 빈 맵)
     */
    public record Source(String trigger, List<Long> transactionIds, List<Map<String, String>> affected, Long importId,
                         Map<String, Object> csv, boolean legacy) {

        public Source {
            transactionIds = List.copyOf(transactionIds);
            affected = List.copyOf(affected);
            csv = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(csv));
        }
    }

    /** 측정·로그용 숫자 (값이나 설명은 담지 않음) */
    public record Stats(int targetCount, int poolCount, int bucketCount, int requestCount, int maxPoolPerRequest,
                        long readMillis) {
    }
}
