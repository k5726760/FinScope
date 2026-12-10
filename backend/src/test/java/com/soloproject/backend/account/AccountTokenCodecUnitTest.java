package com.soloproject.backend.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

/** PX X2 계정 토큰 원문·해시 (SPEC §10.2). DB·Spring 없음 */
class AccountTokenCodecUnitTest {

    private final AccountTokenCodec codec = new AccountTokenCodec();

    @Test
    void rawTokenIs43UrlSafeCharactersWithoutPaddingFrom32RandomBytes() {
        for (int i = 0; i < 200; i++) {
            String raw = codec.newRawToken();
            assertThat(raw).hasSize(AccountTokenCodec.RAW_TOKEN_LENGTH).matches("[A-Za-z0-9_-]{43}").doesNotContain("=");
            assertThat(java.util.Base64.getUrlDecoder().decode(raw)).hasSize(AccountTokenCodec.RANDOM_BYTES);
        }
    }

    @Test
    void rawTokensAreNotRepeated() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 2000; i++) {
            assertThat(seen.add(codec.newRawToken())).isTrue();
        }
    }

    @Test
    void rawTokenComesFromTheGivenSecureRandom() {
        SecureRandom fixed = new SecureRandom() {
            private static final long serialVersionUID = 1L;

            @Override
            public void nextBytes(byte[] bytes) {
                java.util.Arrays.fill(bytes, (byte) 0xFF);
            }
        };
        assertThat(new AccountTokenCodec(fixed).newRawToken()).isEqualTo("_".repeat(42) + "8");
    }

    @Test
    void hashIsLowercaseHexSha256OfTheAsciiRawToken() {
        // SHA-256("abc") 공개 시험 벡터
        assertThat(AccountTokenCodec.hash("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        String raw = codec.newRawToken();
        String hash = AccountTokenCodec.hash(raw);
        assertThat(hash).hasSize(AccountTokenCodec.HASH_LENGTH).matches("^[0-9a-f]{64}$").isNotEqualTo(raw)
                .doesNotContain(raw);
        assertThat(AccountTokenCodec.hash(raw)).isEqualTo(hash);   // 같은 원문 → 같은 해시
        assertThat(AccountTokenCodec.hash(raw + "x")).isNotEqualTo(hash);
    }

    @Test
    void nullRawTokenIsRejected() {
        assertThatThrownBy(() -> AccountTokenCodec.hash(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void purposesHaveTheConfirmedValidityAndLinkPaths() {
        assertThat(AccountTokenPurpose.PASSWORD_RESET.validity()).isEqualTo(Duration.ofMinutes(15));
        assertThat(AccountTokenPurpose.EMAIL_VERIFICATION.validity()).isEqualTo(Duration.ofHours(24));
        assertThat(AccountTokenPurpose.PASSWORD_RESET.linkPath()).isEqualTo("/password-reset");
        assertThat(AccountTokenPurpose.EMAIL_VERIFICATION.linkPath()).isEqualTo("/email-verification");
        assertThat(AccountTokenPurpose.values()).extracting(Enum::name)
                .containsExactlyInAnyOrder("EMAIL_VERIFICATION", "PASSWORD_RESET");   // SCHEMA §12.2 CHECK와 같다
    }

    @Test
    void issuedTokenToStringNeverShowsTheRawToken() {
        String raw = codec.newRawToken();
        IssuedAccountToken issued = new IssuedAccountToken(7, AccountTokenPurpose.PASSWORD_RESET, raw,
                Instant.parse("2026-12-10T00:15:00Z"));
        assertThat(issued.toString()).doesNotContain(raw).contains("rawToken=***").contains("id=7");
        assertThat(issued.rawToken()).isEqualTo(raw);
    }
}
