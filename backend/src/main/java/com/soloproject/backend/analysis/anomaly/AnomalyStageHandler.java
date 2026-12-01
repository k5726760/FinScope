package com.soloproject.backend.analysis.anomaly;

import java.time.Clock;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionResponse;
import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.outbox.ClaimedEvent;
import com.soloproject.backend.outbox.OutboxErrorCode;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.StageFailure;
import com.soloproject.backend.outbox.StageHandler;
import com.soloproject.backend.outbox.StageOutcome;

/**
 * ANOMALY 단계 처리기 ({@code AnomalyCheckRequested}, SPEC §3.0·§3.C, P5 5-5). relay 계약(5-3)을 그대로 쓴다.
 * <ul>
 *   <li>prepare (읽기 전용 REPEATABLE READ): 원장·판정 버전, 페이로드 해석, 대상·pool 선정, n(t)·BASELINE_TOO_LARGE, 분할.</li>
 *   <li>call (트랜잭션 밖): 분할 요청을 차례로 {@link AnalyticsClient#detectAnomalies} 호출, 사이사이 선점 연장. 응답 계약 검사에
 *       더해 {@code sample_size}가 n(t)와 같은지 확인한다(다르면 즉시 DEAD, K7). 결과는 메모리에만 두고, 하나라도 실패하면
 *       아무것도 저장하지 않는다.</li>
 *   <li>apply (저장 트랜잭션): {@link AnomalyWriter}.</li>
 * </ul>
 * 대상이 없으면 HTTP를 보내지 않고 다음 단계 이벤트만 기록한다. 로그에는 건수·시간만 남긴다(거래 설명 없음).
 */
@Component
public class AnomalyStageHandler implements StageHandler<AnomalyInput, AnomalyResults> {

    private static final Logger log = LoggerFactory.getLogger(AnomalyStageHandler.class);
    static final String SAMPLE_MISMATCH = "ANOMALY_SAMPLE_MISMATCH";

    private final AnomalyInputReader reader;
    private final AnomalyWriter writer;
    private final AnalyticsClient client;
    private final AnomalyBatcher batcher;
    private final Clock clock;

    public AnomalyStageHandler(AnomalyInputReader reader, AnomalyWriter writer, AnalyticsClient client,
                               AnomalyConfig.Limits limits, Clock clock) {
        this.reader = reader;
        this.writer = writer;
        this.client = client;
        this.batcher = new AnomalyBatcher(limits);
        this.clock = clock;
    }

    @Override
    public OutboxEventType type() {
        return OutboxEventType.AnomalyCheckRequested;
    }

    @Override
    public AnomalyInput prepare(ClaimedEvent event) {
        long start = System.nanoTime();
        AnomalyInputReader.Parsed parsed;
        try {
            parsed = reader.parse(event.payload());
        } catch (AnomalyInputReader.InvalidPayloadException e) {
            throw new StageFailure(OutboxErrorCode.PAYLOAD_INVALID, "ANOMALY " + e.getMessage());   // 고정 규칙 문구만 (K3)
        }
        long[] versions = reader.versions(event.userId());
        AnomalyInputReader.Selection sel = reader.select(event.userId(), parsed.source());
        // 이상 판정은 거래일 기준이라 as_of_date와 무관하다 (SPEC §3.0). 계약상 필수라 오늘(KST)을 넣는다
        LocalDate asOf = LocalDate.now(clock.withZone(TimeConfig.BUSINESS_ZONE));
        AnomalyBatcher.Batches b;
        try {
            b = batcher.split(sel.targets(), sel.pool(), asOf, versions[0], () -> UUID.randomUUID().toString());
        } catch (AnomalyBatcher.TooLargeException e) {
            throw new StageFailure(OutboxErrorCode.INPUT_TOO_LARGE, "ANOMALY_TARGET");
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        AnomalyInput.Stats stats = new AnomalyInput.Stats(sel.targets().size(), sel.pool().size(), b.tooLarge().size(),
                b.requests().size(), b.maxTargets(), b.maxBaseline(), b.maxWork(), b.totalWork(), ms);
        log.info("anomaly prepared eventId={} targets={} pool={} tooLarge={} requests={} maxTargets={} maxBaseline={} "
                        + "maxWork={} ms={}", event.eventId(), stats.targetCount(), stats.poolCount(),
                stats.tooLargeCount(), stats.requestCount(), stats.maxTargetsPerRequest(),
                stats.maxBaselinePerRequest(), stats.maxWorkPerRequest(), ms);
        return new AnomalyInput(event.userId(), versions[0], versions[1], asOf, sel.targets(), b.sampleSizes(),
                b.tooLarge(), b.requests(), parsed.source(), stats);
    }

    @Override
    public AnomalyResults call(ClaimedEvent event, AnomalyInput input, Lease lease) {
        long start = System.nanoTime();
        Map<Long, AnomalyDetectionResponse.Result> byId = new HashMap<>();
        String version = null;
        List<AnomalyDetectionRequest> requests = input.requests();
        for (int i = 0; i < requests.size(); i++) {
            if (i > 0) {
                lease.extend();
            }
            AnomalyDetectionResponse r = client.detectAnomalies(requests.get(i));
            version = r.analyticsVersion();
            for (AnomalyDetectionResponse.Result res : r.results()) {
                Integer expected = input.sampleSizes().get(res.transactionId());
                if (expected == null || expected != res.sampleSize()) {
                    // 요청에 기준 분포가 빠졌거나 계산 규칙이 어긋났다: 다시 해도 같으므로 즉시 DEAD (K7)
                    throw new StageFailure(OutboxErrorCode.CONTRACT_VIOLATION, SAMPLE_MISMATCH);
                }
                if (byId.putIfAbsent(res.transactionId(), res) != null) {
                    throw new IllegalStateException("a target was judged twice across requests");
                }
            }
        }
        for (AnomalyInput.Row t : input.targets()) {
            if (!input.tooLarge().contains(t.id()) && !byId.containsKey(t.id())) {
                throw new IllegalStateException("a target is missing from the anomaly results");
            }
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        log.info("anomaly called eventId={} requests={} results={} ms={}", event.eventId(), requests.size(),
                byId.size(), ms);
        return new AnomalyResults(version, byId, requests.size(), ms);
    }

    @Override
    public StageOutcome apply(ClaimedEvent event, AnomalyInput input, AnomalyResults result) {
        return writer.apply(event, input, result);
    }
}
