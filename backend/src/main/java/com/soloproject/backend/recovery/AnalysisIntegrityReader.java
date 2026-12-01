package com.soloproject.backend.recovery;

import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 사용자 분석 정합성 판단 (P5 5-8 N3·M6). ForecastProvider·안전 배치·알림 보강이 모두 이 한 곳의 SQL을 쓴다.
 * 호출자의 트랜잭션(한 읽기 시점) 안에서 부른다. 쓰기·잠금이 없다.
 * <h2>정의</h2>
 * <ul>
 *   <li><b>미발견 DEAD</b>: DEAD 이벤트 중 복구 행에 연결되지 않은 것. 연결 = 자기가 root인 행이 있거나, payload
 *       {@code _relay.recovery}의 root 행이 있고 (현재 실패 이벤트가 자기이거나, 자기가 그 행의 활성 이벤트가 아니면서
 *       행의 attempt가 자기 attempt보다 큼: 활성 이벤트가 죽은 것은 처리될 때까지 연결되지 않은 것으로 본다).
 *       계보 JSON이 손상돼도(잘못된 UUID·숫자) 문장이 실패하지 않고 "연결 안 됨"으로 남는다(텍스트 비교, 형식 검사 후 변환).</li>
 *   <li><b>analysisUnresolved</b>: 현재 단계가 CLASSIFY·ANOMALY이고 WAITING·IN_PROGRESS·MANUAL·EXHAUSTED인 복구 행, 또는
 *       CLASSIFY·ANOMALY 미발견 DEAD. 최초 root 단계가 아니라 <b>지금 실패·진행 중인 단계</b>를 본다(후속 ANOMALY 실패 포함).
 *       AWAITING_FORECAST·COMPLETED(과거에 복구된 DEAD)는 해당하지 않는다.</li>
 *   <li><b>forecastRefreshFailed</b>: 현재 단계가 FORECAST이고 WAITING·MANUAL·EXHAUSTED인 행, 후속 확인 요청을 모두 쓴
 *       AWAITING_FORECAST 행, 또는 FORECAST 미발견 DEAD. 세 데이터 버전이 같아도 FORECAST 갱신이 실패했을 수 있다.</li>
 *   <li><b>forecastRecoveryOpen</b>: 현재 단계가 FORECAST인 미완료 행(COMPLETED 제외 전부) 또는 FORECAST 미발견 DEAD.
 *       안전 배치가 같은 실패 업무를 새로 만들어 복구 한도를 우회하지 않게 하는 조건.</li>
 * </ul>
 */
@Component
public class AnalysisIntegrityReader {

    public record State(boolean analysisUnresolved, boolean forecastRefreshFailed, boolean forecastRecoveryOpen) {
        public static final State OK = new State(false, false, false);
    }

    /** 미발견 DEAD 조건 ({@code d}는 outbox_events 별칭). 다른 SQL에서도 같은 정의를 쓴다 */
    public static final String UNLINKED_DEAD = """
            d.status = 'DEAD'
            AND NOT EXISTS (SELECT 1 FROM outbox_recoveries r0 WHERE r0.root_event_id = d.event_id)
            AND NOT EXISTS (SELECT 1 FROM outbox_recoveries r1
                             WHERE r1.user_id = d.user_id
                               AND r1.root_event_id::text = d.payload -> '_relay' -> 'recovery' ->> 'root_dead_event_id'
                               AND (r1.current_dead_event_id = d.event_id
                                    OR (r1.active_event_id IS DISTINCT FROM d.event_id
                                        AND (CASE WHEN (d.payload -> '_relay' -> 'recovery' ->> 'attempt') ~ '^[0-9]{1,2}$'
                                                  THEN (d.payload -> '_relay' -> 'recovery' ->> 'attempt')::int END)
                                            < r1.attempt)))""";

    private final JdbcTemplate jdbc;

    public AnalysisIntegrityReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    static final String ANALYSIS_TYPES = "('ClassificationRequested', 'AnomalyCheckRequested')";

    public State state(long userId) {
        String sql = String.join("\n",
                "SELECT",
                "  EXISTS (SELECT 1 FROM outbox_recoveries r WHERE r.user_id = ?",
                "           AND r.status IN ('WAITING', 'IN_PROGRESS', 'MANUAL', 'EXHAUSTED')",
                "           AND r.current_stage IN " + ANALYSIS_TYPES + ")",
                "  OR EXISTS (SELECT 1 FROM outbox_events d WHERE d.user_id = ? AND d.event_type IN " + ANALYSIS_TYPES,
                "             AND " + UNLINKED_DEAD + "),",
                "  EXISTS (SELECT 1 FROM outbox_recoveries r WHERE r.user_id = ? AND r.current_stage = 'ForecastRequested'",
                "           AND (r.status IN ('WAITING', 'MANUAL', 'EXHAUSTED')",
                "                OR (r.status = 'AWAITING_FORECAST' AND r.forecast_requests >= 2)))",
                "  OR EXISTS (SELECT 1 FROM outbox_events d WHERE d.user_id = ? AND d.event_type = 'ForecastRequested'",
                "             AND " + UNLINKED_DEAD + "),",
                "  EXISTS (SELECT 1 FROM outbox_recoveries r WHERE r.user_id = ? AND r.current_stage = 'ForecastRequested'",
                "           AND r.status <> 'COMPLETED')",
                "  OR EXISTS (SELECT 1 FROM outbox_events d WHERE d.user_id = ? AND d.event_type = 'ForecastRequested'",
                "             AND " + UNLINKED_DEAD + ")");
        List<State> s = jdbc.query(sql,
                (rs, n) -> new State(rs.getBoolean(1), rs.getBoolean(2), rs.getBoolean(3)),
                userId, userId, userId, userId, userId, userId);
        return s.getFirst();
    }
}
