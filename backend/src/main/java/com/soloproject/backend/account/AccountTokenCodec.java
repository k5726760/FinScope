package com.soloproject.backend.account;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

import org.springframework.stereotype.Component;

/**
 * 계정 토큰 원문 생성과 해시 (PX X2, SPEC §10.2).
 * <ul>
 *   <li>원문: {@link SecureRandom} 32바이트 → Base64URL(패딩 없음) 43자. 메모리에만 있고 DB·로그·Outbox·감사 기록에 남기지 않는다.</li>
 *   <li>해시: 원문 문자열(ASCII)의 SHA-256 → 소문자 16진 64자. DB에는 이 값만 저장한다(SCHEMA §12.2 형식 CHECK와 같다).</li>
 * </ul>
 */
@Component
public class AccountTokenCodec {

    public static final int RANDOM_BYTES = 32;
    public static final int RAW_TOKEN_LENGTH = 43;
    public static final int HASH_LENGTH = 64;

    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final HexFormat HEX = HexFormat.of();   // 소문자

    private final SecureRandom random;

    public AccountTokenCodec() {
        this(new SecureRandom());
    }

    AccountTokenCodec(SecureRandom random) {
        this.random = random;
    }

    /** 새 원문 토큰 (43자, URL 안전 문자만) */
    public String newRawToken() {
        byte[] bytes = new byte[RANDOM_BYTES];
        random.nextBytes(bytes);
        return ENCODER.encodeToString(bytes);
    }

    /** 원문의 SHA-256 소문자 16진. 원문 형식이 틀려도(위조) 해시는 만들고, 일치하는 행이 없으니 소비가 실패한다 */
    public static String hash(String rawToken) {
        if (rawToken == null) {
            throw new IllegalArgumentException("raw token must not be null");
        }
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(sha256.digest(rawToken.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
