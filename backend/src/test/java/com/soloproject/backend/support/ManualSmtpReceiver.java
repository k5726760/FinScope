package com.soloproject.backend.support;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.mail.Address;
import jakarta.mail.BodyPart;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.internet.MimeMessage;

/**
 * X13-B 수동 Swagger 검증 전용 로컬 SMTP 수신기 (2026-12-14 사용자 승인). <b>자동 테스트가 아니다</b>(@Test 없음).
 * Gradle {@code manualSmtpReceiver} 작업으로만 실행한다: {@code .\gradlew.bat manualSmtpReceiver --offline --console=plain -PmanualSmtpApproval=x13b-manual-smtp}.
 * <ul>
 *   <li>GreenMail(테스트 전용 의존성, 기존 2.1.17)의 SMTP 하나만, <b>127.0.0.1:1025</b>(local 프로필 {@code spring.mail} 주소)에 바인딩한다.
 *       포트가 이미 쓰이면 시작하지 않고 실패한다. 다른 서버로 전달(relay)하지 않고, 받은 메일은 이 JVM 메모리에만 있다(파일·DB 저장 없음).</li>
 *   <li>승인값(시스템 속성 {@code soloproject.manual-smtp.approval} = {@value #APPROVAL})이 없거나 다르면 바인딩 전에 실패한다.</li>
 *   <li>DB·Spring 컨텍스트를 쓰지 않는다. 받은 메일은 수신 알림(번호·시각·수신자·제목)만 자동으로 출력하고,
 *       본문(인증·재설정 링크와 토큰 포함)은 사용자가 {@code show}·{@code latest} 명령을 입력할 때만 이 콘솔에 출력한다.</li>
 *   <li>{@code quit} 또는 Ctrl+C로 종료하면 서버를 멈추고 포트가 풀렸는지 확인한다.</li>
 * </ul>
 */
public final class ManualSmtpReceiver {

    static final String APPROVAL = "x13b-manual-smtp";
    static final String APPROVAL_PROPERTY = "soloproject.manual-smtp.approval";
    static final String HOST = "127.0.0.1";
    static final int PORT = 1025;

    private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final PrintStream OUT = new PrintStream(System.out, true, StandardCharsets.UTF_8);

    /** GreenMail 객체(타입은 메서드 본문에서만 쓴다) */
    private static final AtomicReference<Object> SERVER = new AtomicReference<>();
    private static final AtomicBoolean STOPPED = new AtomicBoolean();
    private static final List<Received> RECEIVED = new ArrayList<>();
    /** 이미 번호를 붙인 메일 (객체 동일성, RECEIVED와 같은 잠금 아래에서만 쓴다) */
    private static final Set<MimeMessage> SEEN = Collections.newSetFromMap(new IdentityHashMap<>());
    private static final Clock CLOCK = Clock.system(ZONE);

    private record Received(int no, ZonedDateTime receivedAt, MimeMessage message) {
    }

    private ManualSmtpReceiver() {
    }

    public static void main(String[] args) throws Exception {
        if (!APPROVAL.equals(System.getProperty(APPROVAL_PROPERTY))) {
            fail("approval required: run through Gradle with -PmanualSmtpApproval=" + APPROVAL, 2);
        }
        quietLogging();
        assertPortFree();
        start();
        Runtime.getRuntime().addShutdownHook(new Thread(ManualSmtpReceiver::stop, "manual-smtp-stop"));
        Thread poller = new Thread(ManualSmtpReceiver::pollLoop, "manual-smtp-poll");
        poller.setDaemon(true);
        poller.start();
        say("listening on " + HOST + ":" + PORT + " (SMTP only, in-memory, no relay). Bodies are printed only on request.");
        help();
        commandLoop();
        stop();
        System.exit(0);
    }

    // ---------------------------------------------------------------- 시작·종료

    private static void quietLogging() {
        Logger root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        if (root instanceof ch.qos.logback.classic.Logger logback) {
            logback.setLevel(ch.qos.logback.classic.Level.WARN);
        }
    }

    /** 이미 무엇이 듣고 있거나(연결 성공) 바인딩할 수 없으면 실패한다 */
    private static void assertPortFree() {
        boolean accepted;
        try (Socket probe = new Socket()) {
            probe.connect(new InetSocketAddress(HOST, PORT), 500);
            accepted = true;   // 아래에서 정상 종료(QUIT)한 뒤 실패한다(상대 SMTP 서버에 연결 끊김 오류를 남기지 않음)
            politeQuit(probe);
        } catch (IOException expected) {
            accepted = false;  // 연결 거부 = 듣는 프로세스 없음
        }
        if (accepted) {
            fail(HOST + ":" + PORT + " is already in use (something accepted a connection); not starting", 3);
        }
        try (ServerSocket s = new ServerSocket()) {
            s.setReuseAddress(false);
            s.bind(new InetSocketAddress(InetAddress.getByName(HOST), PORT));
        } catch (BindException e) {
            fail(HOST + ":" + PORT + " cannot be bound (" + e.getClass().getSimpleName() + "); not starting", 3);
        } catch (IOException e) {
            fail("port check failed (" + e.getClass().getSimpleName() + ")", 3);
        }
    }

    /** 인사말을 읽고 QUIT을 보낸 뒤 응답을 읽는다. SMTP가 아니거나 응답이 없으면 그냥 넘어간다(이미 사용 중 판정은 그대로) */
    private static void politeQuit(Socket probe) {
        try {
            probe.setSoTimeout(1000);
            BufferedReader r = new BufferedReader(new InputStreamReader(probe.getInputStream(), StandardCharsets.US_ASCII));
            r.readLine();
            probe.getOutputStream().write("QUIT\r\n".getBytes(StandardCharsets.US_ASCII));
            probe.getOutputStream().flush();
            r.readLine();
        } catch (IOException ignored) {
            // 판정에는 영향 없음
        }
    }

    private static void start() {
        com.icegreen.greenmail.util.ServerSetup setup =
                new com.icegreen.greenmail.util.ServerSetup(PORT, HOST, com.icegreen.greenmail.util.ServerSetup.PROTOCOL_SMTP)
                        .verbose(false);
        com.icegreen.greenmail.util.GreenMail server = new com.icegreen.greenmail.util.GreenMail(setup);
        SERVER.set(server);
        try {
            server.start();
        } catch (RuntimeException e) {
            stop();
            fail("GreenMail SMTP did not start (" + e.getClass().getSimpleName() + ")", 4);
        }
        String bindTo = server.getSmtp().getBindTo();
        int port = server.getSmtp().getPort();
        boolean smtpOnly = server.getSmtps() == null && server.getImap() == null && server.getImaps() == null
                && server.getPop3() == null && server.getPop3s() == null;
        if (!HOST.equals(bindTo) || port != PORT || !smtpOnly) {
            stop();
            fail("unexpected server setup (bind=" + bindTo + ", port=" + port + ", smtpOnly=" + smtpOnly + ")", 4);
        }
    }

    private static void stop() {
        if (!STOPPED.compareAndSet(false, true)) {
            return;
        }
        Object s = SERVER.getAndSet(null);
        if (s instanceof com.icegreen.greenmail.util.GreenMail server) {
            server.stop();
        }
        boolean released;
        try (ServerSocket check = new ServerSocket()) {
            check.setReuseAddress(false);
            check.bind(new InetSocketAddress(InetAddress.getByName(HOST), PORT));
            released = true;
        } catch (IOException e) {
            released = false;
        }
        say("stopped; " + HOST + ":" + PORT + (released ? " released" : " NOT released (check the process list)")
                + "; received mails discarded from memory");
    }

    private static void fail(String message, int exitCode) {
        System.err.println("manual-smtp: FAILED: " + message);
        System.exit(exitCode);
    }

    // ---------------------------------------------------------------- 수신 알림

    /**
     * 새 메일 찾기 (2026-12-17 PY Y4 보완). GreenMail은 받은 메일을 도착 순서가 아니라 수신자 메일함별로 묶어 돌려주므로, 이미 메일함이 있는
     * 수신자에게 새 메일이 오면 배열 중간에 끼어든다. 그래서 배열 위치가 아니라 <b>저장된 메일 객체 자체</b>(GreenMail이 메일마다 같은
     * {@link MimeMessage} 인스턴스를 돌려준다)로 이미 본 메일을 구분한다. Message-ID는 보낸 쪽이 넣지 않을 수 있고 메일함별 UID는 메일함 사이에
     * 겹치므로 식별자로 쓰지 않는다. 같은 수신자·같은 제목이어도 저장된 메일이 다르면 다른 메일이다. 한 번에 여러 통이 보이면 GreenMail
     * 수신 시각 순(같으면 배열 순)으로 번호를 붙이고, 번호와 메일 객체는 {@link Received}에 함께 묶여 바뀌지 않는다.
     */
    static List<MimeMessage> unseen(List<com.icegreen.greenmail.store.StoredMessage> stored, Set<MimeMessage> seen) {
        List<com.icegreen.greenmail.store.StoredMessage> fresh = new ArrayList<>();
        for (com.icegreen.greenmail.store.StoredMessage m : stored) {
            if (!seen.contains(m.getMimeMessage())) {
                fresh.add(m);
            }
        }
        fresh.sort(Comparator.comparing(com.icegreen.greenmail.store.StoredMessage::getReceivedDate,
                Comparator.nullsLast(Comparator.naturalOrder())));   // 안정 정렬: 같은 시각은 배열 순서 유지
        List<MimeMessage> out = new ArrayList<>(fresh.size());
        for (com.icegreen.greenmail.store.StoredMessage m : fresh) {
            out.add(m.getMimeMessage());
        }
        return out;
    }

    private static void pollLoop() {
        while (!STOPPED.get()) {
            try {
                Object s = SERVER.get();
                if (s instanceof com.icegreen.greenmail.util.GreenMail server) {
                    List<com.icegreen.greenmail.store.StoredMessage> stored = server.getManagers().getImapHostManager().getAllMessages();
                    synchronized (RECEIVED) {
                        for (MimeMessage m : unseen(stored, SEEN)) {
                            SEEN.add(m);
                            Received r = new Received(RECEIVED.size() + 1, ZonedDateTime.now(CLOCK), m);
                            RECEIVED.add(r);
                            say("#" + r.no() + " received " + TIME.format(r.receivedAt()) + " KST  to=" + recipients(r.message())
                                    + "  subject=" + subject(r.message()));
                        }
                        RECEIVED.notifyAll();
                    }
                }
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                say("poll error (" + e.getClass().getSimpleName() + ")");
            }
        }
    }

    // ---------------------------------------------------------------- 명령

    private static void help() {
        say("commands: list [email] | show <no> | latest <email> | wait <count> <seconds> | help | quit");
    }

    private static void commandLoop() throws IOException, InterruptedException {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            String[] p = line.trim().split("\\s+");
            String cmd = p[0].toLowerCase(Locale.ROOT);
            switch (cmd) {
                case "" -> { }
                case "help" -> help();
                case "list" -> list(p.length > 1 ? p[1] : null);
                case "show" -> show(p);
                case "latest" -> latest(p);
                case "wait" -> waitFor(p);
                case "quit", "exit" -> {
                    return;
                }
                default -> say("unknown command: " + cmd);
            }
        }
        say("stdin closed; still receiving. Press Ctrl+C to stop.");
        new CountDownLatch(1).await();
    }

    private static List<Received> snapshot() {
        synchronized (RECEIVED) {
            return List.copyOf(RECEIVED);
        }
    }

    private static void list(String email) {
        List<Received> all = snapshot();
        int shown = 0;
        for (Received r : all) {
            String to = recipients(r.message());
            if (email != null && !to.toLowerCase(Locale.ROOT).contains(email.toLowerCase(Locale.ROOT))) {
                continue;
            }
            boolean newer = all.stream().anyMatch(o -> o.no() > r.no() && recipients(o.message()).equals(to)
                    && subject(o.message()).equals(subject(r.message())));
            say(String.format("#%d  %s KST  to=%s  subject=%s  [%s]", r.no(), TIME.format(r.receivedAt()), to,
                    subject(r.message()), newer ? "older: a newer mail with the same subject exists" : "latest"));
            shown++;
        }
        say(shown + " mail(s)" + (email == null ? "" : " for " + email) + ", " + all.size() + " in total");
    }

    private static void show(String[] p) {
        if (p.length < 2) {
            say("usage: show <no>");
            return;
        }
        int no;
        try {
            no = Integer.parseInt(p[1].replace("#", ""));
        } catch (NumberFormatException e) {
            say("usage: show <no>");
            return;
        }
        snapshot().stream().filter(r -> r.no() == no).findFirst()
                .ifPresentOrElse(ManualSmtpReceiver::print, () -> say("no mail #" + no));
    }

    private static void latest(String[] p) {
        if (p.length < 2) {
            say("usage: latest <email>");
            return;
        }
        String email = p[1].toLowerCase(Locale.ROOT);
        List<Received> all = snapshot();
        for (int i = all.size() - 1; i >= 0; i--) {
            if (recipients(all.get(i).message()).toLowerCase(Locale.ROOT).contains(email)) {
                print(all.get(i));
                return;
            }
        }
        say("no mail for " + p[1]);
    }

    private static void waitFor(String[] p) throws InterruptedException {
        if (p.length < 3) {
            say("usage: wait <count> <seconds>");
            return;
        }
        int count = Integer.parseInt(p[1]);
        long deadline = System.nanoTime() + Long.parseLong(p[2]) * 1_000_000_000L;
        synchronized (RECEIVED) {
            while (RECEIVED.size() < count && System.nanoTime() < deadline) {
                RECEIVED.wait(Math.max(1, (deadline - System.nanoTime()) / 1_000_000));
            }
            say("wait: " + RECEIVED.size() + " mail(s) received (wanted " + count + ")");
        }
    }

    /** 사용자가 요청할 때만: 본문에는 인증·재설정 링크(토큰)가 있다. 이 출력을 증거·문서·Git에 붙이지 않는다 */
    private static void print(Received r) {
        MimeMessage m = r.message();
        say("----- mail #" + r.no() + " (contains a one-time link; do not paste into evidence, docs or Git) -----");
        OUT.println("Received: " + TIME.format(r.receivedAt()) + " KST");
        OUT.println("From: " + addresses(m, true));
        OUT.println("To: " + recipients(m));
        OUT.println("Subject: " + subject(m));
        OUT.println();
        OUT.println(body(m));
        say("----- end of mail #" + r.no() + " -----");
    }

    // ---------------------------------------------------------------- 메일 읽기

    private static String recipients(MimeMessage m) {
        return addresses(m, false);
    }

    private static String addresses(MimeMessage m, boolean from) {
        try {
            Address[] a = from ? m.getFrom() : m.getRecipients(Message.RecipientType.TO);
            if (a == null || a.length == 0) {
                return "-";
            }
            List<String> out = new ArrayList<>();
            for (Address x : a) {
                out.add(x.toString());
            }
            return String.join(",", out);
        } catch (MessagingException e) {
            return "(unreadable)";
        }
    }

    private static String subject(MimeMessage m) {
        try {
            String s = m.getSubject();
            return s == null ? "-" : s;
        } catch (MessagingException e) {
            return "(unreadable)";
        }
    }

    private static String body(MimeMessage m) {
        try {
            Object c = m.getContent();
            if (c instanceof String s) {
                return s;
            }
            if (c instanceof Multipart mp) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < mp.getCount(); i++) {
                    BodyPart part = mp.getBodyPart(i);
                    if (part.isMimeType("text/*") && part.getContent() instanceof String s) {
                        sb.append(s).append(System.lineSeparator());
                    }
                }
                return sb.toString();
            }
            return "(non-text content: " + m.getContentType() + ")";
        } catch (MessagingException | IOException e) {
            return "(unreadable body: " + e.getClass().getSimpleName() + ")";
        }
    }

    private static void say(String s) {
        OUT.println("manual-smtp: " + s);
    }
}
