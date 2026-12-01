package com.soloproject.backend.analysis.classify;

import java.time.Clock;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.soloproject.backend.analysis.classify.ClassificationInput.Row;
import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.dto.ClassificationRequest;
import com.soloproject.backend.analytics.client.dto.ClassificationResponse;
import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.outbox.ClaimedEvent;
import com.soloproject.backend.outbox.OutboxErrorCode;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.StageFailure;
import com.soloproject.backend.outbox.StageHandler;
import com.soloproject.backend.outbox.StageOutcome;

/**
 * CLASSIFY 단계 처리기 ({@code ClassificationRequested}, SPEC §3.0·§3.A, P5 5-4). relay 계약(5-3)을 그대로 쓴다.
 * <ul>
 *   <li>prepare (읽기 전용 REPEATABLE READ): ledger_version, 페이로드 해석, 대상·이력 선정, 분할 요청 생성.</li>
 *   <li>call (트랜잭션 밖): 분할 요청을 차례로 {@link AnalyticsClient#classify} 호출, 사이사이 선점 연장. 결과는 메모리에만 둔다.
 *       하나라도 실패하면 예외가 relay로 가고 아무것도 저장되지 않는다.</li>
 *   <li>apply (저장 트랜잭션): {@link ClassificationWriter}.</li>
 * </ul>
 * 대상이 없으면 HTTP를 보내지 않고 다음 단계 이벤트만 기록한다. 로그에는 건수·시간만 남긴다(거래 설명 없음).
 */
@Component
public class ClassificationStageHandler implements StageHandler<ClassificationInput, ClassificationResults> {

    private static final Logger log = LoggerFactory.getLogger(ClassificationStageHandler.class);

    private final ClassificationInputReader reader;
    private final ClassificationWriter writer;
    private final AnalyticsClient client;
    private final ClassificationBatcher batcher;
    private final Clock clock;

    public ClassificationStageHandler(ClassificationInputReader reader, ClassificationWriter writer,
                                      AnalyticsClient client, ClassificationConfig.Limits limits, Clock clock) {
        this.reader = reader;
        this.writer = writer;
        this.client = client;
        this.batcher = new ClassificationBatcher(limits);
        this.clock = clock;
    }

    @Override
    public OutboxEventType type() {
        return OutboxEventType.ClassificationRequested;
    }

    @Override
    public ClassificationInput prepare(ClaimedEvent event) {
        long start = System.nanoTime();
        ClassificationInputReader.Parsed parsed;
        try {
            parsed = reader.parse(event.payload());
        } catch (ClassificationInputReader.InvalidPayloadException e) {
            // 손상된 페이로드: 다시 해도 같으므로 즉시 DEAD (P5 K3). 메타데이터는 단계 이름 + 고정 규칙 문구만
            throw new StageFailure(OutboxErrorCode.PAYLOAD_INVALID, "CLASSIFY " + e.getMessage());
        }
        long ledger = reader.ledgerVersion(event.userId());
        ClassificationInputReader.Selection sel = reader.select(event.userId(), parsed);
        // 분류는 거래일 기준이라 as_of_date와 무관하다 (SPEC §3.0). 계약상 필수라 오늘(KST)을 넣는다
        LocalDate asOf = LocalDate.now(clock.withZone(TimeConfig.BUSINESS_ZONE));
        ClassificationBatcher.Batches batches;
        try {
            batches = batcher.split(sel.targets(), sel.pool(), asOf, ledger, () -> UUID.randomUUID().toString());
        } catch (ClassificationBatcher.TooLargeException e) {
            // 창 하나가 요청 한도보다 크다: 잘라내지 않고 즉시 DEAD (P5 K3)
            throw new StageFailure(OutboxErrorCode.INPUT_TOO_LARGE, "CLASSIFY_WINDOW");
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        ClassificationInput.Stats stats = new ClassificationInput.Stats(sel.targets().size(), sel.pool().size(),
                batches.bucketCount(), batches.requests().size(), batches.maxPool(), ms);
        log.info("classify prepared eventId={} targets={} pool={} buckets={} requests={} maxPool={} legacy={} ms={}",
                event.eventId(), stats.targetCount(), stats.poolCount(), stats.bucketCount(), stats.requestCount(),
                stats.maxPoolPerRequest(), parsed.source().legacy(), ms);
        return new ClassificationInput(event.userId(), ledger, asOf, sel.targets(), batches.requests(),
                parsed.source(), stats);
    }

    @Override
    public ClassificationResults call(ClaimedEvent event, ClassificationInput input, Lease lease) {
        long start = System.nanoTime();
        Map<Long, ClassificationResponse.Result> byId = new HashMap<>();
        String version = null;
        List<ClassificationRequest> requests = input.requests();
        for (int i = 0; i < requests.size(); i++) {
            if (i > 0) {
                lease.extend();
            }
            ClassificationResponse r = client.classify(requests.get(i));
            version = r.analyticsVersion();
            for (ClassificationResponse.Result res : r.results()) {
                if (byId.putIfAbsent(res.transactionId(), res) != null) {
                    throw new IllegalStateException("a target was classified twice across requests");
                }
            }
        }
        for (Row t : input.targets()) {
            if (!byId.containsKey(t.id())) {
                throw new IllegalStateException("a target is missing from the classification results");
            }
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        log.info("classify called eventId={} requests={} results={} ms={}", event.eventId(), requests.size(),
                byId.size(), ms);
        return new ClassificationResults(version, byId, requests.size(), ms);
    }

    @Override
    public StageOutcome apply(ClaimedEvent event, ClassificationInput input, ClassificationResults result) {
        return writer.apply(event, input, result);
    }
}
