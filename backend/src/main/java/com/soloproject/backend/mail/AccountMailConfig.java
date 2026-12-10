package com.soloproject.backend.mail;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mail.javamail.JavaMailSender;

/**
 * 계정 메일 구성 (PX X2, SPEC §10.2 운영 안전).
 * <ul>
 *   <li>{@code app.mail.sender=smtp}(기본 application.yml)면 SMTP 구현을 만든다. Spring Boot는 {@code spring.mail.host}가 있을 때만
 *       {@link JavaMailSender}를 만들므로, 호스트가 없으면 이 빈을 만들 수 없어 기동이 실패한다(fail-closed).</li>
 *   <li>다른 값이면 운영 코드에는 구현이 없다. 자동 테스트만 {@code capture}로 두고 테스트 소스의 캡처 구현을 등록한다.
 *       구현이 하나도 없으면 {@link AccountMailDispatcher}를 만들 수 없어 기동이 실패한다. 링크를 로그에 쓰는 개발용 구현은 없다.</li>
 *   <li>기동 때 SMTP 연결을 시험하지 않는다({@code spring.mail.test-connection=false}).</li>
 * </ul>
 */
@Configuration
@EnableConfigurationProperties(AccountMailProperties.class)
public class AccountMailConfig {

    public static final String SENDER_PROPERTY = "app.mail.sender";
    public static final String SMTP = "smtp";

    @Bean
    @ConditionalOnProperty(name = SENDER_PROPERTY, havingValue = SMTP)
    public AccountMailSender smtpAccountMailSender(JavaMailSender mailSender, AccountMailProperties props) {
        return new SmtpAccountMailSender(mailSender, props.mail().from());
    }
}
