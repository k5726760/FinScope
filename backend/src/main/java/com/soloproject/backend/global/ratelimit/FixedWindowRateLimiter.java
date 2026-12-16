package com.soloproject.backend.global.ratelimit;

import java.time.Clock;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 메모리 고정 창 요청 제한기 (PX X2, SPEC §10.3 Q2·U1, PLAN PX E.7.1). Redis·DB 테이블 없음. 재시작하면 초기화되고 인스턴스마다 따로 센다.
 * <h2>창과 카운트</h2>
 * 창 시작 = 주입받은 {@link Clock}의 epoch 밀리초를 창 길이 L로 내린 값({@code floor(now / L) × L}, L은 초 단위라 epoch 초 기준과 같다),
 * 창 끝 = 시작 + L(제외). 갱신은 {@link ConcurrentHashMap#compute} 안에서 원자적으로 한다: 저장된 창이 지났으면 새 창 1부터,
 * 한도 미만이면 +1 허용, 한도 이상이면 그대로 거부. 그래서 동시 요청도 한 창에서 한도를 넘겨 허용되지 않는다. 고정 창이라 창 경계 앞뒤로
 * 최대 2배까지 몰릴 수 있다(한계).
 * <h2>버킷 교체 방식</h2>
 * {@link Bucket}은 불변이고 {@code equals}를 재정의하지 않는다(식별 비교). 모든 변경은 같은 키의 {@code compute}·{@code computeIfPresent}
 * 안에서 새 객체로 교체한다. 만료 제거도 미리 읽은 스냅샷이 아니라 {@code computeIfPresent} 안에서 <b>그 순간의 값</b>을 보고 판단하므로,
 * 다른 요청이 이미 새 창으로 갱신한 버킷을 지우지 않는다. 함수 안에서 같은 맵의 다른 키를 건드리거나 재진입하지 않는다.
 * <h2>키 상한과 포화</h2>
 * <ul>
 *   <li>개별 키(IP·이메일·사용자, 모든 KEYED 정책 합산)는 최대 {@link #MAX_KEYS}개. 키 수는 {@link AtomicInteger}로 따로 센다.</li>
 *   <li>새 키는 {@code compute}의 "키 없음" 분기 안에서만 CAS로 1 예약한다(상한 미만일 때만). 같은 키를 동시에 만들려는 요청은 compute가
 *       하나씩 처리하므로 예약은 한 번이다. 예약 뒤 생성이 예외로 끝나면 {@code finally}에서 되돌린다.</li>
 *   <li>만료 키는 {@code computeIfPresent}가 실제로 지웠을 때만 1 감소한다(중복 차감 없음).</li>
 *   <li>예약에 실패하면 만료 키를 정리하고 한 번 더 시도한다(동시에 여러 요청이 포화되면 정리는 한 스레드만). 그래도 실패하면 새 키를 만들지
 *       않고 그 정책의 overflow 버킷(고정 5개, PY Y2부터 6개, 같은 한도·창)으로 센다. 이미 등록된 키는 포화 중에도 자기 카운트로 제한된다.</li>
 *   <li>엔드포인트 전체 버킷 6개와 overflow 버킷 6개(PY Y2 전 5개)는 기동 때 만드는 고정 항목이며 상한 밖이고 지우지 않는다(전체 최대 10,000 + 12).</li>
 *   <li>한계: 포화 중에는 같은 overflow 버킷을 쓰는 새 정상 사용자도 함께 제한될 수 있다.</li>
 * </ul>
 * 운영 코드에는 외부에서 상태를 초기화하는 공개 API가 없다(테스트는 같은 패키지의 테스트 소스 도우미로만 초기화한다).
 */
@Component
public class FixedWindowRateLimiter {

    public static final int MAX_KEYS = 10_000;

    /** 불변 버킷. equals·hashCode를 재정의하지 않는다(식별 비교로만 같다) */
    static final class Bucket {
        final long windowStart;
        final int count;

        Bucket(long windowStart, int count) {
            this.windowStart = windowStart;
            this.count = count;
        }
    }

    record Key(RateLimitPolicy policy, String key) {
        @Override
        public String toString() {   // 키 문자열(이메일·IP)을 로그로 내보내지 않는다
            return "Key[policy=" + policy + "]";
        }
    }

    private final Clock clock;
    private final int capacity;
    private final ConcurrentHashMap<Key, Bucket> keyed = new ConcurrentHashMap<>();
    private final AtomicInteger keyCount = new AtomicInteger();
    /** ENDPOINT_TOTAL 정책 → 전체 버킷, KEYED 정책 → overflow 버킷. 항목 수는 정책 수(PY Y2부터 12)로 고정 */
    private final ConcurrentHashMap<RateLimitPolicy, Bucket> fixed = new ConcurrentHashMap<>();
    private final AtomicBoolean purging = new AtomicBoolean();
    /** 테스트용: 새 키 예약 직후 생성 단계에서 실행(예외 주입) */
    private volatile Runnable beforeCreate = () -> { };

    @Autowired
    public FixedWindowRateLimiter(Clock clock) {
        this(clock, MAX_KEYS);
    }

    FixedWindowRateLimiter(Clock clock, int capacity) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be positive");
        }
        this.clock = Objects.requireNonNull(clock);
        this.capacity = capacity;
        resetFixedBuckets();
    }

    /**
     * 한 정책의 카운트 1을 시도한다. ENDPOINT_TOTAL 정책은 {@code key}가 null이어야 하고, KEYED 정책은 정규화된 키가 있어야 한다.
     * 허용이면 센 카운트의 예약을, 거부면 {@code Retry-After} 초를 돌려준다.
     */
    public RateLimitDecision tryAcquire(RateLimitPolicy policy, String key) {
        Objects.requireNonNull(policy, "policy");
        long now = clock.millis();
        if (policy.kind() == RateLimitPolicy.Kind.ENDPOINT_TOTAL) {
            if (key != null) {
                throw new IllegalArgumentException("endpoint total policies have no key");
            }
            return countFixed(policy, now, false);
        }
        if (key == null || key.isEmpty()) {
            throw new IllegalArgumentException("keyed policies need a key");
        }
        Key k = new Key(policy, key);
        RateLimitDecision d = acquireKeyed(k, now);
        if (d == null) {
            purgeOnSaturation(now);
            d = acquireKeyed(k, now);
        }
        return d != null ? d : countFixed(policy, now, true);
    }

    /**
     * 실패 횟수 한도의 예약 되돌림: 지금이 예약과 <b>같은 창</b>이고 그 버킷이 아직 그 창이면 1 줄인다. 창이 바뀌었으면 아무것도 하지 않는다.
     * 한 예약은 한 번만 되돌린다.
     *
     * @return 실제로 줄였으면 true
     */
    public boolean release(RateLimitReservation reservation) {
        if (reservation == null || !reservation.markReleased()) {
            return false;
        }
        RateLimitPolicy policy = reservation.policy();
        long now = clock.millis();
        if (windowStart(now, policy) != reservation.windowStart()) {
            return false;
        }
        boolean[] changed = new boolean[1];
        if (reservation.key() != null) {
            keyed.computeIfPresent(new Key(policy, reservation.key()), (k, b) -> decrement(b, reservation, changed));
        } else {
            fixed.computeIfPresent(policy, (p, b) -> decrement(b, reservation, changed));
        }
        return changed[0];
    }

    private static Bucket decrement(Bucket b, RateLimitReservation reservation, boolean[] changed) {
        if (b.windowStart == reservation.windowStart() && b.count > 0) {
            changed[0] = true;
            return new Bucket(b.windowStart, b.count - 1);
        }
        return b;
    }

    /** 창이 끝난 개별 키를 지운다(주기 정리·포화 때). 실제로 지운 수만큼만 키 수를 줄인다. DB를 쓰지 않는다 */
    public int purgeExpired() {
        return purgeExpired(clock.millis());
    }

    int purgeExpired(long now) {
        int[] removed = new int[1];
        for (Key k : keyed.keySet()) {
            keyed.computeIfPresent(k, (kk, b) -> {
                if (b.windowStart + kk.policy().windowMillis() <= now) {
                    keyCount.decrementAndGet();
                    removed[0]++;
                    return null;
                }
                return b;
            });
        }
        return removed[0];
    }

    private void purgeOnSaturation(long now) {
        if (purging.compareAndSet(false, true)) {
            try {
                purgeExpired(now);
            } finally {
                purging.set(false);
            }
        }
    }

    /** @return 판정. 새 키를 만들 자리가 없으면 null */
    private RateLimitDecision acquireKeyed(Key k, long now) {
        RateLimitPolicy policy = k.policy();
        long w = windowStart(now, policy);
        RateLimitDecision[] out = new RateLimitDecision[1];
        keyed.compute(k, (kk, b) -> {
            if (b != null) {
                Bucket next = step(b, policy, now, w, kk.key(), false, out);
                return next;
            }
            if (!reserveKeySlot()) {
                return null;   // 상한: 만들지 않는다(out은 null)
            }
            boolean created = false;
            try {
                beforeCreate.run();
                Bucket nb = new Bucket(w, 1);
                out[0] = RateLimitDecision.allow(new RateLimitReservation(policy, kk.key(), false, w));
                created = true;
                return nb;
            } finally {
                if (!created) {
                    keyCount.decrementAndGet();   // 생성 실패: 예약 복구
                }
            }
        });
        return out[0];
    }

    private RateLimitDecision countFixed(RateLimitPolicy policy, long now, boolean overflow) {
        long w = windowStart(now, policy);
        RateLimitDecision[] out = new RateLimitDecision[1];
        fixed.compute(policy, (p, b) -> step(b, p, now, w, null, overflow, out));
        return out[0];
    }

    private static Bucket step(Bucket b, RateLimitPolicy policy, long now, long w, String key, boolean overflow,
                               RateLimitDecision[] out) {
        if (b == null || b.windowStart != w) {   // 새 창(지난 창 또는 시계가 뒤로 간 경우)
            out[0] = RateLimitDecision.allow(new RateLimitReservation(policy, key, overflow, w));
            return new Bucket(w, 1);
        }
        if (b.count < policy.limit()) {
            out[0] = RateLimitDecision.allow(new RateLimitReservation(policy, key, overflow, w));
            return new Bucket(w, b.count + 1);
        }
        out[0] = RateLimitDecision.deny(retryAfterSeconds(now, w, policy));
        return b;
    }

    private boolean reserveKeySlot() {
        while (true) {
            int c = keyCount.get();
            if (c >= capacity) {
                return false;
            }
            if (keyCount.compareAndSet(c, c + 1)) {
                return true;
            }
        }
    }

    static long windowStart(long nowMillis, RateLimitPolicy policy) {
        long l = policy.windowMillis();
        return Math.floorDiv(nowMillis, l) * l;
    }

    /** 창 끝까지 남은 초(올림), 최소 1 */
    static long retryAfterSeconds(long nowMillis, long windowStart, RateLimitPolicy policy) {
        long remainingMillis = windowStart + policy.windowMillis() - nowMillis;
        long seconds = Math.floorDiv(remainingMillis + 999, 1000);
        return Math.max(1, seconds);
    }

    private void resetFixedBuckets() {
        Map<RateLimitPolicy, Bucket> initial = new EnumMap<>(RateLimitPolicy.class);
        for (RateLimitPolicy p : RateLimitPolicy.values()) {
            initial.put(p, new Bucket(Long.MIN_VALUE, 0));
        }
        fixed.putAll(initial);
    }

    // ------------------------------------------------------------------ 테스트 지원 (같은 패키지에서만)

    /** 테스트 격리용 초기화: 개별 키·키 수·고정 버킷 11개. 운영 코드에서 부르지 않는다 */
    void clear() {
        keyed.clear();
        keyCount.set(0);
        resetFixedBuckets();
    }

    void beforeCreate(Runnable hook) {
        this.beforeCreate = hook == null ? () -> { } : hook;
    }

    int trackedKeyCount() {
        return keyCount.get();
    }

    int keyedEntries() {
        return keyed.size();
    }

    int fixedEntries() {
        return fixed.size();
    }

    /** 현재 창 기준 카운트(창이 지났으면 0). 키가 null이면 고정 버킷 */
    int currentCount(RateLimitPolicy policy, String key) {
        long w = windowStart(clock.millis(), policy);
        Bucket b = key == null ? fixed.get(policy) : keyed.get(new Key(policy, key));
        return b == null || b.windowStart != w ? 0 : b.count;
    }

    boolean hasKey(RateLimitPolicy policy, String key) {
        return keyed.containsKey(new Key(policy, key));
    }
}
