package com.soloproject.backend.mail;

import java.util.Objects;

/**
 * 보낼 계정 메일 한 통 (PX X2, SPEC §10.2). 본문에 원문 토큰 링크가 들어갈 수 있으므로 메모리에만 두고 영속 저장하지 않는다.
 * {@link #toString()}은 수신 주소·제목·본문을 가리고 로그에 남겨도 되는 값(목적·토큰 id)만 보인다.
 *
 * @param to         수신 이메일 (로그 금지)
 * @param subject    제목
 * @param body       일반 텍스트 본문 (링크 포함 가능, 로그 금지)
 * @param logPurpose 실패 로그의 목적 값: {@code EMAIL_VERIFICATION}·{@code PASSWORD_RESET}·{@code RESET_SUCCESS_NOTICE}
 * @param tokenId    관련 {@code account_tokens.id}. 성공 안내 메일처럼 토큰이 없으면 null
 */
public record AccountMail(String to, String subject, String body, String logPurpose, Long tokenId) {

    public AccountMail {
        Objects.requireNonNull(to, "to");
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(body, "body");
        Objects.requireNonNull(logPurpose, "logPurpose");
        if (to.isBlank()) {
            throw new IllegalArgumentException("recipient must not be blank");
        }
    }

    @Override
    public String toString() {
        return "AccountMail[to=***, subject=***, body=***, logPurpose=" + logPurpose + ", tokenId=" + tokenId + "]";
    }
}
