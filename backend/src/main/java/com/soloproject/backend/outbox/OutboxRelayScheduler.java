package com.soloproject.backend.outbox;

import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * relay 자동 실행 (K6). {@code app.outbox.relay.enabled=true}일 때만 빈이 만들어진다(base·local·test 모두 false).
 * <ul>
 *   <li>스케줄러 스레드는 작업을 넘기기만 하고 바로 돌아온다. 실제 처리는 전용 실행기(workers개 스레드, 대기 큐 없음)에서 한다.
 *       그래서 CSV ImportWorker 등 다른 {@code @Scheduled} 작업과 스케줄러 스레드를 오래 나눠 쓰지 않는다.</li>
 *   <li>작업자 칸마다 실행 중 표시가 있어 앞 polling이 끝나지 않았으면 다시 넣지 않는다. 활성 작업자는 workers개를 넘지 않는다.</li>
 *   <li>선점은 작업자 스레드 안({@link OutboxRelay#runOnce})에서 처리 직전에 한다. 넘기기 전에 선점하지 않는다.</li>
 * </ul>
 */
public class OutboxRelayScheduler implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayScheduler.class);

    private final Runnable work;
    private final TaskExecutor executor;
    private final AtomicBoolean[] running;

    public OutboxRelayScheduler(Runnable work, TaskExecutor executor, int workers) {
        this.work = work;
        this.executor = executor;
        this.running = new AtomicBoolean[workers];
        for (int i = 0; i < workers; i++) {
            running[i] = new AtomicBoolean();
        }
    }

    /**
     * 자동 polling. 첫 실행 지연 {@code app.outbox.relay.initial-delay}의 기본값 0s는 이 속성을 두기 전과 같다(컨텍스트 시작 직후 첫 실행).
     * 운영·local 설정에는 이 키가 없다. 테스트 컨텍스트만 1h로 두어 시작 직후 자동 tick이 테스트의 DB 초기화(TRUNCATE)와
     * 겹치지 않게 한다(2026-12-08 P6-7d 40P01 개선 A안, 설계 §17.18).
     */
    @Scheduled(fixedDelayString = "${app.outbox.relay.poll-interval:5s}",
            initialDelayString = "${app.outbox.relay.initial-delay:0s}")
    public void tick() {
        submitIdleWorkers();
    }

    /** 쉬고 있는 작업자 칸에만 polling 작업을 넣는다. 넣은 수를 돌려준다 */
    public int submitIdleWorkers() {
        int submitted = 0;
        for (AtomicBoolean slot : running) {
            if (!slot.compareAndSet(false, true)) {
                continue;   // 앞 polling이 아직 실행 중
            }
            try {
                executor.execute(() -> {
                    try {
                        work.run();
                    } catch (RuntimeException e) {
                        log.warn("outbox relay tick failed type={}", e.getClass().getSimpleName());
                    } finally {
                        slot.set(false);
                    }
                });
                submitted++;
            } catch (TaskRejectedException e) {
                slot.set(false);   // 큐에 쌓지 않는다. 다음 polling에서 다시 시도
            }
        }
        return submitted;
    }

    /** 앱 종료: 새 작업을 받지 않고, 실행 중인 polling을 shutdownTimeout까지 기다린 뒤 남은 작업을 인터럽트한다 */
    @Override
    public void close() {
        if (executor instanceof org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor pool) {
            pool.shutdown();
        }
    }

    /** 실행 중인 작업자 수 (테스트·모니터용) */
    public int activeWorkers() {
        int n = 0;
        for (AtomicBoolean slot : running) {
            if (slot.get()) {
                n++;
            }
        }
        return n;
    }
}
