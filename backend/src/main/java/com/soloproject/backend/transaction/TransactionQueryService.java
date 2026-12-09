package com.soloproject.backend.transaction;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorMessages;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.ledger.domain.DescriptionNormalizer;
import com.soloproject.backend.transaction.dto.TransactionView;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 거래 목록 (API §1.6, §4.4): 커서 페이지네이션, 정렬 (transactedOn, id) 내림차순, limit + 1건을 읽어 hasNext 판단.
 * 커서 = 마지막 항목의 정렬 키 JSON {"k":["2019-09-22",797]}을 base64url로 인코딩한 값. 커서에는 필터가 없다.
 * 삭제된 수동 거래는 목록에 나오지 않는다. 모든 조회는 user_id 조건을 포함한다 (AGENTS §5).
 */
@Service
public class TransactionQueryService {

    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 100;

    public record Filter(LocalDate from, LocalDate to, String txType, String expenseType, String category,
                         Boolean isAnomaly, boolean includeExcluded, String q) {
    }

    @Schema(name = "TransactionPage", description = "커서 페이지")
    public record Page(List<TransactionView> items,
                       @Schema(description = "다음 페이지 커서(불투명 base64url). 마지막 페이지면 null", nullable = true) String nextCursor,
                       boolean hasNext) {
    }

    private record CursorKey(LocalDate transactedOn, long id) {
    }

    private final EntityManager em;
    private final JsonMapper jsonMapper;

    public TransactionQueryService(EntityManager em, JsonMapper jsonMapper) {
        this.em = em;
        this.jsonMapper = jsonMapper;
    }

    @Transactional(readOnly = true)
    public Page list(long userId, Filter filter, int limit, String cursor) {
        CursorKey after = cursor == null || cursor.isBlank() ? null : decode(cursor);

        StringBuilder jpql = new StringBuilder(
                "SELECT t FROM LedgerTransaction t WHERE t.userId = :userId AND t.deletedAt IS NULL");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("userId", userId);
        if (after != null) {
            jpql.append(" AND (t.transactedOn < :cDate OR (t.transactedOn = :cDate AND t.id < :cId))");
            params.put("cDate", after.transactedOn());
            params.put("cId", after.id());
        }
        if (filter.from() != null) {
            jpql.append(" AND t.transactedOn >= :from");
            params.put("from", filter.from());
        }
        if (filter.to() != null) {
            jpql.append(" AND t.transactedOn <= :to");
            params.put("to", filter.to());
        }
        if (filter.txType() != null) {
            jpql.append(" AND t.txType = :txType");
            params.put("txType", filter.txType());
        }
        if (filter.expenseType() != null) {
            jpql.append(" AND t.expenseType = :expenseType");
            params.put("expenseType", filter.expenseType());
        }
        if (filter.category() != null) {
            jpql.append(" AND t.category = :category");
            params.put("category", filter.category());
        }
        if (filter.isAnomaly() != null) {
            jpql.append(" AND t.anomaly = :anomaly");
            params.put("anomaly", filter.isAnomaly());
        }
        if (!filter.includeExcluded()) {
            jpql.append(" AND t.excluded = FALSE");
        }
        // q는 저장값과 같은 규칙으로 정규화한 뒤 앞부분 일치. 정규화 결과가 비면(기호만 입력) 필터를 적용하지 않는다.
        String normalizedQ = filter.q() == null ? "" : DescriptionNormalizer.normalize(filter.q());
        if (!normalizedQ.isEmpty()) {
            jpql.append(" AND t.normalizedDescription LIKE :q ESCAPE '!'");
            params.put("q", escapeLike(normalizedQ) + "%");
        }
        jpql.append(" ORDER BY t.transactedOn DESC, t.id DESC");

        TypedQuery<LedgerTransaction> query = em.createQuery(jpql.toString(), LedgerTransaction.class);
        params.forEach(query::setParameter);
        List<LedgerTransaction> rows = query.setMaxResults(limit + 1).getResultList();

        boolean hasNext = rows.size() > limit;
        List<LedgerTransaction> page = hasNext ? rows.subList(0, limit) : rows;
        String next = hasNext ? encode(page.get(page.size() - 1)) : null;
        return new Page(page.stream().map(TransactionView::from).toList(), next, hasNext);
    }

    private String encode(LedgerTransaction last) {
        String json = jsonMapper.writeValueAsString(Map.of("k", List.of(last.getTransactedOn().toString(), last.getId())));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private CursorKey decode(String cursor) {
        try {
            JsonNode k = jsonMapper.readTree(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8))
                    .get("k");
            if (k == null || !k.isArray() || k.size() != 2 || !k.get(1).isIntegralNumber()) {
                throw new IllegalArgumentException("bad cursor");
            }
            return new CursorKey(LocalDate.parse(k.get(0).asString()), k.get(1).asLong());
        } catch (RuntimeException e) {
            throw ApiException.invalid(FieldErrorDetail.of("cursor", "invalid cursor", InputErrorKind.FORMAT,
                    InputErrorMessages.cursor()));
        }
    }

    private static String escapeLike(String s) {
        return s.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }
}
