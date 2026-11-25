package com.soloproject.backend.importbatch;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** CSV 적재 설정 등록과 스케줄링 활성화. 실제 자동 실행 여부는 {@code app.import.worker.enabled}가 정한다. */
@Configuration
@EnableScheduling
@EnableConfigurationProperties(ImportProperties.class)
public class ImportConfig {
}
