package com.soloproject.backend.importbatch;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.soloproject.backend.ingestion.TransactionIngestionAdapter;

/** sourceType → 어댑터. 새 형식은 TransactionIngestionAdapter 빈을 추가하면 등록된다 (AGENTS §1.1). */
@Component
public class ImportAdapters {

    private final Map<String, TransactionIngestionAdapter> bySourceType;

    public ImportAdapters(List<TransactionIngestionAdapter> adapters) {
        this.bySourceType = adapters.stream()
                .collect(Collectors.toUnmodifiableMap(TransactionIngestionAdapter::sourceType, Function.identity()));
    }

    public Optional<TransactionIngestionAdapter> find(String sourceType) {
        return Optional.ofNullable(sourceType == null ? null : bySourceType.get(sourceType));
    }
}
