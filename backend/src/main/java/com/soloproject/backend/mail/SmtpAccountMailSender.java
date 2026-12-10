package com.soloproject.backend.mail;

import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

/**
 * SMTP 구현 (PX X2, SPEC §10.2 D3). Spring Boot가 {@code spring.mail.*}로 만든 {@link JavaMailSender}를 쓴다. 연결·읽기·쓰기
 * 타임아웃은 각 5초({@code spring.mail.properties.mail.smtp.*}, 2026-12-10 확정)이며 이 호출은 항상 트랜잭션 밖의 메일 전용 작업자
 * 스레드에서 실행된다. 기동 때 SMTP 연결을 확인하지 않는다({@code spring.mail.test-connection=false}).
 * 이 클래스는 로그를 남기지 않는다(실패는 예외로 알리고 {@link AccountMailDispatcher}가 클래스 이름만 기록).
 */
public class SmtpAccountMailSender implements AccountMailSender {

    private final JavaMailSender mailSender;
    private final String from;

    public SmtpAccountMailSender(JavaMailSender mailSender, String from) {
        this.mailSender = mailSender;
        this.from = from;
    }

    @Override
    public void send(AccountMail mail) {
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(mail.to());
        message.setSubject(mail.subject());
        message.setText(mail.body());
        mailSender.send(message);
    }
}
