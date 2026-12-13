package com.soloproject.backend.maintenance;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 점검 상태 캐시 (SPEC §10.7 Q4, PX X9 E8). 인스턴스(JVM)마다 하나이고 주입받은 {@link Clock}으로 시각을 잰다.
 * <ul>
 *   <li>캐시는 (정상 조회값, 마지막 정상 조회 시각)이다. 마지막 정상 조회 후 3초 미만이면 DB를 조회하지 않는다(TTL 3초).</li>
 *   <li>3초 이상이면 DB를 조회한다. 성공하면 캐시를 갱신하고, 실패하면 마지막 정상 조회 후 30초 이하일 때만 그 값을 쓰고 30초를 넘거나
 *       정상 조회값이 없으면 {@link ServiceMode#UNKNOWN}이다. 조회 실패·행 없음은 마지막 정상 조회 시각을 갱신하지 않는다.</li>
 *   <li>행이 없으면 조회 실패와 같다(운영 코드는 행을 만들지 않는다, E4).</li>
 *   <li>정상 조회 시각은 <b>조회 시작</b> 시각이다. 더 높은 version, 같은 version이면 더 늦은 시각의 값만 남긴다: 커밋 전에 시작해 늦게 끝난 조회가
 *       커밋 직후 넣은 새 값을 덮거나 시각을 뒤로 돌리지 못한다.</li>
 *   <li>TTL이 지난 뒤 동시에 온 요청은 진행 중인 조회 하나를 함께 기다린다(중복 조회 없음). 다음 시도는 그 조회가 끝난 뒤의 요청부터다.</li>
 *   <li>조회 문장에는 쿼리 타임아웃 1초를 건다(이 캐시 전용 JdbcTemplate, 전역 DataSource 설정은 그대로). 연결 획득 대기·네트워크 지연은 이 값에
 *       포함되지 않으므로 요청 전체 지연이 1초 이내라는 보장은 아니다.</li>
 *   <li>조회는 호출한 쪽의 트랜잭션과 분리한다(NOT_SUPPORTED): 운영 요약처럼 읽기 트랜잭션 안에서 불려도 조회 실패가 그 트랜잭션을 망치지 않는다.</li>
 *   <li>같은 인스턴스의 점검 모드 변경은 커밋된 뒤에만 그 값을 커밋 직후 시각의 정상 조회값으로 넣는다(롤백되면 넣지 않는다). 다른 인스턴스·비상 해제
 *       명령(별도 프로세스)의 변경은 정상적인 DB 접근에서 TTL(3초) 안에 반영된다.</li>
 * </ul>
 */
@Component
public class ServiceModeCache {

    static final Duration TTL = Duration.ofSeconds(3);
    static final Duration STALE_LIMIT = Duration.ofSeconds(30);
    static final int QUERY_TIMEOUT_SECONDS = 1;

    private static final Logger log = LoggerFactory.getLogger(ServiceModeCache.class);

    /** 조회 방법 (단위 테스트에서 바꿀 수 있게 분리) */
    @FunctionalInterface
    interface Lookup {
        Optional<ServiceModeRow> find();
    }

    record Entry(ServiceModeRow row, Instant checkedAt) {
    }

    private final Lookup lookup;
    private final Clock clock;
    private final AtomicReference<Entry> entry = new AtomicReference<>();
    private final AtomicReference<CompletableFuture<Void>> inFlight = new AtomicReference<>();

    @Autowired
    public ServiceModeCache(DataSource dataSource, PlatformTransactionManager transactionManager, Clock clock) {
        this(databaseLookup(dataSource, transactionManager), clock);
    }

    ServiceModeCache(Lookup lookup, Clock clock) {
        this.lookup = lookup;
        this.clock = clock;
    }

    private static Lookup databaseLookup(DataSource dataSource, PlatformTransactionManager transactionManager) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        ServiceModeRepository repository = new ServiceModeRepository(jdbc);
        TransactionTemplate outside = new TransactionTemplate(transactionManager);
        outside.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        outside.setReadOnly(true);
        return () -> outside.execute(status -> repository.find());
    }

    /** 현재 판정. TTL 안이면 DB를 조회하지 않는다 */
    public ServiceModeStatus current() {
        Entry e = entry.get();
        if (e != null && Duration.between(e.checkedAt(), clock.instant()).compareTo(TTL) < 0) {
            return normal(e);
        }
        refreshOnce();
        return evaluate(entry.get(), clock.instant());
    }

    /**
     * 같은 인스턴스의 점검 모드 변경: 현재 트랜잭션이 <b>커밋된 뒤에만</b> 커밋된 값을 넣는다. 트랜잭션 밖에서 부르면 설계 오류.
     */
    void offerAfterCommit(ServiceModeRow committed) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("offerAfterCommit must be called inside a transaction");
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                offer(committed, clock.instant());
            }
        });
    }

    /** 정상 조회값을 넣는다. 더 높은 version, 같은 version이면 더 늦은 시각만 남긴다 */
    void offer(ServiceModeRow row, Instant checkedAt) {
        entry.accumulateAndGet(new Entry(row, checkedAt), ServiceModeCache::newer);
    }

    /** 테스트 격리용: 정상 조회값을 비운다(테스트 소스의 접근 도우미만 부른다) */
    void clear() {
        entry.set(null);
    }

    static Entry newer(Entry current, Entry candidate) {
        if (current == null) {
            return candidate;
        }
        if (candidate.row().version() != current.row().version()) {
            return candidate.row().version() > current.row().version() ? candidate : current;
        }
        return candidate.checkedAt().isAfter(current.checkedAt()) ? candidate : current;
    }

    private void refreshOnce() {
        CompletableFuture<Void> mine = new CompletableFuture<>();
        CompletableFuture<Void> running = inFlight.compareAndExchange(null, mine);
        if (running != null) {
            running.join();   // 진행 중인 조회 하나를 함께 기다린다 (항상 정상 완료된다)
            return;
        }
        try {
            Instant started = clock.instant();
            Optional<ServiceModeRow> row = lookup.find();
            if (row.isPresent()) {
                offer(row.get(), started);
            } else {
                log.warn("Service mode lookup found no row (treated as lookup failure)");
            }
        } catch (RuntimeException e) {
            // 원인 메시지에는 SQL·값이 있을 수 있다: 예외 타입만 남긴다 (AGENTS §5)
            log.warn("Service mode lookup failed type={}", e.getClass().getName());
        } finally {
            inFlight.set(null);
            mine.complete(null);
        }
    }

    static ServiceModeStatus evaluate(Entry e, Instant now) {
        if (e == null) {
            return new ServiceModeStatus(ServiceMode.UNKNOWN, null, null);
        }
        if (Duration.between(e.checkedAt(), now).compareTo(STALE_LIMIT) > 0) {
            return new ServiceModeStatus(ServiceMode.UNKNOWN, null, e.checkedAt());
        }
        return normal(e);
    }

    private static ServiceModeStatus normal(Entry e) {
        return new ServiceModeStatus(e.row().enabled() ? ServiceMode.ON : ServiceMode.OFF, e.row(), e.checkedAt());
    }
}
