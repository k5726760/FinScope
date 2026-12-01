package com.soloproject.backend.analysis.anomaly;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;

/**
 * ANOMALY prepare 결과: 하나의 읽기 스냅샷(REPEATABLE READ)에서 만든 입력 (P5 5-5).
 *
 * @param ledgerVersion   prepare 때 읽은 {@code users.ledger_version}. 요청에 넣고, apply에서 같아야 저장한다
 * @param analysisVersion prepare 때 읽은 {@code users.analysis_version} (진단용. 판정 저장의 충돌 기준이 아니다)
 * @param targets         판정 대상 전체(BASELINE_TOO_LARGE 포함), id 순
 * @param sampleSizes     대상별 기준 분포 건수 n(t) (같은 스냅샷에서 Java로 센 값). Python {@code sample_size}와 같아야 한다
 * @param tooLarge        n(t) &gt; 5,000이라 Analytics에 보내지 않고 Core가 BASELINE_TOO_LARGE로 정한 대상
 * @param requests        분할 요청. 나머지 대상은 정확히 한 요청에만 대상으로 들어가고, 기준 분포 전체가 그 요청에 있다
 */
public record AnomalyInput(long userId, long ledgerVersion, long analysisVersion, LocalDate asOfDate,
                           List<Row> targets, Map<Long, Integer> sampleSizes, Set<Long> tooLarge,
                           List<AnomalyDetectionRequest> requests, Source source, Stats stats) {

    public AnomalyInput {
        targets = List.copyOf(targets);
        sampleSizes = Map.copyOf(sampleSizes);
        tooLarge = Set.copyOf(tooLarge);
        requests = List.copyOf(requests);
    }

    /** 판정 대상·기준 분포의 한 행 (스냅샷 값). 적격 조건은 {@link AnomalyInputReader#ELIGIBLE} */
    public record Row(long id, long version, LocalDate transactedOn, String category, long amountKrw, boolean anomaly,
                      String anomalyReason, BigDecimal anomalyScore, Long importId) {
    }

    /** 영향 키: (카테고리, 날짜)의 적격 집합이 바뀌었다 */
    public record Key(String category, LocalDate date) {
    }

    /**
     * 원래 이벤트의 업무 정보 (다음 FORECAST 이벤트로 넘긴다).
     *
     * @param trigger                 이 이벤트의 trigger (CLASSIFIED·USER_OVERRIDE·MANUAL_DELETED)
     * @param sourceTrigger           파이프라인을 시작한 변경 (CLASSIFIED면 source_trigger, 아니면 trigger)
     * @param sourceEventId           파이프라인을 시작한 이벤트 (CLASSIFIED면 source_event_id, 아니면 null)
     * @param csv                     CSV 이벤트의 import 정보 (inserted_count·coverage_expanded·period_start·period_end)
     * @param classifiedLedgerVersion CLASSIFY가 남긴 진단용 버전 (쓰지 않는다)
     */
    public record Source(String trigger, String sourceTrigger, String sourceEventId, List<Long> transactionIds,
                         List<Key> affected, Long importId, Map<String, Object> csv, Long classifiedLedgerVersion) {

        public Source {
            transactionIds = List.copyOf(transactionIds);
            affected = List.copyOf(affected);
            csv = Collections.unmodifiableMap(new LinkedHashMap<>(csv));
        }
    }

    /** 측정·로그용 숫자 (값·설명은 담지 않음) */
    public record Stats(int targetCount, int poolCount, int tooLargeCount, int requestCount, int maxTargetsPerRequest,
                        int maxBaselinePerRequest, long maxWorkPerRequest, long totalWork, long readMillis) {
    }
}
