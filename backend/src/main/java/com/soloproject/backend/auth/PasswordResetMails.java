package com.soloproject.backend.auth;

import org.springframework.stereotype.Component;

import com.soloproject.backend.account.AccountTokenPurpose;
import com.soloproject.backend.account.IssuedAccountToken;
import com.soloproject.backend.mail.AccountMail;
import com.soloproject.backend.mail.AccountMailProperties;

/**
 * 비밀번호 재설정 메일 제목·본문 (PX X4, SPEC §10.2·§10.4 S7, 2026-12-10 사용자 확정 FinScope 문구). 일반 텍스트이며 발신 주소는 기존
 * {@code app.mail.from}을 그대로 쓴다.
 * <ul>
 *   <li>재설정 메일: 링크는 설정의 {@code app.frontend.base-url}로만 만든다({@link AccountMailProperties.Frontend#link}, 요청 Host·Forwarded
 *       헤더 미사용). 토큰은 URL 프래그먼트({@code #token=})로만 넣는다.</li>
 *   <li>성공 안내 메일: 비밀번호·토큰·링크를 넣지 않는다.</li>
 * </ul>
 * 만든 메일은 메모리에만 두고 로그에 남기지 않는다({@link AccountMail#toString()}이 값을 가린다).
 */
@Component
public class PasswordResetMails {

    /** 공식 서비스명 (2026-12-10 사용자 확정). 내부 프로젝트 식별자(soloProject)는 바꾸지 않는다 */
    public static final String SERVICE_NAME = "FinScope";

    public static final String RESET_SUBJECT = "[" + SERVICE_NAME + "] 비밀번호 재설정 안내";
    public static final String SUCCESS_SUBJECT = "[" + SERVICE_NAME + "] 비밀번호가 변경되었습니다";

    /** 실패 로그의 목적 값 (SPEC §10.2) */
    public static final String RESET_LOG_PURPOSE = AccountTokenPurpose.PASSWORD_RESET.name();
    public static final String SUCCESS_LOG_PURPOSE = "RESET_SUCCESS_NOTICE";

    private static final String GREETING = "안녕하세요. " + SERVICE_NAME + "입니다.";
    private static final String NO_REPLY = "본 메일은 발신 전용입니다.";

    private final AccountMailProperties.Frontend frontend;

    public PasswordResetMails(AccountMailProperties properties) {
        this.frontend = properties.frontend();
    }

    /** 재설정 링크 메일. 토큰 id만 실패 로그에 남을 수 있다 */
    public AccountMail resetLink(String to, IssuedAccountToken token) {
        if (token.purpose() != AccountTokenPurpose.PASSWORD_RESET) {
            throw new IllegalArgumentException("password reset mail needs a PASSWORD_RESET token");
        }
        long minutes = AccountTokenPurpose.PASSWORD_RESET.validity().toMinutes();
        String body = String.join("\n",
                GREETING,
                "",
                "비밀번호 재설정이 요청되었습니다.",
                "아래 링크를 통해 새로운 비밀번호를 설정해 주세요.",
                "",
                frontend.link(AccountTokenPurpose.PASSWORD_RESET, token.rawToken()),
                "",
                "재설정 링크는 발급 후 " + minutes + "분 동안 유효하며 한 번만 사용할 수 있습니다.",
                "본인이 요청하지 않았다면 이 메일을 무시해 주세요.",
                "",
                NO_REPLY,
                "");
        return new AccountMail(to, RESET_SUBJECT, body, RESET_LOG_PURPOSE, token.id());
    }

    /** 재설정 성공 안내 메일 (S7). 비밀번호·토큰·링크 없음, 토큰 id 없음 */
    public AccountMail resetSuccessNotice(String to) {
        String body = String.join("\n",
                GREETING,
                "",
                "계정의 비밀번호가 정상적으로 재설정되었습니다.",
                "보안을 위해 기존 로그인 세션의 인증 토큰은 무효화되었습니다.",
                "본인이 변경하지 않았다면 즉시 비밀번호를 다시 재설정해 주세요.",
                "",
                NO_REPLY,
                "");
        return new AccountMail(to, SUCCESS_SUBJECT, body, SUCCESS_LOG_PURPOSE, null);
    }
}
