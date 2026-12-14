package com.soloproject.backend.analysis.forecast;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import com.soloproject.backend.profile.domain.BudgetBasis;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

/**
 * 일일 예산 초과 알림 저장 (SCHEMA §9, SPEC §3.F, P5 5-6 F9). FORECAST 저장 트랜잭션 안에서만 부른다(잠금 순서 ④).
 * 업무 판단 없이 저장만 한다. 같은 사용자·날짜는 {@code uq_alert_budget_daily}
 * ({@code UNIQUE (user_id, alert_date) WHERE alert_type = 'DAILY_BUDGET_EXCEEDED'})로 하루 1건.
 * 메시지는 고정 문구 + 날짜·금액이며 거래 설명은 넣지 않는다. {@code transaction_id}는 NULL, {@code created_at}은 앱 Clock.
 * <p>PX X12: payload에 예산 산정 근거 {@code budget_basis}({@link BudgetBasis} 이름)를 함께 저장한다. 키가 없는 기존 알림은 읽을 때
 * {@code CONFIRMED}로 본다(기존 알림을 다시 쓰지 않는다).
 */
@Component
public class BudgetAlertWriter {

    public static final int MESSAGE_MAX = 255;

    private final JdbcTemplate jdbc;
    private final JsonMapper jsonMapper;

    public BudgetAlertWriter(JdbcTemplate jdbc, JsonMapper jsonMapper) {
        this.jdbc = jdbc;
        this.jsonMapper = jsonMapper;
    }

    /** "일일 예산을 초과했습니다: {date} 지출 {spent}원, 예산 {budget}원" (최대 약 80자) */
    public static String message(LocalDate date, long spent, long budget) {
        return "일일 예산을 초과했습니다: " + date + " 지출 " + String.format("%,d", spent) + "원, 예산 "
                + String.format("%,d", budget) + "원";
    }

    /** 확정 소득 기준 예산 알림 (X11까지의 형태, {@link BudgetBasis#CONFIRMED}). @return 새로 만든 건수 */
    public int insert(long userId, LocalDate date, long spent, long budget, Instant now) {
        return insert(userId, date, spent, budget, BudgetBasis.CONFIRMED, now);
    }

    /** @return 새로 만든 건수 (그날 이미 있으면 0) */
    public int insert(long userId, LocalDate date, long spent, long budget, BudgetBasis basis, Instant now) {
        Objects.requireNonNull(basis, "basis");
        if (spent <= budget || budget <= 0) {
            throw new IllegalArgumentException("budget alert needs budget > 0 and spent > budget");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("spent", spent);
        payload.put("budget", budget);
        payload.put("over", spent - budget);
        payload.put("budget_basis", basis.name());
        return jdbc.update("""
                INSERT INTO alerts (user_id, transaction_id, alert_type, alert_date, message, payload, created_at)
                VALUES (?, NULL, 'DAILY_BUDGET_EXCEEDED', ?, ?, ?::jsonb, ?)
                ON CONFLICT (user_id, alert_date) WHERE alert_type = 'DAILY_BUDGET_EXCEEDED' DO NOTHING
                """, userId, Date.valueOf(date), message(date, spent, budget), jsonMapper.writeValueAsString(payload),
                Timestamp.from(now.truncatedTo(ChronoUnit.MICROS)));
    }
}
