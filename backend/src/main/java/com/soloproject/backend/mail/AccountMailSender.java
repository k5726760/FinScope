package com.soloproject.backend.mail;

/**
 * 계정 메일 발송 (PX X2, SPEC §10.2 발송 구조). 비즈니스 로직은 이 인터페이스에 직접 의존하지 않고 {@link AccountMailDispatcher}로
 * 커밋 후에 보낸다. 운영 구현은 {@link SmtpAccountMailSender} 하나이고, 자동 테스트는 테스트 소스의 인메모리 캡처 구현만 쓴다.
 * 링크를 로그에 쓰는 개발용 구현은 만들지 않는다. 구현이 없으면 기동이 실패한다(fail-closed).
 * <p>
 * 구현은 실패를 예외로 알린다. 예외 메시지에는 수신 주소가 들어갈 수 있으므로 호출자({@link AccountMailDispatcher})는 예외 클래스
 * 이름만 기록한다. 재시도하지 않는다.
 */
public interface AccountMailSender {

    void send(AccountMail mail);
}
