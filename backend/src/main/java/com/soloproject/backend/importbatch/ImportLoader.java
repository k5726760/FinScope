package com.soloproject.backend.importbatch;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.ingestion.NormalizedImport;
import com.soloproject.backend.ingestion.NormalizedRow;
import com.soloproject.backend.ingestion.RefundMatching;
import com.soloproject.backend.ingestion.RowFailure;
import com.soloproject.backend.ledger.LedgerQueries;
import com.soloproject.backend.outbox.OutboxEventRecorder;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.user.UserRepository;

import tools.jackson.databind.json.JsonMapper;

/**
 * CSV 적재 <b>단일 트랜잭션</b> (SPEC §2.5 ③, §3.0 잠금 순서, AGENTS §2).
 * <ol>
 *   <li>⓪ import 행 FOR UPDATE + claim_token 확인. 선점을 잃었으면 users를 건드리기 전에 롤백.</li>
 *   <li>① users FOR NO KEY UPDATE (버전은 아직 올리지 않는다).</li>
 *   <li>수집 기간 확대 여부를 새 import 반영 전에 계산.</li>
 *   <li>③ 거래 INSERT ... ON CONFLICT DO NOTHING (JDBC batch, 커밋 단위 아님), 저장 건수는 import_id로 다시 센다.</li>
 *   <li>③ 사용자의 모든 미매칭 취소 행 매칭(이번 파일 + 이전 import 재매칭).</li>
 *   <li>새 거래·환불 매칭·수집 기간 확대 중 하나라도 있으면 ledger_version +1.</li>
 *   <li>④ 다른 import의 경고 갱신, COMPLETED(토큰 조건, 0건이면 전체 롤백), 버전을 올렸으면 ClassificationRequested.</li>
 * </ol>
 * 거래·매칭·버전·경고·상태·이벤트는 함께 커밋되거나 함께 롤백된다.
 */
@Service
public class ImportLoader {

    private static final int FAILED_ROWS_STORED = 100;

    /** 적재 결과 (테스트·로그용) */
    public record LoadResult(int insertedCount, int skippedDuplicateCount, int refundMatchedCount,
                             boolean ledgerChanged) {
    }

    private final ImportBatchRepository imports;
    private final ImportLedgerWriter writer;
    private final UserRepository users;
    private final LedgerQueries ledgerQueries;
    private final OutboxEventRecorder outbox;
    private final ImportProperties properties;
    private final ObjectProvider<ImportLoadHook> hooks;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public ImportLoader(ImportBatchRepository imports, ImportLedgerWriter writer, UserRepository users,
                        LedgerQueries ledgerQueries, OutboxEventRecorder outbox, ImportProperties properties,
                        ObjectProvider<ImportLoadHook> hooks, JsonMapper jsonMapper, Clock clock) {
        this.imports = imports;
        this.writer = writer;
        this.users = users;
        this.ledgerQueries = ledgerQueries;
        this.outbox = outbox;
        this.properties = properties;
        this.hooks = hooks;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    @Transactional
    public LoadResult load(ImportBatchRepository.Claimed claim, NormalizedImport normalized) {
        long importId = claim.id();
        long userId = claim.userId();
        if (!imports.lockAndVerifyClaim(importId, claim.token())) {                                        // ⓪
            throw new LostClaimException(importId);
        }
        users.lockForLedgerUpdate(userId).orElseThrow(() -> new LostClaimException(importId));                  // ①
        boolean expanded = ledgerQueries.coverageExpandedBy(userId, normalized.periodStart(),
                normalized.periodEnd());
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);

        writer.insertRows(userId, importId, normalized.rows(), now, properties.jdbcBatchSize());          // ③
        int inserted = writer.countByImport(importId);
        int skipped = normalized.rows().size() - inserted;

        Map<String, Integer> rowByFingerprint = new HashMap<>();
        for (NormalizedRow r : normalized.rows()) {
            rowByFingerprint.put(r.rowFingerprint(), r.rowNumber());
        }
        Map<String, Long> newIds = writer.idsByFingerprint(importId);
        Map<Long, Integer> rowById = new HashMap<>();
        newIds.forEach((fp, id) -> rowById.put(id, rowByFingerprint.get(fp)));

        // 환불 매칭·재매칭
        List<ImportWarnings.Item> warnings = new ArrayList<>();
        List<ImportLedgerWriter.Original> originals = new ArrayList<>();
        Map<Long, Map<Long, String>> otherImports = new TreeMap<>();   // importId → (취소 행 id → 새 사유, null이면 매칭됨)
        for (ImportLedgerWriter.RefundRow refund : writer.lockUnmatchedRefunds(userId)) {
            RefundMatching.Decision d = RefundMatching.decide(refund.transactedOn(), refund.money(),
                    writer.lockCandidates(userId, refund));
            String reason = d.matchedId().isPresent() ? null : d.reason().name();
            d.matchedId().ifPresent(originalId -> originals.add(writer.link(refund.id(), originalId, now)));
            if (Objects.equals(refund.importId(), importId)) {
                if (reason != null) {
                    warnings.add(ImportWarnings.Item.refundUnmatched(rowById.get(refund.id()), reason, refund.id()));
                }
            } else if (refund.importId() != null) {
                otherImports.computeIfAbsent(refund.importId(), k -> new HashMap<>()).put(refund.id(), reason);
            }
        }
        for (ImportLedgerWriter.ManualDuplicate md : writer.manualDuplicates(userId, normalized.rows(), newIds,
                normalized.periodStart(), normalized.periodEnd())) {
            warnings.add(ImportWarnings.Item.manualDuplicate(rowById.get(md.csvTransactionId()),
                    md.manualTransactionId()));
        }
        warnings.sort(Comparator.comparingInt(ImportWarnings.Item::row).thenComparing(ImportWarnings.Item::type));

        boolean changed = inserted > 0 || !originals.isEmpty() || expanded;
        if (changed) {
            users.incrementLedgerVersion(userId);
        }
        hooks.ifAvailable(h -> h.beforeComplete(importId));

        updateOtherImportWarnings(otherImports);                                                           // ④
        List<Map<String, Object>> failedRows = normalized.failures().stream().limit(FAILED_ROWS_STORED)
                .map(ImportLoader::failedRow).toList();
        int updated = imports.markCompleted(importId, claim.token(), now, normalized.totalRows(), inserted, skipped,
                normalized.failedCount(), jsonMapper.writeValueAsString(failedRows), normalized.periodStart(),
                normalized.periodEnd(), ImportWarnings.toJson(jsonMapper, warnings));
        if (updated != 1) {
            throw new LostClaimException(importId);
        }
        if (changed) {
            outbox.record(userId, "IMPORT_BATCH", importId, OutboxEventType.ClassificationRequested,
                    payload(importId, inserted, expanded, normalized, originals));
        }
        return new LoadResult(inserted, skipped, originals.size(), changed);
    }

    /** 재매칭된 취소 행의 경고는 지우고, 여전히 미매칭이면 사유를 최신으로 바꾼다 (같은 트랜잭션, D1) */
    private void updateOtherImportWarnings(Map<Long, Map<Long, String>> otherImports) {
        for (Map.Entry<Long, Map<Long, String>> e : otherImports.entrySet()) {
            String json = imports.lockWarnings(e.getKey()).orElse(null);
            List<ImportWarnings.Item> items = ImportWarnings.fromJson(jsonMapper, json);
            List<ImportWarnings.Item> next = new ArrayList<>();
            boolean modified = false;
            for (ImportWarnings.Item item : items) {
                Long refundId = item.refundTransactionId();
                if (refundId != null && e.getValue().containsKey(refundId)) {
                    String reason = e.getValue().get(refundId);
                    if (reason == null) {
                        modified = true;              // 매칭됨: 경고 삭제
                        continue;
                    }
                    if (!reason.equals(item.reason())) {
                        item = item.withReason(reason);
                        modified = true;
                    }
                }
                next.add(item);
            }
            if (modified) {
                imports.updateWarnings(e.getKey(), ImportWarnings.toJson(jsonMapper, next));
            }
        }
    }

    /**
     * 이벤트 페이로드 (P5 분류 단계 입력). 새 거래는 import_id로 찾는다(수만 건의 id를 넣지 않는다).
     * 환불로 제외된 원거래의 (카테고리, 날짜)와 수집 기간 변화를 함께 넣어 이상 판정·예측 영향 범위를 넘긴다 (SPEC §2.2, §3.0).
     */
    private static Map<String, Object> payload(long importId, int inserted, boolean expanded,
                                               NormalizedImport normalized,
                                               List<ImportLedgerWriter.Original> originals) {
        Set<Map<String, String>> affected = new LinkedHashSet<>();
        originals.forEach(o -> affected.add(Map.of("category", o.category(), "date", o.transactedOn().toString())));
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("trigger", "CSV_IMPORTED");
        p.put("import_id", importId);
        p.put("inserted_count", inserted);
        p.put("coverage_expanded", expanded);
        p.put("period_start", normalized.periodStart().toString());
        p.put("period_end", normalized.periodEnd().toString());
        p.put("transaction_ids", originals.stream().map(ImportLedgerWriter.Original::id).toList());
        p.put("affected", List.copyOf(affected));
        return p;
    }

    static Map<String, Object> failedRow(RowFailure f) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("row", f.row());
        m.put("reason", f.reason());
        return m;
    }
}
