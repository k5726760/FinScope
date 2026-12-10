package com.soloproject.backend.account;

import java.time.Instant;

/**
 * 방금 발급한 계정 토큰 (PX X2). {@code rawToken}은 메일 본문을 만드는 동안만 메모리에 두고 영속 저장하지 않는다.
 * {@link #toString()}은 원문을 가린다(로그·예외 메시지로 새지 않게, AGENTS §5).
 *
 * @param id        {@code account_tokens.id} (실패 로그에 남길 수 있는 유일한 토큰 식별자)
 * @param rawToken  원문 (Base64URL 43자)
 * @param expiresAt 만료 시각 (이 시각부터 소비 불가)
 */
public record IssuedAccountToken(long id, AccountTokenPurpose purpose, String rawToken, Instant expiresAt) {

    @Override
    public String toString() {
        return "IssuedAccountToken[id=" + id + ", purpose=" + purpose + ", rawToken=***, expiresAt=" + expiresAt + "]";
    }
}
