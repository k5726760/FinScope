package com.soloproject.backend.account;

import java.time.Duration;

/**
 * 계정 일회용 토큰의 목적 (PX X2, SPEC §10.2, SCHEMA §12.2 {@code ck_account_tokens_purpose}). 목적이 다르면 같은 원문이라도
 * 소비할 수 없다(목적 혼용 거부). 링크 경로는 API §9.2의 프론트엔드 화면이다.
 */
public enum AccountTokenPurpose {

    /** 이메일 인증: 24시간 */
    EMAIL_VERIFICATION(Duration.ofHours(24), "/email-verification"),
    /** 비밀번호 재설정: 15분 */
    PASSWORD_RESET(Duration.ofMinutes(15), "/password-reset");

    private final Duration validity;
    private final String linkPath;

    AccountTokenPurpose(Duration validity, String linkPath) {
        this.validity = validity;
        this.linkPath = linkPath;
    }

    public Duration validity() {
        return validity;
    }

    /** {@code app.frontend.base-url} 뒤에 붙는 화면 경로. 토큰은 이 뒤의 URL 프래그먼트({@code #token=})로만 전달한다 */
    public String linkPath() {
        return linkPath;
    }
}
