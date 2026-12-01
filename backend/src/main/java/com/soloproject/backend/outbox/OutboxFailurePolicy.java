package com.soloproject.backend.outbox;

import java.sql.SQLException;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

import org.springframework.dao.DataAccessException;

import com.soloproject.backend.analytics.client.AnalyticsException;

/**
 * 처리 실패를 outbox 상태 전환으로 바꾸는 순수 정책 (P5 Q4·Q5·N5·K5·K11). DB·Spring 없이 단위 테스트한다.
 * <ul>
 *   <li>일반 실패: retry_count +1, n번째 실패 후 {@code min(base × 2^(n−1), max)} 뒤 재시도, n = maxFailures면 DEAD.</li>
 *   <li>즉시 DEAD: {@link OutboxErrorCode#permanent()} 코드. retry_count +1 (감사용). 단 {@code VERSION_MISMATCH_LIMIT}은
 *       장애가 아니라 재예약 한도 초과라서 retry_count를 그대로 둔다 (D2).</li>
 *   <li>서킷 차단(HTTP 0회): 실패가 아니다. retry_count 그대로 {@code circuitOpenDelay + 지터(0~jitter)} 뒤로 반납.</li>
 *   <li>실제 HTTP 실패 후 서킷 차단(HTTP ≥ 1회): 마지막 실제 실패의 코드로 일반 실패 1회. 대기는 백오프와 서킷 대기 중 긴 쪽.</li>
 * </ul>
 * {@code last_error}에는 고정 코드와 정제한 메타데이터만 넣는다: 원본 예외 메시지·Python message·본문·토큰을 넣지 않는다.
 */
public class OutboxFailurePolicy {

    /** {@code outbox_events.last_error VARCHAR(500)} */
    public static final int LAST_ERROR_MAX = 500;
    private static final Pattern META_UNSAFE = Pattern.compile("[^A-Za-z0-9 _.$\\[\\]/<>=:-]");
    private static final Pattern SQLSTATE = Pattern.compile("^[0-9A-Z]{5}$");
    private static final Pattern SIMPLE_NAME = Pattern.compile("^[A-Za-z0-9_$]{1,80}$");

    /** 실패를 어떻게 기록할지 */
    public sealed interface Decision permits Fail, Release {
    }

    /** 실패 1회. {@code minimumDelay}는 서킷 차단이 겹칠 때 백오프보다 짧아지지 않게 하는 하한 */
    public record Fail(OutboxErrorCode code, String lastError, Duration minimumDelay) implements Decision {
    }

    /** 실패가 아닌 반납 (서킷 차단, HTTP 0회) */
    public record Release(String lastError, Duration delay) implements Decision {
    }

    /** 실패를 기록한 뒤의 상태 */
    public record Next(int retryCount, boolean dead, Duration delay, String lastError) {
    }

    private final OutboxProperties properties;
    private final LongSupplier jitterMillis;

    public OutboxFailurePolicy(OutboxProperties properties) {
        this(properties, () -> ThreadLocalRandom.current().nextLong(properties.circuitOpenJitter().toMillis() + 1));
    }

    /** @param jitterMillis 0 이상 circuitOpenJitter 이하 값을 주는 함수 (테스트에서 고정) */
    public OutboxFailurePolicy(OutboxProperties properties, LongSupplier jitterMillis) {
        this.properties = properties;
        this.jitterMillis = jitterMillis;
    }

    // ================================================================== 예외 → 결정

    public Decision classify(Throwable failure) {
        if (failure instanceof StageFailure f) {
            return fail(f.code(), f.detail(), Duration.ZERO);
        }
        if (failure instanceof AnalyticsException.CircuitOpen open) {
            if (open.httpAttempts() == 0) {
                return new Release(OutboxErrorCode.CIRCUIT_OPEN.name(), circuitDelay());
            }
            AnalyticsException.Unavailable last = open.lastFailure();
            if (last == null) {
                return fail(OutboxErrorCode.UNEXPECTED_ERROR, "CIRCUIT_OPEN", circuitDelay());
            }
            return fail(code(last), join(statusMeta(last), "CIRCUIT_OPEN"), circuitDelay());
        }
        if (failure instanceof AnalyticsException.Unavailable u) {
            return fail(code(u), statusMeta(u), Duration.ZERO);
        }
        if (failure instanceof AnalyticsException.Rejected r) {
            return switch (r.kind()) {
                case INVALID_REQUEST -> fail(OutboxErrorCode.INVALID_REQUEST, Integer.toString(r.httpStatus()), Duration.ZERO);
                case UNAUTHORIZED -> fail(OutboxErrorCode.UNAUTHORIZED, Integer.toString(r.httpStatus()), Duration.ZERO);
                // 예측 422는 처리기가 Skipped로 바꿔야 한다. 처리기를 빠져나왔다면 처리 누락이라 성공으로 보지 않는다
                default -> fail(OutboxErrorCode.UNEXPECTED_ERROR, "UNHANDLED_" + r.kind(), Duration.ZERO);
            };
        }
        if (failure instanceof AnalyticsException.ContractViolation v) {
            // 위반 규칙은 파서가 만든 고정 문구 + 필드 경로다(응답 값은 들어 있지 않음). 그래도 정제한다
            return fail(OutboxErrorCode.CONTRACT_VIOLATION, v.violation(), Duration.ZERO);
        }
        if (failure instanceof AnalyticsException.Usage usage) {
            OutboxErrorCode c = switch (usage.reason()) {
                case NOT_CONFIGURED -> OutboxErrorCode.USAGE_NOT_CONFIGURED;
                case TRANSACTION_ACTIVE -> OutboxErrorCode.USAGE_TRANSACTION_ACTIVE;
                case INVALID_REQUEST_ID -> OutboxErrorCode.USAGE_INVALID_REQUEST_ID;
                case REQUEST_LIMIT_EXCEEDED -> OutboxErrorCode.USAGE_REQUEST_LIMIT;
            };
            return fail(c, null, Duration.ZERO);
        }
        String sqlState = sqlState(failure);
        if (sqlState != null || failure instanceof DataAccessException) {
            return fail(OutboxErrorCode.DB_ERROR, sqlState, Duration.ZERO);
        }
        String name = failure.getClass().getSimpleName();
        return fail(OutboxErrorCode.UNEXPECTED_ERROR, SIMPLE_NAME.matcher(name).matches() ? name : null, Duration.ZERO);
    }

    // ================================================================== 결정 → 다음 상태

    /** @param currentRetryCount 실패를 기록하기 전의 retry_count */
    public Next next(Fail fail, int currentRetryCount) {
        if (fail.code() == OutboxErrorCode.VERSION_MISMATCH_LIMIT) {
            // 버전 불일치는 장애가 아니다: 재예약 한도(_relay.reschedule_count)로만 세고 retry_count는 그대로 DEAD (D2)
            return new Next(currentRetryCount, true, Duration.ZERO, fail.lastError());
        }
        int n = currentRetryCount + 1;
        boolean dead = fail.code().permanent() || n >= properties.maxFailures();
        Duration delay = dead ? Duration.ZERO : max(backoff(n), fail.minimumDelay());
        return new Next(n, dead, delay, fail.lastError());
    }

    /** n번째 실패(n ≥ 1) 뒤 대기: min(base × 2^(n−1), max) */
    public Duration backoff(int n) {
        if (n < 1) {
            throw new IllegalArgumentException("n must be >= 1");
        }
        Duration max = properties.backoffMax();
        Duration d = properties.backoffBase();
        for (int i = 1; i < n; i++) {
            d = d.multipliedBy(2);
            if (d.compareTo(max) >= 0) {
                return max;
            }
        }
        return min(d, max);
    }

    /** 서킷 차단 반납 대기: circuitOpenDelay + 지터 [0, circuitOpenJitter] */
    public Duration circuitDelay() {
        long jitter = jitterMillis.getAsLong();
        long maxJitter = properties.circuitOpenJitter().toMillis();
        if (jitter < 0 || jitter > maxJitter) {
            throw new IllegalStateException("jitter out of range");
        }
        return properties.circuitOpenDelay().plusMillis(jitter);
    }

    // ================================================================== last_error

    /** {@code CODE} 또는 {@code CODE:정제한 메타데이터}, 최대 500자 */
    public static String lastError(OutboxErrorCode code, String meta) {
        if (meta == null || meta.isBlank()) {
            return code.name();
        }
        String safe = META_UNSAFE.matcher(meta).replaceAll("?");
        String full = code.name() + ":" + safe;
        return full.length() <= LAST_ERROR_MAX ? full : full.substring(0, LAST_ERROR_MAX);
    }

    private static Fail fail(OutboxErrorCode code, String meta, Duration minimumDelay) {
        return new Fail(code, lastError(code, meta), minimumDelay);
    }

    private static OutboxErrorCode code(AnalyticsException.Unavailable u) {
        return switch (u.kind()) {
            case CONNECTION_FAILURE -> OutboxErrorCode.CONNECTION_FAILURE;
            case TIMEOUT -> OutboxErrorCode.TIMEOUT;
            default -> OutboxErrorCode.SERVER_ERROR;
        };
    }

    private static String statusMeta(AnalyticsException.Unavailable u) {
        return u.httpStatus() == null ? null : Integer.toString(u.httpStatus());
    }

    private static String join(String a, String b) {
        return a == null ? b : a + ":" + b;
    }

    private static String sqlState(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                String s = sql.getSQLState().toUpperCase(Locale.ROOT);
                return SQLSTATE.matcher(s).matches() ? s : null;
            }
        }
        return null;
    }

    private static Duration max(Duration a, Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }
}
