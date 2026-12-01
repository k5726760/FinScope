package com.soloproject.backend.analysis.anomaly;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

/**
 * 이상 지출 알림 저장 (SCHEMA §9, SPEC §3.C, P5 5-5 K9). 결과 저장 트랜잭션 안에서만 부른다(잠금 순서 ④).
 * 5-6(프로필 최초 등록 때 범위 안 알림 확인)에서도 같은 INSERT를 쓸 수 있도록 업무 판단 없이 저장만 한다.
 * <ul>
 *   <li>중복은 부분 유니크 인덱스 {@code uq_alert_anomaly_tx (transaction_id) WHERE alert_type = 'ANOMALY_DETECTED'}가 막는다:
 *       {@code ON CONFLICT (transaction_id) WHERE alert_type = 'ANOMALY_DETECTED' DO NOTHING}. 재시도·재판정에도 거래당 1건.</li>
 *   <li>메시지에는 거래 설명(description)을 넣지 않는다: 고정 문구 + 카테고리 + 금액. 화면은 거래 id로 원문을 보여 준다.</li>
 *   <li>{@code alert_date}는 이상 지출의 거래일(KST 날짜), {@code created_at}은 앱 Clock.</li>
 * </ul>
 */
@Component
public class AnomalyAlertWriter {

    /** {@code alerts.message VARCHAR(255)}: PostgreSQL은 문자(code point) 수로 센다 */
    public static final int MESSAGE_MAX = 255;
    static final String ALERT_TYPE = "ANOMALY_DETECTED";

    private final JdbcTemplate jdbc;
    private final JsonMapper jsonMapper;

    public AnomalyAlertWriter(JdbcTemplate jdbc, JsonMapper jsonMapper) {
        this.jdbc = jdbc;
        this.jsonMapper = jsonMapper;
    }

    /** 알림에 쓰는 값 (거래 설명 없음) */
    public record Alert(long userId, long transactionId, LocalDate transactedOn, String category, long amountKrw,
                        BigDecimal anomalyScore) {
    }

    /** 메시지: "이상 지출이 감지되었습니다: {category} {amount}원" (최대 255자, code point 단위로 자름) */
    public static String message(String category, long amountKrw) {
        String text = "이상 지출이 감지되었습니다: " + category + " " + String.format("%,d", amountKrw) + "원";
        if (text.codePointCount(0, text.length()) <= MESSAGE_MAX) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, MESSAGE_MAX));   // 서로게이트 쌍을 가르지 않는다
    }

    /** @return 새로 만든 건수 (이미 있으면 0) */
    public int insert(Alert a, Instant now) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("transaction_id", a.transactionId());
        payload.put("transacted_on", a.transactedOn().toString());
        payload.put("category", a.category());
        payload.put("amount_krw", a.amountKrw());
        payload.put("anomaly_score", a.anomalyScore() == null ? null : a.anomalyScore().toPlainString());
        return jdbc.update("""
                INSERT INTO alerts (user_id, transaction_id, alert_type, alert_date, message, payload, created_at)
                VALUES (?, ?, 'ANOMALY_DETECTED', ?, ?, ?::jsonb, ?)
                ON CONFLICT (transaction_id) WHERE alert_type = 'ANOMALY_DETECTED' DO NOTHING
                """, a.userId(), a.transactionId(), Date.valueOf(a.transactedOn()), message(a.category(), a.amountKrw()),
                jsonMapper.writeValueAsString(payload), Timestamp.from(now.truncatedTo(ChronoUnit.MICROS)));
    }
}
