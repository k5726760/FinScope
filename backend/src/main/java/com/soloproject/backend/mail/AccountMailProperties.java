package com.soloproject.backend.mail;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

import org.springframework.boot.context.properties.ConfigurationProperties;

import com.soloproject.backend.account.AccountTokenPurpose;

/**
 * 계정 메일 설정 (PX X2, SPEC §10.2). 기본 {@code application.yml}에는 값이 없고(환경 변수로만), local 프로필만 로컬 전용 값을 둔다.
 * 값이 없거나 형식이 틀리면 기동이 실패한다(fail-closed). 실제 SMTP 서버·계정·비밀번호는 이 설정에 두지 않는다.
 *
 * @param mail     {@code app.mail.*}: 발신 주소, 발송 구현 선택({@code smtp}만 운영 코드에 있다)
 * @param frontend {@code app.frontend.*}: 링크의 기준 주소. 요청의 Host·Forwarded 헤더는 쓰지 않는다
 */
@ConfigurationProperties("app")
public record AccountMailProperties(Mail mail, Frontend frontend) {

    public AccountMailProperties {
        if (mail == null || frontend == null) {
            throw new IllegalStateException("app.mail.from과 app.frontend.base-url을 설정해야 합니다.");
        }
    }

    public record Mail(String from, String sender) {

        public Mail {
            if (from == null || from.isBlank() || from.indexOf('@') <= 0 || from.chars().anyMatch(Character::isWhitespace)) {
                throw new IllegalStateException("app.mail.from에 발신 이메일 주소를 설정해야 합니다.");
            }
        }
    }

    public record Frontend(String baseUrl) {

        public Frontend {
            baseUrl = normalize(baseUrl);
        }

        /** 링크: {@code base-url + 화면 경로 + #token=<원문>} (API §9.2). 토큰은 URL 프래그먼트로만 넣는다 */
        public String link(AccountTokenPurpose purpose, String rawToken) {
            return baseUrl + purpose.linkPath() + "#token=" + rawToken;
        }

        private static String normalize(String value) {
            if (value == null || value.isBlank()) {
                throw new IllegalStateException("app.frontend.base-url을 설정해야 합니다.");
            }
            String trimmed = value.trim();
            try {
                URI uri = new URI(trimmed);
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                if (!(scheme.equals("http") || scheme.equals("https")) || uri.getHost() == null
                        || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawUserInfo() != null) {
                    throw new IllegalStateException("app.frontend.base-url은 쿼리·프래그먼트 없는 http(s) 절대 주소여야 합니다.");
                }
            } catch (URISyntaxException e) {
                throw new IllegalStateException("app.frontend.base-url 형식이 올바르지 않습니다.", e);
            }
            return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
        }
    }
}
