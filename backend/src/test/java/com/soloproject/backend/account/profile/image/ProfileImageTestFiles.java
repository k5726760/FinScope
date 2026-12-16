package com.soloproject.backend.account.profile.image;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.stream.Stream;

/**
 * 테스트 전용 (PY Y2): 통합 테스트 사이에 공유되는 테스트 사진 폴더를 각 테스트 전에 비운다. 공통 초기화는 DB 행만 TRUNCATE하므로, 앞 테스트가
 * 남긴 사진 파일이 다음 테스트의 파일 목록 단언에 섞이지 않게 한다. 폴더가 {@code build/test-profile-images/} 아래일 때만, 그 바로 아래의
 * 일반 파일만 지운다(링크를 따라가지 않음). 개발·MANUAL 사진 폴더는 대상이 될 수 없다.
 */
final class ProfileImageTestFiles {

    private ProfileImageTestFiles() {
    }

    static void clear(ProfileImageStorage storage) {
        Path root = storage.root();
        assertThat(root.toString().replace('\\', '/')).contains("/backend/build/test-profile-images/");
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> s = Files.list(root)) {
            for (Path p : s.toList()) {
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    Files.delete(p);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
