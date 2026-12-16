package com.soloproject.backend.account.profile.image;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.user.UserRepository;

/**
 * 프로필 사진 고아 파일 정리 (PY Y2, 설계 §8.3, P-6). {@code ImportFileStorage.cleanupView}와 같은 목록 규칙을 쓴다.
 * 아래를 <b>모두</b> 만족하는 파일만 지운다.
 * <ol>
 *   <li>저장 폴더 바로 아래의 일반 파일이고 이름이 서버 형식(소문자 UUID + {@code .jpg})이다. 링크·junction·하위 폴더·다른 이름은 건너뛴다.
 *       저장 폴더 자체가 링크이거나 실제 경로가 다르면 아무것도 지우지 않는다.</li>
 *   <li>마지막 수정 시각이 유예 시간(기본 1일, 최소 1시간)보다 오래되었다. 미래 시각은 "오래되지 않음"으로 보고 남긴다.</li>
 *   <li>같은 JVM 예약 목록에 없다(진행 중인 업로드).</li>
 *   <li>삭제 직전 DB 재확인: {@code SELECT EXISTS(SELECT 1 FROM users WHERE profile_image_key = :name)}가 false다.</li>
 *   <li>재확인 뒤 다시 예약·이름 형식·일반 파일·실제 부모 경로·수정 시각(목록 때와 같은지)을 확인한다({@link ProfileImageStorage#deleteForCleanup}).</li>
 * </ol>
 * <b>단일 서버 전제:</b> 예약 목록은 같은 JVM 안에서만 유효하므로 다중 서버에서 같은 안전성을 보장하지 않는다(유예 시간은 추가 여유일 뿐
 * 보장 수단이 아니다). 정리는 이 작업이 실행될 때만 일어난다. 자동 실행은 유지보수 스위치({@code app.maintenance.enabled}, 모든 프로필 false)를
 * 따르고, 개발·MANUAL 자동 실행은 별도 승인 전까지 켜지 않는다. 테스트는 이 작업을 직접 부른다.
 */
@Component
public class ProfileImageOrphanCleaner {

    private static final Logger log = LoggerFactory.getLogger(ProfileImageOrphanCleaner.class);

    /** 실행 결과 (로그·테스트용, 파일 이름 없음) */
    public record Result(int inspected, int deleted, int kept, int notDeleted, int skippedEntries) {
    }

    private final ProfileImageStorage storage;
    private final UserRepository users;
    private final Clock clock;
    private final Duration grace;

    public ProfileImageOrphanCleaner(ProfileImageStorage storage, UserRepository users, Clock clock,
                                     ProfileImageProperties properties) {
        this.storage = storage;
        this.users = users;
        this.clock = clock;
        this.grace = properties.orphanGrace();
    }

    /** @param maxFiles 이번 실행에서 검사할 최대 파일 수 */
    public Result purge(int maxFiles) {
        ProfileImageStorage.CleanupView view = storage.cleanupView();
        if (!view.rootSafe()) {
            return new Result(0, 0, 0, 0, 0);   // 안전성을 판단할 수 없으면 지우지 않는다
        }
        Instant now = clock.instant();
        List<ProfileImageStorage.StoredFile> files = rotated(view.files(), now).stream()
                .limit(Math.max(0, maxFiles)).toList();
        int deleted = 0;
        int kept = 0;
        int notDeleted = 0;
        for (ProfileImageStorage.StoredFile f : files) {
            if (!oldEnough(f.lastModified(), now) || storage.isReserved(f.name())
                    || users.profileImageKeyReferenced(f.name())) {
                kept++;
                continue;
            }
            if (storage.deleteForCleanup(f.name(), f.lastModified())) {
                deleted++;
            } else {
                notDeleted++;
            }
        }
        Result r = new Result(files.size(), deleted, kept, notDeleted, view.skipped());
        log.info("profile image cleanup inspected={} deleted={} kept={} notDeleted={} skippedEntries={}", r.inspected(),
                r.deleted(), r.kept(), r.notDeleted(), r.skippedEntries());
        return r;
    }

    /** 수정 시각 + 유예 ≤ 지금. 미래 시각이면 false(남긴다) */
    boolean oldEnough(Instant lastModified, Instant now) {
        return !lastModified.isAfter(now) && !lastModified.plus(grace).isAfter(now);
    }

    /** 기아 방지: 이름순으로 정렬해 실행 날짜로 정한 위치부터 한 바퀴 돈다({@code ImportFileCleaner}와 같은 방식, 커서 저장 없음) */
    static List<ProfileImageStorage.StoredFile> rotated(List<ProfileImageStorage.StoredFile> files, Instant now) {
        if (files.size() < 2) {
            return files;
        }
        List<ProfileImageStorage.StoredFile> sorted = new ArrayList<>(files);
        sorted.sort(Comparator.comparing(ProfileImageStorage.StoredFile::name));
        long day = LocalDate.ofInstant(now, TimeConfig.BUSINESS_ZONE).toEpochDay();
        int start = (int) Math.floorMod(day * 2_654_435_761L, (long) sorted.size());
        List<ProfileImageStorage.StoredFile> out = new ArrayList<>(sorted.subList(start, sorted.size()));
        out.addAll(sorted.subList(0, start));
        return out;
    }
}
