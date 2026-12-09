package com.soloproject.backend.analysis.forecast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * P6-7a 테스트 전용: Analytics HTTP 요청이 WireMock에 도착한 순간(보낸 쪽은 응답을 기다리며 막혀 있음)에 관찰한다.
 * <ul>
 *   <li>실제 송신 스레드: JVM의 모든 스레드 스택에서 {@code HttpAnalyticsClient.send}를 실행 중인 스레드를 찾는다(호출자 추정이 아님).
 *       그 스택에 Spring 트랜잭션 경계 프레임(선언적 {@code TransactionInterceptor}·{@code TransactionAspectSupport},
 *       프로그래밍 {@code TransactionTemplate.execute})이 있는지 본다. Spring 트랜잭션은 스레드에 묶이므로 경계 프레임이 없으면
 *       그 스레드에서 열린 Spring 트랜잭션이 없다.</li>
 *   <li>JDK HttpClient 내부 스레드(실제 소켓 입출력)는 이름만 기록한다(Spring 트랜잭션이 묶일 수 없는 스레드).</li>
 *   <li>DB: 같은 계정의 다른 세션 중 트랜잭션이 열려 있는 세션({@code xact_start IS NOT NULL})과 그 상태.</li>
 *   <li>{@link P6SqlRecorder}가 켜져 있으면 그 순간까지의 기록 수(전후 순서 표시)를 남긴다.</li>
 * </ul>
 */
final class AnalyticsSendProbe {

    private static final List<String> TX_FRAMES = List.of(
            "org.springframework.transaction.interceptor.TransactionInterceptor",
            "org.springframework.transaction.interceptor.TransactionAspectSupport",
            "org.springframework.transaction.support.TransactionTemplate");

    /** 보낸 스레드 하나 */
    record Sender(String thread, boolean transactionFrame, boolean forecastProvider, boolean outboxRelay,
                  boolean jdbcFrame) {
    }

    /** 요청 하나를 받은 순간의 관찰 */
    record Observation(int call, List<Sender> senders, List<String> jdkHttpThreads, List<Map<String, Object>> openTx,
                       int recorderIndex, long nanoTime) {
    }

    private AnalyticsSendProbe() {
    }

    static Observation observe(int call, JdbcTemplate jdbc) {
        long t = System.nanoTime();
        int index = P6SqlRecorder.EVENTS.size();
        List<Sender> senders = new ArrayList<>();
        List<String> jdk = new ArrayList<>();
        for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
            StackTraceElement[] st = e.getValue();
            boolean sending = Arrays.stream(st).anyMatch(f -> f.getClassName().endsWith(".HttpAnalyticsClient")
                    && f.getMethodName().equals("send"));
            if (sending) {
                senders.add(new Sender(e.getKey().getName(),
                        Arrays.stream(st).anyMatch(f -> TX_FRAMES.stream().anyMatch(x -> f.getClassName().equals(x))),
                        Arrays.stream(st).anyMatch(f -> f.getClassName().endsWith(".ForecastProvider")),
                        Arrays.stream(st).anyMatch(f -> f.getClassName().endsWith(".OutboxRelay")),
                        Arrays.stream(st).anyMatch(f -> f.getClassName().startsWith("org.postgresql")
                                || f.getClassName().startsWith("com.zaxxer.hikari"))));
            } else if (e.getKey().getName().startsWith("HttpClient-")) {
                jdk.add(e.getKey().getName());
            }
        }
        List<Map<String, Object>> open = jdbc.queryForList("""
                SELECT pid, state, backend_type FROM pg_stat_activity
                 WHERE datname = current_database() AND usename = current_user AND pid <> pg_backend_pid()
                   AND xact_start IS NOT NULL""");
        return new Observation(call, List.copyOf(senders), List.copyOf(jdk), open, index, t);
    }
}
