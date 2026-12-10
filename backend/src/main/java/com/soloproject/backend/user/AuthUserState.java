package com.soloproject.backend.user;

import java.time.Instant;

/**
 * 요청당 인증 조회 결과 (SPEC §10.1 ④·⑤, PX X1). 잠금·캐시 없이 users PK로 한 번 읽는다.
 * 비밀번호 해시는 담지 않는다.
 *
 * @param id              사용자 ID (JWT sub)
 * @param role            현재 DB 역할 ({@code ROLE_USER}·{@code ROLE_ADMIN})
 * @param tokenVersion    현재 token_version. JWT ver와 같아야 인증된다
 * @param emailVerifiedAt 이메일 인증 완료 시각. NULL = 미인증 (X1은 읽기만 하고 아무것도 막지 않는다, 차단은 X6)
 */
public record AuthUserState(long id, String role, long tokenVersion, Instant emailVerifiedAt) {

    public boolean emailVerified() {
        return emailVerifiedAt != null;
    }
}
