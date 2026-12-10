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
 * 비밀번호 재설정 메일 문구 (PX X4, SPEC §10.2·§10.4 S7, 2026-12-10 사용자 확정 FinScope 문구) — 단위, Spring·SMTP·네트워크 없음.
 * <ul>
 *   <li>재설정 메일: 제목·본문 전체, 링크는 설정 기준 주소 + {@code /password-reset#token=}, 토큰 id만 로그 값</li>
 *   <li>성공 안내 메일: 제목·본문 전체, 비밀번호·토큰·링크 없음, 토큰 id 없음</li>
 *   <li>기준 주소는 설정 값만 쓴다(요청 헤더가 들어갈 경로 없음), toString은 값을 가린다</li>
 * </ul>
 */
class PasswordResetMailsUnitTest {

    private static final String TOKEN = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_AbCdE";
    private static final String TO = "x4-mail@example.com";

    private static PasswordResetMails mails(String baseUrl) {
        return new PasswordResetMails(new AccountMailProperties(
                new AccountMailProperties.Mail("no-reply@soloproject.test", "smtp"),
                new AccountMailProperties.Frontend(baseUrl)));
    }

    private static IssuedAccountToken token(AccountTokenPurpose purpose) {
        return new IssuedAccountToken(11L, purpose, TOKEN, Instant.parse("2026-12-10T03:15:00Z"));
    }

    @Test
    void resetMailHasTheConfirmedFinScopeSubjectAndBody() {
        AccountMail m = mails("http://localhost:5173").resetLink(TO, token(AccountTokenPurpose.PASSWORD_RESET));

        assertThat(m.to()).isEqualTo(TO);
        assertThat(m.subject()).isEqualTo("[FinScope] 비밀번호 재설정 안내");
        assertThat(m.body()).isEqualTo(String.join("\n",
                "안녕하세요. FinScope입니다.",
                "",
                "비밀번호 재설정이 요청되었습니다.",
                "아래 링크를 통해 새로운 비밀번호를 설정해 주세요.",
                "",
                "http://localhost:5173/password-reset#token=" + TOKEN,
                "",
                "재설정 링크는 발급 후 15분 동안 유효하며 한 번만 사용할 수 있습니다.",
                "본인이 요청하지 않았다면 이 메일을 무시해 주세요.",
                "",
                "본 메일은 발신 전용입니다.",
                ""));
        assertThat(m.logPurpose()).isEqualTo("PASSWORD_RESET");
        assertThat(m.tokenId()).isEqualTo(11L);
        assertThat(m.body()).doesNotContain("soloProject", "soloproject");   // 사용자 문구는 공식 서비스명만
    }

    @Test
    void linkUsesOnlyTheConfiguredBaseUrlAndAFragment() {
        AccountMail https = mails("https://app.example.test/").resetLink(TO, token(AccountTokenPurpose.PASSWORD_RESET));
        assertThat(https.body()).contains("https://app.example.test/password-reset#token=" + TOKEN);
        assertThat(https.body()).doesNotContain("?token=", "//password-reset");
        int link = https.body().indexOf("https://");
        assertThat(https.body().substring(link)).startsWith("https://app.example.test/password-reset#token=");
        // 기준 주소에 쿼리·프래그먼트가 있으면 설정 단계에서 거부된다(요청 Host·Forwarded 헤더는 링크에 쓰이지 않는다)
        assertThatThrownBy(() -> mails("http://localhost:5173/?next=evil")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> mails("http://localhost:5173/#x")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void theValidityInTheBodyMatchesTheTokenPurpose() {
        assertThat(AccountTokenPurpose.PASSWORD_RESET.validity().toMinutes()).isEqualTo(15);
        assertThat(mails("http://localhost:5173").resetLink(TO, token(AccountTokenPurpose.PASSWORD_RESET)).body())
                .contains("발급 후 15분 동안 유효");
    }

    @Test
    void resetMailRequiresAPasswordResetToken() {
        assertThatThrownBy(() -> mails("http://localhost:5173").resetLink(TO, token(AccountTokenPurpose.EMAIL_VERIFICATION)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining(TOKEN);
    }

    @Test
    void successNoticeHasTheConfirmedTextAndNoSecretsOrLinks() {
        AccountMail m = mails("http://localhost:5173").resetSuccessNotice(TO);

        assertThat(m.to()).isEqualTo(TO);
        assertThat(m.subject()).isEqualTo("[FinScope] 비밀번호가 변경되었습니다");
        assertThat(m.body()).isEqualTo(String.join("\n",
                "안녕하세요. FinScope입니다.",
                "",
                "계정의 비밀번호가 정상적으로 재설정되었습니다.",
                "보안을 위해 기존 로그인 세션의 인증 토큰은 무효화되었습니다.",
                "본인이 변경하지 않았다면 즉시 비밀번호를 다시 재설정해 주세요.",
                "",
                "본 메일은 발신 전용입니다.",
                ""));
        assertThat(m.body()).doesNotContain("http", "#token=", "password-reset", TOKEN, "localhost");
        assertThat(m.logPurpose()).isEqualTo("RESET_SUCCESS_NOTICE");
        assertThat(m.tokenId()).isNull();
    }

    @Test
    void toStringNeverShowsRecipientSubjectBodyOrToken() {
        PasswordResetMails mails = mails("http://localhost:5173");
        for (AccountMail m : new AccountMail[] {mails.resetLink(TO, token(AccountTokenPurpose.PASSWORD_RESET)),
                mails.resetSuccessNotice(TO)}) {
            assertThat(m.toString()).doesNotContain(TO, TOKEN, "FinScope", "http");
        }
    }

    @Test
    void brandConstants() {
        assertThat(PasswordResetMails.SERVICE_NAME).isEqualTo("FinScope");
        assertThat(PasswordResetMails.RESET_SUBJECT).isEqualTo("[FinScope] 비밀번호 재설정 안내");
        assertThat(PasswordResetMails.SUCCESS_SUBJECT).isEqualTo("[FinScope] 비밀번호가 변경되었습니다");
    }
}
