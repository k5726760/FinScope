package com.soloproject.backend.importbatch;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorMessages;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.importbatch.dto.ImportSummary;
import com.soloproject.backend.importbatch.dto.ImportView;

import io.swagger.v3.oas.annotations.media.Schema;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 업로드 상태·이력 조회 (API §4.2, §4.3). 항상 user_id 조건으로 조회하고, 다른 사용자의 import는 404 (AGENTS §5). */
@Service
public class ImportQueryService {

    @Schema(name = "ImportPage", description = "업로드 이력 페이지 (커서 페이지네이션, API §1.6)")
    public record Page(List<ImportSummary> items,
                       @Schema(description = "다음 페이지 커서(불투명 base64url). 마지막 페이지면 null", nullable = true) String nextCursor,
                       boolean hasNext) {
    }

    private record CursorKey(Instant createdAt, long id) {
    }

    /**
     * 업로드 상세 조회에서 대상이 없을 때의 문구 (2026-12-15 X13 오류 문구 개선 1-7). 없음·다른 사용자의 업로드를 구분하지 않는다.
     * 코드는 RESOURCE_NOT_FOUND 그대로이고 공통 문구는 바꾸지 않는다.
     */
    public static final String IMPORT_NOT_FOUND_MESSAGE = "업로드 내역을 찾을 수 없습니다.";

    private final ImportBatchRepository imports;
    private final JsonMapper jsonMapper;

    public ImportQueryService(ImportBatchRepository imports, JsonMapper jsonMapper) {
        this.imports = imports;
        this.jsonMapper = jsonMapper;
    }

    @Transactional(readOnly = true)
    public ImportView get(long userId, long importId) {
        ImportBatchRepository.ImportRow r = imports.findOwned(importId, userId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND, IMPORT_NOT_FOUND_MESSAGE));
        return new ImportView(r.id(), r.sourceType(), r.originalFilename(), r.status(), rate(r.exchangeRate()),
                r.totalRows(), r.insertedCount(), r.skippedDuplicateCount(), r.failedCount(), failedRows(r.failedRowsJson()),
                r.periodStart(), r.periodEnd(), warnings(r.warningsJson()),
                ImportWarnings.totalCount(jsonMapper, r.warningsJson()), r.errorMessage(), kst(r.createdAt()),
                kst(r.completedAt()));
    }

    @Transactional(readOnly = true)
    public Page list(long userId, int limit, String cursor) {
        CursorKey after = cursor == null || cursor.isBlank() ? null : decode(cursor);
        List<ImportBatchRepository.ImportRow> rows = imports.listOwned(userId,
                after == null ? null : after.createdAt(), after == null ? null : after.id(), limit + 1);
        boolean hasNext = rows.size() > limit;
        List<ImportBatchRepository.ImportRow> page = hasNext ? rows.subList(0, limit) : rows;
        List<ImportSummary> items = new ArrayList<>();
        for (ImportBatchRepository.ImportRow r : page) {
            items.add(new ImportSummary(r.id(), r.sourceType(), r.originalFilename(), r.status(), rate(r.exchangeRate()),
                    r.totalRows(), r.insertedCount(), r.skippedDuplicateCount(), r.failedCount(),
                    ImportWarnings.totalCount(jsonMapper, r.warningsJson()), r.periodStart(),
                    r.periodEnd(), r.errorMessage(), kst(r.createdAt()), kst(r.completedAt())));
        }
        String next = hasNext ? encode(page.getLast()) : null;
        return new Page(items, next, hasNext);
    }

    private List<ImportView.FailedRow> failedRows(String json) {
        List<ImportView.FailedRow> list = new ArrayList<>();
        if (json == null) {
            return list;
        }
        for (JsonNode n : jsonMapper.readTree(json)) {
            list.add(new ImportView.FailedRow(n.get("row").asInt(), n.get("reason").asString()));
        }
        return list;
    }

    private List<Map<String, Object>> warnings(String json) {
        return ImportWarnings.forApi(jsonMapper, json);
    }

    private static String rate(BigDecimal rate) {
        return rate == null ? null : rate.stripTrailingZeros().toPlainString();
    }

    private static OffsetDateTime kst(Instant instant) {
        return instant == null ? null
                : instant.truncatedTo(ChronoUnit.SECONDS).atZone(TimeConfig.BUSINESS_ZONE).toOffsetDateTime();
    }

    /** 커서: 마지막 항목의 (created_at 마이크로초, id) */
    private String encode(ImportBatchRepository.ImportRow last) {
        String json = jsonMapper.writeValueAsString(Map.of("k", List.of(last.createdAt().toString(), last.id())));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private CursorKey decode(String cursor) {
        try {
            JsonNode k = jsonMapper.readTree(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8))
                    .get("k");
            if (k == null || !k.isArray() || k.size() != 2 || !k.get(1).isIntegralNumber()) {
                throw new IllegalArgumentException("bad cursor");
            }
            return new CursorKey(Instant.parse(k.get(0).asString()), k.get(1).asLong());
        } catch (RuntimeException e) {
            throw ApiException.invalid(FieldErrorDetail.of("cursor", "invalid cursor", InputErrorKind.FORMAT,
                    InputErrorMessages.cursor()));
        }
    }
}
