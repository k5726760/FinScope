package com.soloproject.backend.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.util.List;
import java.util.Properties;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.mail.autoconfigure.MailSenderAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import com.soloproject.backend.account.AccountTokenPurpose;

/**
 * PX X2 메일 구성의 기동 계약 (SPEC §10.2 운영 안전, 2026-12-10 SMTP 타임아웃 확정). DB 없음, SMTP 연결 없음
 * (호스트는 닫힌 포트 127.0.0.1:9이고 기동 때 연결을 시험하지 않는다).
 */
class AccountMailConfigUnitTest {

    private static final String[] VALID = {"app.mail.sender=smtp", "app.mail.from=no-reply@soloproject.test",
            "app.frontend.base-url=http://localhost:5173"};

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(AccountMailConfig.class, AccountMailDispatcher.class);

    private static PropertySource<?> yaml(String name) throws IOException {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader().load(name, new ClassPathResource(name));
        assertThat(sources).hasSize(1);
        return sources.getFirst();
    }

    @Test
    void smtpModeWithoutAMailHostFailsToStart() {
        runner.withConfiguration(AutoConfigurations.of(MailSenderAutoConfiguration.class))
                .withPropertyValues(VALID)
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void smtpModeWithAHostStartsWithoutConnectingAndUsesTheBaseTimeoutsOf5Seconds() throws IOException {
        PropertySource<?> base = yaml("application.yml");
        runner.withConfiguration(AutoConfigurations.of(MailSenderAutoConfiguration.class))
                .withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addLast(base))
                .withPropertyValues("spring.mail.host=127.0.0.1", "spring.mail.port=9",
                        "app.mail.from=no-reply@soloproject.test", "app.frontend.base-url=http://localhost:5173")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(AccountMailSender.class)).isInstanceOf(SmtpAccountMailSender.class);
                    JavaMailSenderImpl impl = (JavaMailSenderImpl) ctx.getBean(JavaMailSender.class);
                    Properties p = impl.getJavaMailProperties();
                    assertThat(p.getProperty("mail.smtp.connectiontimeout")).isEqualTo("5000");
                    assertThat(p.getProperty("mail.smtp.timeout")).isEqualTo("5000");
                    assertThat(p.getProperty("mail.smtp.writetimeout")).isEqualTo("5000");
                    assertThat(impl.getHost()).isEqualTo("127.0.0.1");
                });
    }

    @Test
    void nonSmtpModeWithoutAnyImplementationFailsToStart() {
        // 운영 코드에는 캡처·로그 출력 구현이 없다. 자동 테스트만 테스트 소스의 캡처 구현을 등록한다
        runner.withPropertyValues("app.mail.sender=capture", "app.mail.from=no-reply@soloproject.test",
                        "app.frontend.base-url=http://localhost:5173")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void missingFromOrBaseUrlFailsToStart() {
        runner.withBean(JavaMailSender.class, () -> mock(JavaMailSender.class))
                .withPropertyValues("app.mail.sender=smtp", "app.frontend.base-url=http://localhost:5173")
                .run(ctx -> assertThat(ctx).hasFailed());
        runner.withBean(JavaMailSender.class, () -> mock(JavaMailSender.class))
                .withPropertyValues("app.mail.sender=smtp", "app.mail.from=no-reply@soloproject.test")
                .run(ctx -> assertThat(ctx).hasFailed());
        runner.withBean(JavaMailSender.class, () -> mock(JavaMailSender.class))
                .withPropertyValues("app.mail.sender=smtp", "app.mail.from=", "app.frontend.base-url=")
                .run(ctx -> assertThat(ctx).hasFailed());
        runner.withBean(JavaMailSender.class, () -> mock(JavaMailSender.class))
                .withPropertyValues(VALID)
                .run(ctx -> assertThat(ctx).hasNotFailed().hasSingleBean(AccountMailDispatcher.class));
    }

    @Test
    void baseConfigurationHasNoMailHostOrAddressesAndLocalProfileUsesOnlyLoopbackValues() throws IOException {
        PropertySource<?> base = yaml("application.yml");
        assertThat(base.getProperty("spring.mail.host")).isNull();
        assertThat(base.getProperty("spring.mail.username")).isNull();
        assertThat(base.getProperty("spring.mail.password")).isNull();
        assertThat(base.getProperty("spring.mail.test-connection")).isEqualTo(false);
        assertThat(base.getProperty("app.mail.sender")).isEqualTo("smtp");
        assertThat(String.valueOf(base.getProperty("app.mail.from"))).isEqualTo("${APP_MAIL_FROM:}");
        assertThat(String.valueOf(base.getProperty("app.frontend.base-url"))).isEqualTo("${APP_FRONTEND_BASE_URL:}");

        PropertySource<?> local = yaml("application-local.yml");
        assertThat(local.getProperty("spring.mail.host")).isEqualTo("127.0.0.1");
        assertThat(local.getProperty("spring.mail.port")).isEqualTo(1025);
        assertThat(local.getProperty("spring.mail.username")).isNull();
        assertThat(local.getProperty("spring.mail.password")).isNull();
        assertThat(local.getProperty("app.mail.from")).isEqualTo("no-reply@soloproject.test");
        assertThat(local.getProperty("app.frontend.base-url")).isEqualTo("http://localhost:5173");
    }

    /**
     * 2026-12-10 X2 보완(사용자 승인): h2 데모 프로필이 기본 SMTP 모드의 필수 메일 설정을 로컬 루프백 값으로 채우는지. 설정 파일과 메일 구성만
     * 확인하며 h2 서버 기동·H2 DB 접속·SMTP 연결은 하지 않는다(실제 h2 기동은 검증 범위 밖).
     */
    @Test
    void h2ProfileProvidesOnlyLoopbackMailValuesAndSatisfiesTheSmtpStartupRequirements() throws IOException {
        PropertySource<?> h2 = yaml("application-h2.yml");
        assertThat(h2.getProperty("spring.mail.host")).isEqualTo("127.0.0.1");
        assertThat(h2.getProperty("spring.mail.port")).isEqualTo(1025);
        assertThat(h2.getProperty("spring.mail.username")).isNull();
        assertThat(h2.getProperty("spring.mail.password")).isNull();
        assertThat(h2.getProperty("app.mail.sender")).as("발송 구현은 기본 smtp 그대로").isNull();
        assertThat(h2.getProperty("app.mail.from")).isEqualTo("no-reply@soloproject.test");
        assertThat(h2.getProperty("app.frontend.base-url")).isEqualTo("http://localhost:5173");
        // 기존 h2 데모 DB 계약(마이그레이션 꺼짐·create-drop)은 DatabaseGuardContextTest가 확인한다

        PropertySource<?> base = yaml("application.yml");
        runner.withConfiguration(AutoConfigurations.of(MailSenderAutoConfiguration.class))
                .withInitializer(ctx -> {
                    ctx.getEnvironment().getPropertySources().addFirst(h2);
                    ctx.getEnvironment().getPropertySources().addLast(base);
                })
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(AccountMailSender.class)).isInstanceOf(SmtpAccountMailSender.class);
                    JavaMailSenderImpl impl = (JavaMailSenderImpl) ctx.getBean(JavaMailSender.class);
                    assertThat(impl.getHost()).isEqualTo("127.0.0.1");
                    assertThat(impl.getPort()).isEqualTo(1025);
                    assertThat(impl.getUsername()).isNull();
                    assertThat(impl.getJavaMailProperties().getProperty("mail.smtp.connectiontimeout")).isEqualTo("5000");
                    AccountMailProperties props = ctx.getBean(AccountMailProperties.class);
                    assertThat(props.mail().sender()).isEqualTo("smtp");
                    assertThat(props.mail().from()).isEqualTo("no-reply@soloproject.test");
                });
    }

    @Test
    void linkUsesTheConfiguredBaseUrlAndAFragmentOnly() {
        AccountMailProperties.Frontend f = new AccountMailProperties.Frontend("http://localhost:5173/");
        assertThat(f.link(AccountTokenPurpose.PASSWORD_RESET, "abc_-123"))
                .isEqualTo("http://localhost:5173/password-reset#token=abc_-123");
        assertThat(f.link(AccountTokenPurpose.EMAIL_VERIFICATION, "t"))
                .isEqualTo("http://localhost:5173/email-verification#token=t");
        for (String bad : new String[] {"localhost:5173", "ftp://x.test", "http://x.test/?q=1", "http://x.test/#a",
                "http://user@x.test", " ", "/relative"}) {
            assertThatThrownBy(() -> new AccountMailProperties.Frontend(bad)).as(bad)
                    .isInstanceOf(IllegalStateException.class);
        }
        for (String bad : new String[] {"", "no-at-sign", "@x.test", "a b@x.test"}) {
            assertThatThrownBy(() -> new AccountMailProperties.Mail(bad, "smtp")).as(bad)
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void smtpSenderBuildsAPlainMessageFromTheConfiguredAddress() {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        new SmtpAccountMailSender(mailSender, "no-reply@soloproject.test")
                .send(new AccountMail("user@example.com", "제목", "본문", "EMAIL_VERIFICATION", 3L));
        ArgumentCaptor<SimpleMailMessage> msg = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(msg.capture());
        assertThat(msg.getValue().getFrom()).isEqualTo("no-reply@soloproject.test");
        assertThat(msg.getValue().getTo()).containsExactly("user@example.com");
        assertThat(msg.getValue().getSubject()).isEqualTo("제목");
        assertThat(msg.getValue().getText()).isEqualTo("본문");
    }
}
