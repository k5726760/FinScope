package com.soloproject.backend.importbatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 적재 워커 자동 실행 (D4). {@code app.import.worker.enabled=false}(test 프로필)이면 빈을 만들지 않는다.
 * 여러 인스턴스가 동시에 돌아도 선점(FOR UPDATE SKIP LOCKED + claim_token)으로 같은 import를 중복 적재하지 않는다.
 * 파일 정리({@link ImportFileCleaner})의 자동 실행 주기는 P5에서 정한다.
 */
@Component
@ConditionalOnProperty(name = "app.import.worker.enabled", havingValue = "true")
public class ImportWorkerScheduler {

    private static final Logger log = LoggerFactory.getLogger(ImportWorkerScheduler.class);

    private final ImportWorker worker;

    public ImportWorkerScheduler(ImportWorker worker) {
        this.worker = worker;
    }

    @Scheduled(fixedDelayString = "${app.import.worker.poll-interval:2s}")
    public void run() {
        try {
            worker.drain();
        } catch (RuntimeException e) {
            log.warn("import worker tick failed type={}", e.getClass().getName());
        }
    }
}
