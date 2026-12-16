package com.soloproject.backend.account.profile.image;

import java.io.IOException;
import java.nio.file.Path;

/**
 * 테스트 전용: 다른 패키지(PY Y3 회원 탈퇴)의 테스트가 사진 저장소의 테스트 폴더와 삭제 실패 주입을 쓰도록 한다. 운영 동작은 바꾸지 않는다.
 */
public final class ProfileImageTestAccess {

    private ProfileImageTestAccess() {
    }

    /** 테스트 사진 폴더 ({@code build/test-profile-images/} 아래인지 확인한 뒤 돌려준다) */
    public static Path root(ProfileImageStorage storage) {
        Path root = storage.root();
        if (!root.toString().replace('\\', '/').contains("/backend/build/test-profile-images/")) {
            throw new IllegalStateException("not a test profile image folder");
        }
        return root;
    }

    /** 테스트 폴더의 일반 파일을 비운다 (Y2 ProfileImageTestFiles와 같음) */
    public static void clear(ProfileImageStorage storage) {
        ProfileImageTestFiles.clear(storage);
    }

    /** true면 이후 삭제가 모두 실패한다(IOException), false면 되돌린다 */
    public static void failDeletes(ProfileImageStorage storage, boolean fail) {
        storage.setFaults(fail ? new ProfileImageStorage.Faults() {
            @Override
            public void beforeDelete(String name) throws IOException {
                throw new IOException("injected delete failure");
            }
        } : null);
    }
}
