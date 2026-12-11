package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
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
import com.soloproject.backend.mail.AccountMailDispatcher;
import com.soloproject.backend.mail.AccountMailSender;
import com.soloproject.backend.mail.SmtpAccountMailSender;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.TestDatabaseGuard;

/**
 * 옵트인 검증 (PX X4, 2026-12-10 사용자 승인, R18·S12 변경): 비밀번호 재설정 메일을 <b>실제 SMTP</b>로 보내고 같은 테스트 JVM 안의
 * GreenMail SMTP 서버(127.0.0.1, 동적 포트)가 받은 MIME 메시지를 검증한다.
 * <b>Gradle {@code smtpVerification} 작업으로만 실행한다</b>(기본 test·unitTest·integrationTest·build·verify에서 제외).
 * <p>
 * 이력: 처음 작성한 외부 Mailpit 방식({@code PasswordResetMailpitVerification})은 Windows Smart App Control이 서명 없는 실행 파일을 막아
 * 실행하지 못했고(보안 정책은 바꾸지 않음), 읽기 전용 소스 분석에서 상위 {@code @DynamicPropertySource}가 하위의
 * {@code app.mail.sender=smtp}를 덮어쓰는 문제도 찾았다(실행 재현 아님). 이 클래스가 그 둘을 대신한다. 실제 SMTP 검증 기준은 그대로다.
 * <ul>
 *   <li>승인값({@value ApprovalGate#APPROVAL_PROPERTY} = {@value ApprovalGate#APPROVAL_VALUE})이 없으면 클래스 수준 확장이
 *       <b>이 클래스를 초기화하기 전에</b> 실패한다(상위 클래스의 DB 보호 검사 접속·GreenMail 시작 전, 건너뛰지 않음).</li>
 *   <li>SMTP 구현 선택: {@link SmtpServerInitializer}(@ContextConfiguration 초기화기)는 Spring Boot 테스트 로더에서
 *       {@code @DynamicPropertySource}를 적용하는 초기화기보다 뒤에 실행되므로, 맨 앞에 넣은 속성
 *       {@code app.mail.sender=smtp}·{@code spring.mail.host}·{@code spring.mail.port}가 상위 기반 클래스의 {@code capture}보다 우선한다.
 *       그래서 운영 {@code AccountMailConfig}의 {@code @ConditionalOnProperty} 분기가 실제로 {@code smtpAccountMailSender}를 만들고,
 *       시험에서 환경 값·빈 이름·디스패처의 실제 sender로 다시 확인한다(순서가 다르면 컨텍스트가 실패한다 — 조용히 캡처로 대체되지 않음).
 *       상위 기반 클래스·일반 통합 테스트는 바꾸지 않는다.</li>
 *   <li>GreenMail: SMTP 하나만, 127.0.0.1, 포트 0(동적 할당 후 실제 포트를 Spring Mail 설정에 넣음), 메모리 저장, verbose 끔,
 *       {@code com.icegreen} 로그 WARN. 시작 실패는 예외(FAIL). 정리는 컨텍스트 종료 리스너·클래스 확장 afterAll·JVM 종료 훅에서
 *       중복 호출에 안전하게 한다.</li>
 *   <li>DB는 기반 클래스의 TEST 모드·{@code soloproject_test} 보호를 그대로 쓴다. 수신자는 실행마다 만든 합성 주소({@code @example.test})뿐이다.</li>
 *   <li>메일 본문·토큰·링크·JWT·비밀번호를 로그·단언 메시지에 남기지 않는다(민감 비교는 참·거짓 단언).</li>
 * </ul>
 */
@ExtendWith(PasswordResetSmtpVerification.ApprovalGate.class)
@ContextConfiguration(initializers = PasswordResetSmtpVerification.SmtpServerInitializer.class)
@Import(PasswordResetSmtpVerification.SmtpSenderSelection.class)
class PasswordResetSmtpVerification extends HttpApiTest {

    private static final String LOOPBACK = "127.0.0.1";
    private static final long RECEIVE_TIMEOUT_MS = 30_000L;
    private static final Duration DISPATCH_IDLE_TIMEOUT = Duration.ofSeconds(30);
    private static final String OLD = "Passw0rd!smtp-x4";
    private static final String NEW = "N3w-Passw0rd!smtp";
    private static final Pattern LINK = Pattern.compile("^(\\S+)/password-reset#token=([A-Za-z0-9_-]{43})$", Pattern.MULTILINE);

    @Autowired private ApplicationContext context;
    @Autowired private Environment environment;
    @Autowired private AccountMailDispatcher dispatcher;
    @Autowired private JavaMailSender javaMailSender;

    // ------------------------------------------------------------------ 승인·생명주기 (이 클래스를 초기화하지 않는 중첩 클래스)

    /**
     * 승인 확인과 정리. beforeAll은 상위 클래스의 정적 DB 검사({@code TEST_DB})보다 먼저 실행된다(테스트 클래스 초기화 전).
     * afterAll은 컨텍스트 실패·단언 실패·수신 시간 초과와 관계없이 서버를 정리하고 해제를 확인한다.
     */
    static final class ApprovalGate implements BeforeAllCallback, AfterAllCallback {

        static final String APPROVAL_PROPERTY = "soloproject.smtp.approval";
        static final String APPROVAL_VALUE = "x4-smtp";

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
                return;   // 컨텍스트 초기화 전 실패 등으로 서버를 만들지 않았다
            }
            // 20. 수신 메시지 정리·서버 종료·소켓 해제·서버 스레드 종료
            assertThat(remaining).as("messages left after purge").isZero();
            assertThat(SmtpServerHolder.isStarted()).as("server released").isFalse();
            assertThat(SmtpServerHolder.awaitNoServerThreads(port, Duration.ofSeconds(10))).as("GreenMail SMTP threads ended").isTrue();
            assertThat(SmtpServerHolder.portRefusesConnections(port)).as("SMTP port closed").isTrue();
        }
    }

    /** 이 JVM에서 시작한 GreenMail 서버 하나. GreenMail 타입은 이 클래스 본문에만 둔다(메서드 서명에 쓰지 않음) */
    static final class SmtpServerHolder {

        private static final AtomicReference<GreenMail> SERVER = new AtomicReference<>();
        private static final AtomicBoolean SHUTDOWN_HOOK = new AtomicBoolean();
        private static volatile int port = -1;
        private static volatile boolean verbose = true;

        private SmtpServerHolder() {
        }

        /** 루프백·동적 포트로 SMTP만 시작하고 실제 포트를 돌려준다. 시작 중 실패하면 만든 자원을 정리하고 예외를 그대로 던진다 */
        static synchronized int start() {
            if (SERVER.get() != null) {
                return port;
            }
            LoggingSystem.get(SmtpServerHolder.class.getClassLoader()).setLogLevel("com.icegreen", LogLevel.WARN);
            ServerSetup setup = new ServerSetup(0, LOOPBACK, ServerSetup.PROTOCOL_SMTP).verbose(false);
            verbose = setup.isVerbose();
            GreenMail server = new GreenMail(setup);
            if (SHUTDOWN_HOOK.compareAndSet(false, true)) {
                Runtime.getRuntime().addShutdownHook(new Thread(SmtpServerHolder::stopQuietly, "x4-smtp-verification-stop"));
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

        /** SMTP 외 서비스(SMTPS·IMAP·IMAPS·POP3·POP3S)가 없다 */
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

        /** 메일함을 비우고(남은 개수 반환) 서버를 멈춘다. 이미 멈췄으면 0. 중복 호출에 안전하다 */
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

    /**
     * 컨텍스트 초기화기: 승인 재확인 → GreenMail 시작(실제 포트 확보) → 그 값으로 SMTP 속성을 환경 맨 앞에 넣는다.
     * 서버가 준비되기 전에 포트 값이 평가되지 않는다. 컨텍스트가 닫히면 서버를 멈춘다.
     */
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
                    .addFirst(new MapPropertySource("x4SmtpVerification", props));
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

    private static MimeMessage only(String to, String subject) throws Exception {
        List<MimeMessage> matches = new ArrayList<>();
        for (MimeMessage m : SmtpServerHolder.received()) {
            if (subject.equals(m.getSubject()) && recipients(m).equals(List.of(to))) {
                matches.add(m);
            }
        }
        assertThat(matches.size()).as("received messages with the expected subject and recipient").isEqualTo(1);
        return matches.get(0);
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

    // ------------------------------------------------------------------ 흐름

    @Test
    void aResetMailTravelsThroughRealSmtpAndTheLinkResetsThePassword() throws Exception {
        // TEST DB 보호: 기반 클래스가 컨텍스트 전에 검사했고, 여기서 실제 연결로 한 번 더 확인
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

        // 1·2. 실제 조건부 SMTP 빈과 디스패처의 실제 sender (캡처 구현 아님)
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

        // 합성 계정
        String email = "x4-smtp-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
        String oldJwt = signupAndLogin(email, OLD);

        // X5: 회원가입은 커밋 후 이메일 인증 메일 1통을 보낸다(같은 실제 SMTP 경로). 재설정 흐름 전에 그 1통이 도착했는지 확인한다
        assertThat(SmtpServerHolder.waitForIncoming(RECEIVE_TIMEOUT_MS, 1)).as("signup verification mail received over SMTP").isTrue();
        MimeMessage verification = only(email, EmailVerificationMails.SUBJECT);
        assertThat(from(verification)).isEqualTo(TEST_MAIL_FROM);
        assertPlainUtf8(verification);

        // 4. 재설정 요청 → 202
        Res accepted = postJson("/api/v1/auth/password-reset/request", json("email", email));
        assertThat(accepted.status()).isEqualTo(202);

        // 5·6·7. 실제 SMTP 수신, 받는 사람·보낸 사람·FinScope 제목, text/plain UTF-8
        assertThat(SmtpServerHolder.waitForIncoming(RECEIVE_TIMEOUT_MS, 2)).as("reset mail received over SMTP").isTrue();
        MimeMessage reset = only(email, PasswordResetMails.RESET_SUBJECT);
        assertThat(from(reset)).isEqualTo(TEST_MAIL_FROM);
        assertPlainUtf8(reset);

        // 8·9·10·11. 본문 계약·링크 기준 주소·프래그먼트 토큰, 토큰은 메모리에서만
        String resetText = text(reset);
        Matcher link = LINK.matcher(resetText);
        assertThat(link.find()).as("reset link line present").isTrue();
        String raw = link.group(2);
        assertThat(link.group(1).equals(TEST_CORS_ORIGIN)).as("link base is the configured frontend URL").isTrue();
        assertThat(resetText.startsWith("안녕하세요. FinScope입니다.\n")).as("FinScope greeting").isTrue();
        assertThat(resetText.contains("재설정 링크는 발급 후 15분 동안 유효하며 한 번만 사용할 수 있습니다.")).as("validity line").isTrue();
        assertThat(resetText.contains("?token=")).as("no query token").isFalse();
        assertThat(LINK.matcher(resetText).results().count()).as("exactly one link").isEqualTo(1);

        // 12. 확인 → 204
        Res confirmed = postJson("/api/v1/auth/password-reset/confirm", json("token", raw, "newPassword", NEW));
        assertThat(confirmed.status()).isEqualTo(204);

        // 13·14·15. 성공 안내 실제 SMTP 수신, FinScope 문구, 비밀번호·토큰·링크 없음
        assertThat(SmtpServerHolder.waitForIncoming(RECEIVE_TIMEOUT_MS, 3)).as("success notice received over SMTP").isTrue();
        MimeMessage notice = only(email, PasswordResetMails.SUCCESS_SUBJECT);
        assertThat(from(notice)).isEqualTo(TEST_MAIL_FROM);
        assertPlainUtf8(notice);
        String noticeText = text(notice);
        assertThat(noticeText.startsWith("안녕하세요. FinScope입니다.\n")).as("FinScope greeting").isTrue();
        assertThat(noticeText.contains("계정의 비밀번호가 정상적으로 재설정되었습니다.")).as("notice line").isTrue();
        assertThat(noticeText.contains(raw)).as("notice has no token").isFalse();
        assertThat(noticeText.contains("http") || noticeText.contains("#token=")).as("notice has no link").isFalse();
        assertThat(noticeText.contains(NEW) || noticeText.contains(OLD)).as("notice has no password").isFalse();

        // 16. 기존 JWT 401
        assertThat(get("/api/v1/me", "Authorization", bearer(oldJwt)).status()).isEqualTo(401);

        // 17. 토큰 재사용 → INVALID_TOKEN
        Res reused = postJson("/api/v1/auth/password-reset/confirm", json("token", raw, "newPassword", "An0ther-Passw0rd"));
        assertThat(reused.status()).isEqualTo(400);
        assertThat(reused.json().get("code").asString()).isEqualTo("INVALID_TOKEN");

        // 18·19. 이전 비밀번호 로그인 실패, 새 비밀번호 성공
        assertThat(postJson("/api/v1/auth/login", signupJson(email, OLD)).status()).isEqualTo(401);
        assertThat(postJson("/api/v1/auth/login", signupJson(email, NEW)).status()).isEqualTo(200);

        // 3·정확히 세 통 (X5: 회원가입 인증 안내 + 재설정 안내 + 재설정 성공 안내): 메일 작업자가 모두 끝난 뒤(관찰 범위는 이 테스트 끝까지)
        // 받은 메일은 이 세 통뿐이고 목적별로 각 1통이다. 캡처 구현은 비어 있음
        assertThat(awaitDispatcherIdle()).as("account mail worker idle").isTrue();
        MimeMessage[] all = SmtpServerHolder.received();
        assertThat(all.length).as("messages received over SMTP").isEqualTo(3);
        List<String> subjects = new ArrayList<>();
        for (MimeMessage m : all) {
            subjects.add(m.getSubject());
            assertThat(recipients(m)).as("recipient").isEqualTo(List.of(email));
        }
        assertThat(subjects).containsExactlyInAnyOrder(EmailVerificationMails.SUBJECT, PasswordResetMails.RESET_SUBJECT,
                PasswordResetMails.SUCCESS_SUBJECT);
        assertThat(capturedMail.sent().isEmpty()).as("capture sender unused").isTrue();
        // 20. 메일함 정리·서버 종료·소켓·스레드 해제는 ApprovalGate.afterAll에서 확인한다
    }
}
