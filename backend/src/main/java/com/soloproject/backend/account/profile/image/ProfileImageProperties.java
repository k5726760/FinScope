package com.soloproject.backend.account.profile.image;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 프로필 사진 설정 ({@code app.profile-image.*}, PY Y2, SPEC §11.3·설계 §8.3·§8.4).
 *
 * @param storageDir      사진 저장 폴더 (Git 제외 경로). 개발 {@code APP_PROFILE_IMAGE_STORAGE_DIR}, 기본 {@code storage/profile-images}.
 *                        TEST는 {@code build/} 아래 컨텍스트마다 새 폴더, MANUAL은 {@code bootRunManual}의 수동 전용 폴더다
 * @param orphanGrace     고아 정리 유예 시간 (기본 1일, 최소 1시간). 마지막 수정 시각이 이보다 오래된 파일만 지울 수 있다
 * @param cleanupMaxFiles 고아 정리 한 번에 검사할 최대 파일 수
 */
@ConfigurationProperties("app.profile-image")
public record ProfileImageProperties(@DefaultValue("storage/profile-images") String storageDir,
                                     @DefaultValue("1d") Duration orphanGrace,
                                     @DefaultValue("10000") int cleanupMaxFiles) {

    /** 유예 시간 하한 (설계 §8.3: 진행 중인 PUT의 새 파일·커밋 결과 불확실 파일 보호) */
    public static final Duration MIN_ORPHAN_GRACE = Duration.ofHours(1);

    public ProfileImageProperties {
        if (storageDir == null || storageDir.isBlank()) {
            throw new IllegalArgumentException("app.profile-image.storage-dir must not be blank");
        }
        if (orphanGrace == null || orphanGrace.compareTo(MIN_ORPHAN_GRACE) < 0) {
            throw new IllegalArgumentException("app.profile-image.orphan-grace must be at least 1 hour");
        }
        if (cleanupMaxFiles < 1) {
            throw new IllegalArgumentException("app.profile-image.cleanup-max-files must be positive");
        }
    }
}
