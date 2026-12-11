package com.soloproject.backend.auth;

import org.springframework.stereotype.Component;
import com.soloproject.backend.account.AccountTokenPurpose;
import com.soloproject.backend.account.IssuedAccountToken;
import com.soloproject.backend.mail.AccountMail;
import com.soloproject.backend.mail.AccountMailProperties;

/**
 * 이메일 인증 메일 제목·본문 (PX X5, SPEC §10.2·§10.4 R12, 2026-12-11 사용자 확정 FinScope 문구). 회원가입과 재요청이 같은 문구를 쓴다.
 * 일반 텍스트이며 발신 주소는 기존 {@code app.mail.from}을 그대로 쓴다. 링크는 설정의 {@code app.frontend.base-url}로만 만든다
 * ({@link AccountMailProperties.Frontend#link}, 요청 Host·Forwarded 헤더 미사용). 토큰은 URL 프래그먼트({@code #token=})로만 넣는다.
 * 만든 메일은 메모리에만 두고 로그에 남기지 않는다({@link AccountMail#toString()}이 값을 가린다). 인증 완료 안내 메일은 없다(결정 7).
 */
@Component
public class EmailVerificationMails {

    public static final String SUBJECT = "[" + PasswordResetMails.SERVICE_NAME + "] 이메일 인증 안내";

    /** 실패 로그의 목적 값 (SPEC §10.2) */
    public static final String LOG_PURPOSE = AccountTokenPurpose.EMAIL_VERIFICATION.name();

    private final AccountMailProperties.Frontend frontend;

    public EmailVerificationMails(AccountMailProperties properties) {
        this.frontend = properties.frontend();
    }

    /** 인증 링크 메일. 토큰 id만 실패 로그에 남을 수 있다 */
    public AccountMail verificationLink(String to, IssuedAccountToken token) {
        if (token.purpose() != AccountTokenPurpose.EMAIL_VERIFICATION) {
            throw new IllegalArgumentException("email verification mail needs an EMAIL_VERIFICATION token");
        }
        long hours = AccountTokenPurpose.EMAIL_VERIFICATION.validity().toHours();
        String body = String.join("\n",
                "안녕하세요. " + PasswordResetMails.SERVICE_NAME + "입니다.",
                "",
                "아래 링크를 눌러 이메일 주소 인증을 완료해 주세요.",
                "",
                frontend.link(AccountTokenPurpose.EMAIL_VERIFICATION, token.rawToken()),
                "",
                "인증 링크는 발급 후 " + hours + "시간 동안 유효하며 한 번만 사용할 수 있습니다.",
                "본인이 가입하지 않았다면 이 메일을 무시해 주세요.",
                "",
                "본 메일은 발신 전용입니다.",
                "");
        return new AccountMail(to, SUBJECT, body, LOG_PURPOSE, token.id());
    }
}
