package com.soloproject.backend.maintenance;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import com.soloproject.backend.account.profile.image.ProfileImageOrphanCleaner;
import com.soloproject.backend.importbatch.ImportFileCleaner;
import com.soloproject.backend.recovery.DeadEventRecoverySweep;

/**
 * 유지보수 작업 자동 실행 (P5 5-8 M13). {@code app.maintenance.enabled=true}일 때만 빈이 만들어진다(base·local·test 모두 false).
 * <ul>
 *   <li>스케줄러 스레드(기존 풀 4개)는 작업을 전용 실행기(작업자 1, 큐 {@code queueCapacity})에 넘기기만 하고 돌아온다.
 *       relay·CSV 워커의 스레드를 오래 쓰지 않는다. 유지보수 작업은 HTTP를 부르지 않는다.</li>
 *   <li>작업 종류마다 실행 중 표시(같은 JVM 안에서만 유효)가 있어 큐에서 기다리거나 실행 중이면 같은 작업을 다시 넣지 않는다.
 *       넣기 실패(큐 포화·종료)면 표시를 되돌리고, 작업이 끝나면(예외 포함) 표시를 지운다. 다중 인스턴스 정합성은 DB 잠금·PK·
 *       조건부 UPDATE·멱등 작업으로 지킨다.</li>
 *   <li>cron은 Asia/Seoul. 놓친 실행을 다시 재생하지 않는다(각 작업이 현재 상태로 판단한다). 작업 한 번은 처리 상한과 시간 예산
 *       ({@code maxRunDuration})을 넘지 않는다.</li>
 * </ul>
 */
public class MaintenanceScheduler implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MaintenanceScheduler.class);
    static final String ZONE = "Asia/Seoul";

    private final MaintenanceProperties props;
    private final ThreadPoolTaskExecutor executor;
    private final DeadEventRecoverySweep sweep;
    private final ForecastSafetyBatch safety;
    private final IdempotencyCleanupJob idempotency;
    private final ImportFileCleaner uploads;
    private final OutboxRetentionJob published;
    private final SnapshotRetentionJob snapshots;
    /** PX X2. null이면 계정 토큰 정리 일정을 건너뛴다(기존 생성자 호환) */
    private final AccountTokenCleanupJob accountTokens;
    /**
     * PY Y2. null이면 프로필 사진 고아 정리 일정을 건너뛴다(기존 생성자 호환). {@code MaintenanceConfig}는 전용 스위치
     * {@code app.profile-image.cleanup.enabled}가 꺼져 있으면 null을 넘긴다
     */
    private final ProfileImageOrphanCleaner profileImages;
    private final int profileImageMaxFiles;
    private final Map<String, AtomicBoolean> running = new ConcurrentHashMap<>();

    public MaintenanceScheduler(MaintenanceProperties props, ThreadPoolTaskExecutor executor,
                                DeadEventRecoverySweep sweep, ForecastSafetyBatch safety,
                                IdempotencyCleanupJob idempotency, ImportFileCleaner uploads,
                                OutboxRetentionJob published, SnapshotRetentionJob snapshots) {
        this(props, executor, sweep, safety, idempotency, uploads, published, snapshots, null);
    }

    public MaintenanceScheduler(MaintenanceProperties props, ThreadPoolTaskExecutor executor,
                                DeadEventRecoverySweep sweep, ForecastSafetyBatch safety,
                                IdempotencyCleanupJob idempotency, ImportFileCleaner uploads,
                                OutboxRetentionJob published, SnapshotRetentionJob snapshots,
                                AccountTokenCleanupJob accountTokens) {
        this(props, executor, sweep, safety, idempotency, uploads, published, snapshots, accountTokens, null, 0);
    }

    public MaintenanceScheduler(MaintenanceProperties props, ThreadPoolTaskExecutor executor,
                                DeadEventRecoverySweep sweep, ForecastSafetyBatch safety,
                                IdempotencyCleanupJob idempotency, ImportFileCleaner uploads,
                                OutboxRetentionJob published, SnapshotRetentionJob snapshots,
                                AccountTokenCleanupJob accountTokens, ProfileImageOrphanCleaner profileImages,
                                int profileImageMaxFiles) {
        this.props = props;
        this.executor = executor;
        this.sweep = sweep;
        this.safety = safety;
        this.idempotency = idempotency;
        this.uploads = uploads;
        this.published = published;
        this.snapshots = snapshots;
        this.accountTokens = accountTokens;
        this.profileImages = profileImages;
        this.profileImageMaxFiles = profileImageMaxFiles;
    }

    @Scheduled(fixedDelayString = "${app.maintenance.recovery.interval:10m}")
    public void recovery() {
        submit("recovery", t -> sweep.runOnce(props.recovery().discover(), props.recovery().start(),
                props.recovery().await(), t));
    }

    @Scheduled(cron = "0 0 4 * * *", zone = ZONE)
    public void safetyBatch() {
        submit("safety", t -> safety.runOnce(new ForecastSafetyBatch.Limits(props.safety().inspect(),
                props.safety().create(), props.safety().page()), props.safety().backfillUsers(), t));
    }

    @Scheduled(cron = "0 0 * * * *", zone = ZONE)
    public void idempotency() {
        submit("idempotency", t -> idempotency.runOnce(props.idempotency().batchSize(), props.idempotency().maxBatches(),
                t));
    }

    @Scheduled(cron = "0 30 3 * * *", zone = ZONE)
    public void uploads() {
        submit("uploads", t -> uploads.purge(props.uploads().maxFiles()));
    }

    @Scheduled(cron = "0 30 4 * * *", zone = ZONE)
    public void snapshots() {
        submit("snapshots", t -> snapshots.runOnce(props.snapshots().users(), t));
    }

    @Scheduled(cron = "0 45 4 * * *", zone = ZONE)
    public void published() {
        submit("published", t -> published.runOnce(props.published().retention(), props.published().batchSize(),
                props.published().maxBatches(), t));
    }

    /** PX X2: 매시 15분 KST 계정 토큰 정리 (유지보수 스위치를 따른다, 기본 꺼짐) */
    @Scheduled(cron = "0 15 * * * *", zone = ZONE)
    public void accountTokens() {
        if (accountTokens == null) {
            return;
        }
        submit("accountTokens", t -> accountTokens.runOnce(props.accountTokens().batchSize(),
                props.accountTokens().maxBatches(), t));
    }

    /**
     * PY Y2: 03:40 KST 프로필 사진 고아 정리. 유지보수 스위치와 전용 스위치 {@code app.profile-image.cleanup.enabled}가 둘 다
     * 켜져 있을 때만 실행한다(둘 다 기본 꺼짐. 개발·MANUAL 자동 실행은 별도 승인). 전용 스위치가 꺼져 있으면 일정은 등록되지만
     * 아무것도 넣지 않는다. 시간 예산 안에서 한 번 실행하며, 검사 상한은 {@code app.profile-image.cleanup-max-files}다.
     */
    @Scheduled(cron = "0 40 3 * * *", zone = ZONE)
    public void profileImages() {
        if (profileImages == null) {
            return;
        }
        submit("profileImages", t -> profileImages.purge(profileImageMaxFiles));
    }

    @FunctionalInterface
    interface Job {
        void run(BooleanSupplier timeLeft);
    }

    /** @return 실제로 넣었으면 true (이미 대기·실행 중이거나 큐가 가득 차면 false) */
    boolean submit(String name, Job job) {
        AtomicBoolean flag = running.computeIfAbsent(name, k -> new AtomicBoolean());
        if (!flag.compareAndSet(false, true)) {
            log.info("maintenance job still queued or running name={}", name);
            return false;
        }
        try {
            executor.execute(() -> {
                long deadline = System.nanoTime() + props.maxRunDuration().toNanos();
                long start = System.nanoTime();
                try {
                    job.run(() -> System.nanoTime() < deadline);
                } catch (RuntimeException e) {
                    log.warn("maintenance job failed name={} type={}", name, e.getClass().getSimpleName());
                } finally {
                    flag.set(false);
                    log.info("maintenance job finished name={} ms={}", name, (System.nanoTime() - start) / 1_000_000);
                }
            });
            return true;
        } catch (TaskRejectedException e) {
            flag.set(false);   // 큐 포화·종료: 다음 일정에서 다시 시도
            log.warn("maintenance job rejected name={}", name);
            return false;
        }
    }

    /** 테스트용 */
    boolean isRunning(String name) {
        AtomicBoolean f = running.get(name);
        return f != null && f.get();
    }

    @Override
    public void close() {
        executor.shutdown();
    }
}
