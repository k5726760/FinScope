package com.soloproject.backend.alert;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import com.soloproject.backend.alert.dto.AlertPayloadView;
import com.soloproject.backend.alert.dto.AlertView;
import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.profile.domain.BudgetBasis;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 저장된 알림 행 → 공개 DTO (API §6, P6-0 ⑦). 저장 payload를 유형별로 검사하고 허용된 공개 필드만 옮긴다.
 * <ul>
 *   <li>필수 키가 없거나 타입이 틀리면 {@link StoredAlertException}(문제 키 이름만, 값 없음). 없는 값을 0이나 null로 바꾸지 않는다.</li>
 *   <li>{@code anomaly_score}는 키가 있어야 하고 값은 10진수 문자열 또는 정상적인 null이다(저장 문자열을 다시 반올림하지 않는다).</li>
 *   <li>{@code transactionDeleted}: 거래가 연결된 알림은 같은 사용자의 그 거래 {@code deleted_at IS NOT NULL}, 거래가 연결되지 않은
 *       예산 초과 알림은 null. 이상 지출 알림에 거래가 없거나(연결 없음·JOIN 실패) 예산 알림에 거래가 연결된 행은 정상 생성 경로
 *       (두 writer)에서 생기지 않는 저장 데이터 오류로 보고 같은 예외로 처리한다(P6-5 해석, 보고함).</li>
 *   <li>2026-12-03 P6-7d 개선 WU-D: 이상 지출 payload에 저장 {@code category}(선택 키, 없거나 null이면 null, 문자열이 아니면 같은 예외)를,
 *       응답에 {@code transactionState}(DELETED &gt; REFUNDED &gt; ACTIVE, 예산 알림 null)를 더한다. 저장 message·payload는 바꾸지 않고
 *       message를 해석하지 않는다. 현재 거래의 카테고리·{@code is_anomaly}는 읽지 않는다.</li>
 * </ul>
 */
@Component
public class AlertViewMapper {

    static final String ANOMALY = "ANOMALY_DETECTED";
    static final String DAILY_BUDGET = "DAILY_BUDGET_EXCEEDED";
    private static final Pattern DECIMAL = Pattern.compile("-?\\d+(\\.\\d+)?");

    private final JsonMapper jsonMapper;

    public AlertViewMapper(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
    }

    public AlertView toView(AlertRepository.AlertRow r) {
        AlertPayloadView payload;
        Boolean transactionDeleted;
        String transactionState;
        switch (r.alertType()) {
            case ANOMALY -> {
                if (r.transactionId() == null || !r.linkedTransactionFound()) {
                    throw new StoredAlertException(r.id(), r.alertType(), "transaction_id");
                }
                JsonNode p = payloadObject(r);
                payload = new AlertPayloadView.Anomaly(requiredLong(r, p, "amount_krw"), score(r, p), category(r, p));
                transactionDeleted = r.linkedTransactionDeleted();
                transactionState = transactionState(r);
            }
            case DAILY_BUDGET -> {
                if (r.transactionId() != null) {
                    throw new StoredAlertException(r.id(), r.alertType(), "transaction_id");
                }
                JsonNode p = payloadObject(r);
                payload = new AlertPayloadView.DailyBudget(requiredLong(r, p, "spent"), requiredLong(r, p, "budget"),
                        requiredLong(r, p, "over"), budgetBasis(r, p));
                transactionDeleted = null;
                transactionState = null;
            }
            default -> throw new StoredAlertException(r.id(), "UNKNOWN", "alert_type");
        }
        return new AlertView(r.id(), r.alertType(), r.alertDate(), r.message(), r.transactionId(), payload,
                transactionDeleted, transactionState, r.read(), kst(r));
    }

    private JsonNode payloadObject(AlertRepository.AlertRow r) {
        if (r.payloadJson() == null) {
            throw new StoredAlertException(r.id(), r.alertType(), "payload");
        }
        JsonNode p;
        try {
            p = jsonMapper.readTree(r.payloadJson());
        } catch (RuntimeException e) {
            throw new StoredAlertException(r.id(), r.alertType(), "payload");
        }
        if (p == null || !p.isObject()) {
            throw new StoredAlertException(r.id(), r.alertType(), "payload");
        }
        return p;
    }

    /** 예산 산정 근거 (PX X12): 키가 없는 기존 알림은 CONFIRMED, 있으면 알려진 이름만 (그 밖은 저장 데이터 오류) */
    private static String budgetBasis(AlertRepository.AlertRow r, JsonNode p) {
        JsonNode v = p.get("budget_basis");
        if (v == null) {
            return BudgetBasis.CONFIRMED.name();
        }
        if (v.isString()) {
            for (BudgetBasis b : BudgetBasis.values()) {
                if (b.name().equals(v.asString())) {
                    return b.name();
                }
            }
        }
        throw new StoredAlertException(r.id(), r.alertType(), "budget_basis");
    }

    private static long requiredLong(AlertRepository.AlertRow r, JsonNode p, String key) {
        JsonNode v = p.get(key);
        if (v == null || !v.isIntegralNumber() || !v.canConvertToLong()) {
            throw new StoredAlertException(r.id(), r.alertType(), key);
        }
        return v.asLong();
    }

    private static String score(AlertRepository.AlertRow r, JsonNode p) {
        JsonNode v = p.get("anomaly_score");
        if (v == null) {
            throw new StoredAlertException(r.id(), r.alertType(), "anomaly_score");
        }
        if (v.isNull()) {
            return null;
        }
        if (!v.isString() || !DECIMAL.matcher(v.asString()).matches()) {
            throw new StoredAlertException(r.id(), r.alertType(), "anomaly_score");
        }
        return v.asString();
    }

    /** 선택 키: 없거나 null이면 null, 문자열이면 그대로(코드를 바꾸거나 검사하지 않는다), 그 밖 타입은 저장 데이터 오류 */
    private static String category(AlertRepository.AlertRow r, JsonNode p) {
        JsonNode v = p.get("category");
        if (v == null || v.isNull()) {
            return null;
        }
        if (!v.isString()) {
            throw new StoredAlertException(r.id(), r.alertType(), "category");
        }
        return v.asString();
    }

    /** 연결 거래의 현재 상태: DELETED &gt; REFUNDED &gt; ACTIVE (WU-D). 연결 확인은 호출 전에 끝났다 */
    static String transactionState(AlertRepository.AlertRow r) {
        if (r.linkedTransactionDeleted()) {
            return "DELETED";
        }
        return r.linkedTransactionRefunded() ? "REFUNDED" : "ACTIVE";
    }

    private static OffsetDateTime kst(AlertRepository.AlertRow r) {
        return r.createdAt().truncatedTo(ChronoUnit.SECONDS).atZone(TimeConfig.BUSINESS_ZONE).toOffsetDateTime();
    }

    /** 저장 데이터 오류. 메시지에는 알림 id·유형·문제 키 이름만 넣는다(값·payload 원문 금지) */
    public static final class StoredAlertException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final long alertId;
        private final String alertType;
        private final String key;

        StoredAlertException(long alertId, String alertType, String key) {
            super("stored alert data error: id=" + alertId + " type=" + alertType + " key=" + key, null, false, false);
            this.alertId = alertId;
            this.alertType = alertType;
            this.key = key;
        }

        public long alertId() {
            return alertId;
        }

        public String alertType() {
            return alertType;
        }

        public String key() {
            return key;
        }
    }
}
