package com.soloproject.backend.importbatch;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * CSV 적재 설정 ({@code app.import.*}, SPEC §2.5).
 *
 * @param storageDir    업로드 파일 저장 폴더 (Git 제외 경로). import_batches.file_path는 이 폴더 기준 파일 이름이다
 * @param lease         선점 만료 시간 (기본 10분)
 * @param maxAttempts   최대 적재 시도 횟수 (기본 3, 4번째 선점에서 FAILED)
 * @param jdbcBatchSize JDBC batch 크기 (기본 1,000, 커밋 단위가 아님)
 */
@ConfigurationProperties("app.import")
public record ImportProperties(@DefaultValue("storage/imports") String storageDir,
                               @DefaultValue("10m") Duration lease,
                               @DefaultValue("3") int maxAttempts,
                               @DefaultValue("1000") int jdbcBatchSize,
                               @DefaultValue Worker worker) {

    /** @param enabled false면 자동 실행하지 않는다(테스트는 직접 호출) */
    public record Worker(@DefaultValue("true") boolean enabled, @DefaultValue("2s") Duration pollInterval) {
    }
}
