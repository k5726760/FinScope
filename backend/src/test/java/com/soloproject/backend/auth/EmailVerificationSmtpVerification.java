package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jakarta.mail.Address;
import jakarta.mail.Message;
import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.util.ReflectionTestUtils;

import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import com.soloproject.backend.auth.dto.EmailVerificationAcceptedResponse;
import com.soloproject.backend.mail.AccountMailDispatcher;
import com.soloproject.backend.mail.AccountMailSender;
import com.soloproject.backend.mail.SmtpAccountMailSender;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;
import com.soloproject.backend.support.TestDatabaseGuard;

/**
 * 옵트인 검증 (PX X5, 2026-12-11 사용자 승인 결정 9): 회원가입·재요청의 이메일 인증 메일을 <b>실제 SMTP</b>로 보내고 같은 테스트 JVM 안의
 * GreenMail SMTP 서버(127.0.0.1, 동적 포트)가 받은 MIME 메시지로 인증을 끝까지 확인한다.
 * <b>Gradle {@code smtpVerification -PsmtpApproval=x5-smtp}로만 실행한다</b>(기본 test·unitTest·integrationTest·build·verify에서 제외,
 * {@code x4-smtp}이면 X4 클래스만 실행).
 * <ul>
 *   <li>구조는 {@link PasswordResetSmtpVerification}(X4)과 같다: 클래스 수준 승인 확인(초기화 전), 초기화기가 GreenMail을 먼저 시작하고
 *       {@code app.mail.sender=smtp}·실제 포트를 환경 맨 앞에 넣어 운영 {@code @ConditionalOnProperty} 분기가 실제 SMTP 빈을 만들게 하며,
 *       컨텍스트 종료 리스너·afterAll·JVM 종료 훅에서 중복 호출에 안전하게 정리한다. X4 클래스는 바꾸지 않고 상태도 공유하지 않는다.</li>
 *   <li>60초 재요청 간격은 실시간으로 기다리지 않고 {@link MutableClock}을 61초 앞으로 옮겨 넘긴다.</li>
 *   <li>DB는 기반 클래스의 TEST 모드·{@code soloproject_test} 보호를 그대로 쓴다. 수신자는 실행마다 만든 합성 주소({@code @example.test})뿐이다.</li>
 *   <li>메일 본문·토큰·링크·JWT·비밀번호를 로그·단언 메시지에 남기지 않는다(민감 비교는 참·거짓 단언).</li>
 * </ul>
 */
@ExtendWith(EmailVerificationSmtpVerification.ApprovalGate.class)
@ContextConfiguration(initializers = EmailVerificationSmtpVerification.SmtpServerInitializer.class)
@Import({EmailVerificationSmtpVerification.SmtpSenderSelection.class, MutableClock.Config.class})
class EmailVerificationSmtpVerification extends HttpApiTest {

    private static final String LOOPBACK = "127.0.0.1";
    private static final long RECEIVE_TIMEOUT_MS = 30_000L;
    private static final Duration DISPATCH_IDLE_TIMEOUT = Duration.ofSeconds(30);
    private static final String PASSWORD = "Passw0rd!smtp-x5";
    private static final Pattern LINK = Pattern.compile("^(\\S+)/email-verification#token=([A-Za-z0-9_-]{43})$", Pattern.MULTILINE);
    private static final String REQUEST = "/api/v1/auth/email-verification/request";
    private static final String CONFIRM = "/api/v1/auth/email-verification/confirm";

    @Autowired private ApplicationContext context;
    @Autowired private Environment environment;
    @Autowired private AccountMailDispatcher dispatcher;
    @Autowired private JavaMailSender javaMailSender;
    @Autowired private MutableClock clock;

    // ------------------------------------------------------------------ 승인·생명주기 (이 클래스를 초기화하지 않는 중첩 클래스)

    /** 승인 확인과 정리. beforeAll은 상위 클래스의 정적 DB 검사보다 먼저, afterAll은 결과와 관계없이 서버를 정리하고 해제를 확인한다 */
    static final class ApprovalGate implements BeforeAllCallback, AfterAllCallback {

        static final String APPROVAL_PROPERTY = "soloproject.smtp.approval";
        static final String APPROVAL_VALUE = "x5-smtp";

        static void requireApproval() {
            if (!APPROVAL_VALUE.equals(System.getProperty(APPROVAL_PROPERTY))) {
                throw new IllegalStateException("SMTP verification requires explicit approval: run the Gradle task "
                        + "smtpVerification with -PsmtpApproval=" + APPROVAL_VALUE);
            }
        }

        @Override
        public void beforeAll(ExtensionContext extensionContext) {
            requireApproval();
        }

        @Override
        public void afterAll(ExtensionContext extensionContext) throws Exception {
            int port = SmtpServerHolder.port();
            boolean started = SmtpServerHolder.isStarted();
            int remaining = SmtpServerHolder.purgeAndStop();
            if (!started) {
                return;
            }
            assertThat(remaining).as("messages left after purge").isZero();
            assertThat(SmtpServerHolder.isStarted()).as("server released").isFalse();
            assertThat(SmtpServerHolder.awaitNoServerThreads(port, Duration.ofSeconds(10))).as("GreenMail SMTP threads ended").isTrue();
            assertThat(SmtpServerHolder.portRefusesConnections(port)).as("SMTP port closed").isTrue();
        }
    }

    /** 이 JVM에서 시작한 GreenMail 서버 하나 (X4 클래스와 별도 상태) */
    static final class SmtpServerHolder {

        private static final AtomicReference<GreenMail> SERVER = new AtomicReference<>();
        private static final AtomicBoolean SHUTDOWN_HOOK = new AtomicBoolean();
        private static volatile int port = -1;
        private static volatile boolean verbose = true;

        private SmtpServerHolder() {
        }

        static synchronized int start() {
            if (SERVER.get() != null) {
                return port;
            }
            LoggingSystem.get(SmtpServerHolder.class.getClassLoader()).setLogLevel("com.icegreen", LogLevel.WARN);
            ServerSetup setup = new ServerSetup(0, LOOPBACK, ServerSetup.PROTOCOL_SMTP).verbose(false);
            verbose = setup.isVerbose();
            GreenMail server = new GreenMail(setup);
            if (SHUTDOWN_HOOK.compareAndSet(false, true)) {
                Runtime.getRuntime().addShutdownHook(new Thread(SmtpServerHolder::stopQuietly, "x5-smtp-verification-stop"));
            }
            SERVER.set(server);
            try {
                server.start();
                port = server.getSmtp().getPort();
                return port;
            } catch (RuntimeException e) {
                stopQuietly();
                throw e;
            }
        }

        static boolean isStarted() {
            return SERVER.get() != null;
        }

        static int port() {
            return port;
        }

        private static GreenMail running() {
            GreenMail s = SERVER.get();
            if (s == null) {
                throw new IllegalStateException("GreenMail SMTP server is not running");
            }
            return s;
        }

        static boolean isRunning() {
            return running().isRunning();
        }

        static String bindTo() {
            return running().getSmtp().getBindTo();
        }

        static boolean smtpOnly() {
            GreenMail s = running();
            return s.getSmtp() != null && s.getSmtps() == null && s.getImap() == null && s.getImaps() == null
                    && s.getPop3() == null && s.getPop3s() == null;
        }

        static boolean verboseDisabled() {
            return !verbose;
        }

        static boolean waitForIncoming(long timeoutMs, int count) {
            return running().waitForIncomingEmail(timeoutMs, count);
        }

        static MimeMessage[] received() {
            return running().getReceivedMessages();
        }

        static int purgeAndStop() throws Exception {
            GreenMail s = SERVER.getAndSet(null);
            if (s == null) {
                return 0;
            }
            try {
                s.purgeEmailFromAllMailboxes();
                return s.getReceivedMessages().length;
            } finally {
                s.stop();
            }
        }

        static void stopQuietly() {
            GreenMail s = SERVER.getAndSet(null);
            if (s != null) {
                try {
                    s.stop();
                } catch (RuntimeException ignored) {
                    // 종료 경로: 이미 멈췄거나 부분 초기화 상태 — 추가 조치 없음
                }
            }
        }

        static boolean awaitNoServerThreads(int serverPort, Duration timeout) throws InterruptedException {
            String prefix = ServerSetup.PROTOCOL_SMTP + ':' + LOOPBACK + ':' + serverPort;
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                boolean alive = Thread.getAllStackTraces().keySet().stream()
                        .anyMatch(t -> t.isAlive() && (t.getName().equals(prefix) || t.getName().startsWith(prefix + "<-")));
                if (!alive) {
                    return true;
                }
                Thread.sleep(100);
            }
            return false;
        }

        static boolean portRefusesConnections(int serverPort) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(LOOPBACK, serverPort), 1000);
                return false;
            } catch (IOException expected) {
                return true;
            }
        }
    }

    /** 승인 재확인 → GreenMail 시작(실제 포트 확보) → 그 값으로 SMTP 속성을 환경 맨 앞에 넣는다. 컨텍스트가 닫히면 서버를 멈춘다 */
    static final class SmtpServerInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext applicationContext) {
            ApprovalGate.requireApproval();
            int smtpPort = SmtpServerHolder.start();
            Map<String, Object> props = new HashMap<>();
            props.put("app.mail.sender", "smtp");
            props.put("spring.mail.host", LOOPBACK);
            props.put("spring.mail.port", smtpPort);
            applicationContext.getEnvironment().getPropertySources()
                    .addFirst(new MapPropertySource("x5SmtpVerification", props));
            applicationContext.addApplicationListener(new StopServerOnClose());
        }
    }

    static final class StopServerOnClose implements ApplicationListener<ContextClosedEvent> {
        @Override
        public void onApplicationEvent(ContextClosedEvent event) {
            SmtpServerHolder.stopQuietly();
        }
    }

    /** 테스트 캡처 구현(상위 기반 @Import)과 운영 SMTP 빈이 함께 있으므로 운영 SMTP 빈 자체를 주 빈으로 노출한다(같은 인스턴스) */
    @TestConfiguration(proxyBeanMethods = false)
    static class SmtpSenderSelection {
        @Bean
        @Primary
        AccountMailSender smtpVerificationPrimarySender(@Qualifier("smtpAccountMailSender") AccountMailSender smtp) {
            return smtp;
        }
    }

    // ------------------------------------------------------------------ 메시지 도우미 (실패 메시지에 본문·토큰을 넣지 않음)

    private static List<String> recipients(MimeMessage m) throws Exception {
        List<String> out = new ArrayList<>();
        Address[] to = m.getRecipients(Message.RecipientType.TO);
        if (to != null) {
            for (Address a : to) {
                out.add(((InternetAddress) a).getAddress());
            }
        }
        return out;
    }

    private static String from(MimeMessage m) throws Exception {
        Address[] f = m.getFrom();
        return f == null || f.length != 1 ? null : ((InternetAddress) f[0]).getAddress();
    }

    private static List<MimeMessage> withSubject(String to, String subject) throws Exception {
        List<MimeMessage> matches = new ArrayList<>();
        for (MimeMessage m : SmtpServerHolder.received()) {
            if (subject.equals(m.getSubject()) && recipients(m).equals(List.of(to))) {
                matches.add(m);
            }
        }
        return matches;
    }

    private static void assertPlainUtf8(MimeMessage m) throws Exception {
        ContentType type = new ContentType(m.getContentType());
        assertThat(type.getBaseType().toLowerCase(java.util.Locale.ROOT)).as("MIME type").isEqualTo("text/plain");
        String charset = type.getParameter("charset");
        assertThat(charset == null ? null : charset.toUpperCase(java.util.Locale.ROOT)).as("charset").isEqualTo("UTF-8");
    }

    private static String text(MimeMessage m) throws Exception {
        Object content = m.getContent();
        assertThat(content instanceof String).as("text/plain body decoded as text").isTrue();
        return ((String) content).replace("\r\n", "\n");
    }

    /** 인증 메일 한 통의 계약(보낸 사람·형식·FinScope 문구·설정 기준 링크 하나)을 확인하고 메모리에서만 토큰을 꺼낸다 */
    private static String verifiedToken(MimeMessage m) throws Exception {
        assertThat(from(m)).isEqualTo(TEST_MAIL_FROM);
        assertPlainUtf8(m);
        String body = text(m);
        Matcher link = LINK.matcher(body);
        assertThat(link.find()).as("verification link line present").isTrue();
        String raw = link.group(2);
        assertThat(link.group(1).equals(TEST_CORS_ORIGIN)).as("link base is the configured frontend URL").isTrue();
        assertThat(body.startsWith("안녕하세요. FinScope입니다.\n")).as("FinScope greeting").isTrue();
        assertThat(body.contains("아래 링크를 눌러 이메일 주소 인증을 완료해 주세요.")).as("instruction line").isTrue();
        assertThat(body.contains("인증 링크는 발급 후 24시간 동안 유효하며 한 번만 사용할 수 있습니다.")).as("validity line").isTrue();
        assertThat(body.contains("본인이 가입하지 않았다면 이 메일을 무시해 주세요.")).as("ignore line").isTrue();
        assertThat(body.contains("본 메일은 발신 전용입니다.")).as("no-reply line").isTrue();
        assertThat(body.contains("?token=")).as("no query token").isFalse();
        assertThat(body.contains(PASSWORD)).as("no password").isFalse();
        assertThat(LINK.matcher(body).results().count()).as("exactly one link").isEqualTo(1);
        return raw;
    }

    private boolean awaitDispatcherIdle() throws InterruptedException {
        ThreadPoolExecutor executor = (ThreadPoolExecutor) ReflectionTestUtils.getField(dispatcher, "executor");
        assertThat(executor).as("dispatcher executor").isNotNull();
        long deadline = System.nanoTime() + DISPATCH_IDLE_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (executor.getActiveCount() == 0 && executor.getQueue().isEmpty()
                    && executor.getCompletedTaskCount() == executor.getTaskCount()) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }

    private static void assertInvalidToken(Res r) {
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.json().get("code").asString()).isEqualTo("INVALID_TOKEN");
    }

    // ------------------------------------------------------------------ 흐름

    @Test
    void verificationMailsTravelThroughRealSmtpAndTheLinkVerifiesTheEmail() throws Exception {
        try (var c = dataSource.getConnection()) {
            TestDatabaseGuard.verifyConnection(c);
        }

        // GreenMail: 실행 중·루프백·동적 포트·SMTP만·verbose 끔·빈 메일함
        int port = SmtpServerHolder.port();
        assertThat(SmtpServerHolder.isRunning()).as("GreenMail running").isTrue();
        assertThat(InetAddress.getByName(SmtpServerHolder.bindTo()).isLoopbackAddress()).as("loopback bind").isTrue();
        assertThat(port).as("dynamic port assigned").isPositive();
        assertThat(SmtpServerHolder.smtpOnly()).as("SMTP only").isTrue();
        assertThat(SmtpServerHolder.verboseDisabled()).as("GreenMail verbose off").isTrue();
        assertThat(SmtpServerHolder.received().length).as("empty mailbox before the flow").isZero();

        // 실제 조건부 SMTP 빈과 디스패처의 실제 sender (캡처 구현 아님)
        assertThat(environment.getProperty("app.mail.sender")).isEqualTo("smtp");
        assertThat(InetAddress.getByName(environment.getProperty("spring.mail.host")).isLoopbackAddress()).isTrue();
        assertThat(environment.getProperty("spring.mail.port", Integer.class)).isEqualTo(port);
        Object smtpBean = context.getBean("smtpAccountMailSender");
        assertThat(smtpBean).isInstanceOf(SmtpAccountMailSender.class);
        assertThat(context.getBean(AccountMailSender.class)).isSameAs(smtpBean);
        assertThat(ReflectionTestUtils.getField(dispatcher, "sender")).isSameAs(smtpBean);
        assertThat(javaMailSender).isInstanceOf(JavaMailSenderImpl.class);
        JavaMailSenderImpl impl = (JavaMailSenderImpl) javaMailSender;
        assertThat(InetAddress.getByName(impl.getHost()).isLoopbackAddress()).isTrue();
        assertThat(impl.getPort()).isEqualTo(port);
        assertThat(impl.getSession().getDebug()).as("JavaMail protocol debug off").isFalse();
        assertThat(impl.getUsername()).as("no SMTP account").isNull();

        // 1. 회원가입 201 → 실제 SMTP 인증 메일 1통
        clock.set(Instant.now().truncatedTo(ChronoUnit.MICROS));
        String email = "x5-smtp-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
        assertThat(postJson("/api/v1/auth/signup", signupJson(email, PASSWORD)).status()).isEqualTo(201);
        assertThat(SmtpServerHolder.waitForIncoming(RECEIVE_TIMEOUT_MS, 1)).as("signup verification mail received over SMTP").isTrue();
        List<MimeMessage> first = withSubject(email, EmailVerificationMails.SUBJECT);
        assertThat(first.size()).as("signup verification mails").isEqualTo(1);
        String signupRaw = verifiedToken(first.get(0));
        String jwt = postJson("/api/v1/auth/login", signupJson(email, PASSWORD)).json().get("accessToken").asString();
        long userId = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);

        // 2. 60초 간격을 시계로 넘긴 재요청 202 → 두 번째 실제 SMTP 인증 메일, 새 토큰
        clock.advance(Duration.ofSeconds(61));
        Res resent = postJson(REQUEST, "", "Authorization", bearer(jwt));
        assertThat(resent.status()).isEqualTo(202);
        assertThat(resent.json().get("message").asString()).isEqualTo(EmailVerificationAcceptedResponse.MESSAGE);
        assertThat(SmtpServerHolder.waitForIncoming(RECEIVE_TIMEOUT_MS, 2)).as("resent verification mail received over SMTP").isTrue();
        List<MimeMessage> both = withSubject(email, EmailVerificationMails.SUBJECT);
        assertThat(both.size()).as("verification mails after resend").isEqualTo(2);
        String resendRaw = null;
        for (MimeMessage m : both) {
            String raw = verifiedToken(m);
            if (!raw.equals(signupRaw)) {
                resendRaw = raw;
            }
        }
        assertThat(resendRaw != null).as("resend mail carries a new token").isTrue();

        // 3. 폐기된 최초 토큰 INVALID_TOKEN, 새 토큰 204(본문 없음)
        assertInvalidToken(postJson(CONFIRM, json("token", signupRaw)));
        Res confirmed = postJson(CONFIRM, json("token", resendRaw));
        assertThat(confirmed.status()).isEqualTo(204);
        assertThat(confirmed.body()).isEmpty();

        // 4. emailVerified 변경, 기존 JWT 유지, token_version 불변
        Res me = get("/api/v1/me", "Authorization", bearer(jwt));
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.json().get("emailVerified").asBoolean()).isTrue();
        Map<String, Object> user = jdbcTemplate.queryForMap("SELECT token_version, email_verified_at FROM users WHERE id = ?", userId);
        assertThat(((Number) user.get("token_version")).longValue()).isZero();
        assertThat(((Timestamp) user.get("email_verified_at")).toInstant()).isEqualTo(clock.instant().truncatedTo(ChronoUnit.MICROS));

        // 5. 토큰 재사용 INVALID_TOKEN, 인증 후 재요청은 204(메일 없음)
        assertInvalidToken(postJson(CONFIRM, json("token", resendRaw)));
        Res already = postJson(REQUEST, "", "Authorization", bearer(jwt));
        assertThat(already.status()).isEqualTo(204);
        assertThat(already.body()).isEmpty();

        // 6. 정확히 두 통(가입·재요청 인증 안내): 메일 작업자가 모두 끝난 뒤 받은 메일은 이 두 통뿐이고 인증 완료 안내 메일은 없다. 캡처 구현은 비어 있음
        assertThat(awaitDispatcherIdle()).as("account mail worker idle").isTrue();
        MimeMessage[] all = SmtpServerHolder.received();
        assertThat(all.length).as("messages received over SMTP").isEqualTo(2);
        for (MimeMessage m : all) {
            assertThat(m.getSubject()).isEqualTo(EmailVerificationMails.SUBJECT);
            assertThat(recipients(m)).as("recipient").isEqualTo(List.of(email));
        }
        assertThat(capturedMail.sent().isEmpty()).as("capture sender unused").isTrue();
        // 메일함 정리·서버 종료·소켓·스레드 해제는 ApprovalGate.afterAll에서 확인한다
    }
}
