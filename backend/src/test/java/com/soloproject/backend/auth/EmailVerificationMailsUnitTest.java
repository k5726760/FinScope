package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.account.AccountTokenPurpose;
import com.soloproject.backend.account.IssuedAccountToken;
import com.soloproject.backend.mail.AccountMail;
import com.soloproject.backend.mail.AccountMailProperties;

/**
 * 이메일 인증 메일 문구 (PX X5, SPEC §10.2·§10.4 R12, 2026-12-11 사용자 확정 결정 8) — 단위, Spring·SMTP·네트워크 없음.
 * <ul>
 *   <li>제목·본문 전체(회원가입·재요청 같은 문구), 링크는 설정 기준 주소 + {@code /email-verification#token=}, 토큰 id만 로그 값</li>
 *   <li>유효기간 문구는 토큰 목적의 24시간과 같다. 다른 목적 토큰은 거부한다</li>
 *   <li>기준 주소는 설정 값만 쓴다(요청 헤더가 들어갈 경로 없음), toString은 값을 가린다</li>
 * </ul>
 */
class EmailVerificationMailsUnitTest {

    private static final String TOKEN = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_AbCdE";
    private static final String TO = "x5-mail@example.com";

    private static EmailVerificationMails mails(String baseUrl) {
        return new EmailVerificationMails(new AccountMailProperties(
                new AccountMailProperties.Mail("no-reply@soloproject.test", "smtp"),
                new AccountMailProperties.Frontend(baseUrl)));
    }

    private static IssuedAccountToken token(AccountTokenPurpose purpose) {
        return new IssuedAccountToken(21L, purpose, TOKEN, Instant.parse("2026-12-12T03:00:00Z"));
    }

    @Test
    void verificationMailHasTheConfirmedFinScopeSubjectAndBody() {
        AccountMail m = mails("http://localhost:5173").verificationLink(TO, token(AccountTokenPurpose.EMAIL_VERIFICATION));

        assertThat(m.to()).isEqualTo(TO);
        assertThat(m.subject()).isEqualTo("[FinScope] 이메일 인증 안내");
        assertThat(EmailVerificationMails.SUBJECT).isEqualTo("[FinScope] 이메일 인증 안내");
        assertThat(m.body()).isEqualTo(String.join("\n",
                "안녕하세요. FinScope입니다.",
                "",
                "아래 링크를 눌러 이메일 주소 인증을 완료해 주세요.",
                "",
                "http://localhost:5173/email-verification#token=" + TOKEN,
                "",
                "인증 링크는 발급 후 24시간 동안 유효하며 한 번만 사용할 수 있습니다.",
                "본인이 가입하지 않았다면 이 메일을 무시해 주세요.",
                "",
                "본 메일은 발신 전용입니다.",
                ""));
        assertThat(m.logPurpose()).isEqualTo("EMAIL_VERIFICATION");
        assertThat(m.tokenId()).isEqualTo(21L);
        assertThat(m.body()).doesNotContain("soloProject", "soloproject", "?token=");   // 사용자 문구는 공식 서비스명만
    }

    @Test
    void theSubjectDiffersFromEveryPasswordResetMail() {
        assertThat(EmailVerificationMails.SUBJECT).isNotIn(PasswordResetMails.RESET_SUBJECT, PasswordResetMails.SUCCESS_SUBJECT);
        assertThat(EmailVerificationMails.LOG_PURPOSE).isNotIn(PasswordResetMails.RESET_LOG_PURPOSE, PasswordResetMails.SUCCESS_LOG_PURPOSE);
    }

    @Test
    void linkUsesOnlyTheConfiguredBaseUrlAndAFragment() {
        AccountMail https = mails("https://app.example.test/").verificationLink(TO, token(AccountTokenPurpose.EMAIL_VERIFICATION));
        assertThat(https.body()).contains("https://app.example.test/email-verification#token=" + TOKEN);
        assertThat(https.body()).doesNotContain("?token=", "//email-verification");
        // 기준 주소에 쿼리·프래그먼트가 있으면 설정 단계에서 거부된다(요청 Host·Forwarded 헤더는 링크에 쓰이지 않는다)
        assertThatThrownBy(() -> mails("http://localhost:5173/?next=evil")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> mails("http://localhost:5173/#x")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void theValidityInTheBodyMatchesTheTokenPurpose() {
        assertThat(AccountTokenPurpose.EMAIL_VERIFICATION.validity().toHours()).isEqualTo(24);
        assertThat(mails("http://localhost:5173").verificationLink(TO, token(AccountTokenPurpose.EMAIL_VERIFICATION)).body())
                .contains("발급 후 24시간 동안 유효");
    }

    @Test
    void aPasswordResetTokenIsRejected() {
        assertThatThrownBy(() -> mails("http://localhost:5173").verificationLink(TO, token(AccountTokenPurpose.PASSWORD_RESET)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining(TOKEN);
    }

    @Test
    void toStringHidesTheRecipientBodyAndToken() {
        AccountMail m = mails("http://localhost:5173").verificationLink(TO, token(AccountTokenPurpose.EMAIL_VERIFICATION));
        assertThat(m.toString()).doesNotContain(TO, TOKEN, "email-verification", "FinScope");
    }
}
