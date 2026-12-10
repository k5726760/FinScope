package com.soloproject.backend.support;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import com.soloproject.backend.mail.AccountMail;
import com.soloproject.backend.mail.AccountMailSender;

/**
 * 자동 테스트 전용 인메모리 메일 캡처 (PX X2, SPEC §10.2 R18). 실제 SMTP에 접속하지 않는다. 운영 코드에는 이 구현이 없고,
 * 통합 테스트 기반({@link PostgresIntegrationTest})이 {@code app.mail.sender=capture}와 함께 등록한다. 테스트마다 {@link #clear()}로 비운다.
 * 보낸 메일은 테스트 안에서만 확인하고 증거 파일·로그로 내보내지 않는다.
 */
public class CapturingAccountMailSender implements AccountMailSender {

    private final List<AccountMail> sent = new CopyOnWriteArrayList<>();
    private volatile Consumer<AccountMail> behavior = m -> { };
    private volatile CountDownLatch delivered = new CountDownLatch(0);

    @Override
    public void send(AccountMail mail) {
        behavior.accept(mail);   // 실패 주입: 예외를 던지면 기록하지 않는다
        sent.add(mail);
        delivered.countDown();
    }

    public List<AccountMail> sent() {
        return List.copyOf(sent);
    }

    /** 다음 발송 동작(예외 주입·대기)을 바꾼다 */
    public void behavior(Consumer<AccountMail> behavior) {
        this.behavior = behavior == null ? m -> { } : behavior;
    }

    /** 앞으로 {@code count}통이 기록될 때까지 기다리는 준비 */
    public void expect(int count) {
        this.delivered = new CountDownLatch(count);
    }

    public boolean awaitDelivered(long seconds) throws InterruptedException {
        return delivered.await(seconds, TimeUnit.SECONDS);
    }

    public void clear() {
        sent.clear();
        behavior = m -> { };
        delivered = new CountDownLatch(0);
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Config {
        @Bean
        public CapturingAccountMailSender capturingAccountMailSender() {
            return new CapturingAccountMailSender();
        }
    }
}
