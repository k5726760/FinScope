package com.soloproject.backend.analysis.forecast;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * P6-6 측정 전용 JDBC 계측 (테스트 코드만, 운영 의존성 없음). 컨텍스트의 {@code dataSource} 빈을 감싸 실제 JDBC 실행 경계에서
 * 문장 실행·트랜잭션 제어 호출을 기록한다. JdbcTemplate·JPA(Hibernate) 모두 같은 DataSource를 쓰므로 함께 잡힌다.
 * <ul>
 *   <li>{@link #on}이 true일 때만 기록한다(픽스처·측정용 SQL은 꺼 둔 상태에서 실행).</li>
 *   <li>PreparedStatement의 {@code set*} 호출을 그대로 저장해 같은 SQL·같은 파라미터로 EXPLAIN을 다시 실행할 수 있게 한다.</li>
 *   <li>이 설정을 {@code @Import}하는 측정 클래스의 컨텍스트에만 적용된다(다른 테스트 컨텍스트와 캐시를 공유하지 않는다).</li>
 * </ul>
 */
final class P6SqlRecorder {

    enum Kind { EXECUTE, SET_AUTOCOMMIT_FALSE, COMMIT, ROLLBACK, SET_READ_ONLY, SET_ISOLATION }

    /** set* 호출 하나 (재실행용) */
    record Param(Method method, Object[] args) {
    }

    record Event(String thread, Kind kind, String sql, List<Param> params) {
    }

    static volatile boolean on;
    static final List<Event> EVENTS = new CopyOnWriteArrayList<>();

    private P6SqlRecorder() {
    }

    static void start() {
        EVENTS.clear();
        on = true;
    }

    static List<Event> stop() {
        on = false;
        return new ArrayList<>(EVENTS);
    }

    /** 같은 SQL·파라미터로 다시 실행할 PreparedStatement를 만든다 (EXPLAIN 접두어 등) */
    static PreparedStatement replay(Connection c, String prefix, Event e) throws SQLException {
        PreparedStatement ps = c.prepareStatement(prefix + e.sql());
        for (Param p : e.params()) {
            try {
                p.method().invoke(ps, p.args());
            } catch (IllegalAccessException | InvocationTargetException ex) {
                throw new SQLException("replay failed", ex);
            }
        }
        return ps;
    }

    private static void record(Kind kind, String sql, List<Param> params) {
        if (on) {
            EVENTS.add(new Event(Thread.currentThread().getName(), kind, sql, params));
        }
    }

    static Connection wrap(Connection target) {
        return (Connection) Proxy.newProxyInstance(P6SqlRecorder.class.getClassLoader(), new Class<?>[] {Connection.class},
                new ConnectionHandler(target));
    }

    private record ConnectionHandler(Connection target) implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method m, Object[] args) throws Throwable {
            switch (m.getName()) {
                case "commit" -> record(Kind.COMMIT, null, List.of());
                case "rollback" -> {
                    if (args == null || args.length == 0) {
                        record(Kind.ROLLBACK, null, List.of());
                    }
                }
                case "setAutoCommit" -> {
                    if (Boolean.FALSE.equals(args[0])) {
                        record(Kind.SET_AUTOCOMMIT_FALSE, null, List.of());
                    }
                }
                case "setReadOnly" -> {
                    if (Boolean.TRUE.equals(args[0])) {
                        record(Kind.SET_READ_ONLY, null, List.of());
                    }
                }
                case "setTransactionIsolation" -> record(Kind.SET_ISOLATION, String.valueOf(args[0]), List.of());
                default -> { }
            }
            Object r = call(target, m, args);
            if (r instanceof PreparedStatement ps && m.getName().equals("prepareStatement")) {
                return Proxy.newProxyInstance(P6SqlRecorder.class.getClassLoader(), new Class<?>[] {PreparedStatement.class},
                        new PreparedHandler(ps, (String) args[0], new ArrayList<>()));
            }
            if (r instanceof Statement st && m.getName().equals("createStatement")) {
                return Proxy.newProxyInstance(P6SqlRecorder.class.getClassLoader(), new Class<?>[] {Statement.class},
                        new StatementHandler(st));
            }
            return r;
        }
    }

    private record PreparedHandler(PreparedStatement target, String sql, List<Param> params) implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method m, Object[] args) throws Throwable {
            String n = m.getName();
            if (n.startsWith("set") && args != null && args.length >= 2 && args[0] instanceof Integer) {
                params.add(new Param(m, args.clone()));
            } else if (n.equals("clearParameters")) {
                params.clear();
            } else if (n.startsWith("execute") && (args == null || args.length == 0)) {
                record(Kind.EXECUTE, sql, List.copyOf(params));
            }
            return call(target, m, args);
        }
    }

    private record StatementHandler(Statement target) implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method m, Object[] args) throws Throwable {
            if (m.getName().startsWith("execute") && args != null && args.length >= 1 && args[0] instanceof String s) {
                record(Kind.EXECUTE, s, List.of());
            }
            return call(target, m, args);
        }
    }

    private static Object call(Object target, Method m, Object[] args) throws Throwable {
        try {
            return m.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    /** 실행된 문장을 SQL 첫 줄 기준으로 센다 (보고용) */
    static Map<String, Integer> summarize(List<Event> events) {
        Map<String, Integer> m = new TreeMap<>();
        for (Event e : events) {
            String key = e.kind() == Kind.EXECUTE ? "SQL " + e.sql().replaceAll("\\s+", " ").trim() : e.kind().name();
            if (key.length() > 140) {
                key = key.substring(0, 140) + "…";
            }
            m.merge(key, 1, Integer::sum);
        }
        return m;
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        @Bean
        static BeanPostProcessor p6SqlRecorderDataSourceWrapper() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (bean instanceof DataSource ds && "dataSource".equals(name)) {
                        return new DelegatingDataSource(ds) {
                            @Override
                            public Connection getConnection() throws SQLException {
                                return wrap(super.getConnection());
                            }

                            @Override
                            public Connection getConnection(String u, String p) throws SQLException {
                                return wrap(super.getConnection(u, p));
                            }
                        };
                    }
                    return bean;
                }
            };
        }
    }
}
