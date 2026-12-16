package com.soloproject.backend.global.security;

import org.springframework.security.oauth2.jwt.Jwt;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

/**
 * 인증 주체에서 사용자 ID를 꺼낸다 (AGENTS §5).
 * 요청 본문·경로·쿼리의 userId는 신뢰하지 않으므로, 컨트롤러는 이 메서드로만 사용자 ID를 얻는다.
 */
public final class CurrentUser {

    private CurrentUser() {
    }

    /** JWT의 {@code ver} 클레임(SPEC §10.1). 없거나 형식이 틀리면 -1 (PY Y3 회원 탈퇴의 트랜잭션 밖·안 재확인용) */
    public static long tokenVersion(Jwt jwt) {
        return jwt == null ? -1 : JwtConfig.tokenVersion(jwt);
    }

    public static long id(Jwt jwt) {
        if (jwt == null || jwt.getSubject() == null) {
            throw new ApiException(ErrorCode.UNAUTHORIZED);
        }
        try {
            return Long.parseLong(jwt.getSubject());
        } catch (NumberFormatException e) {
            throw new ApiException(ErrorCode.UNAUTHORIZED);
        }
    }
}
