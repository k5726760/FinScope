package com.soloproject.backend.auth;

import org.springframework.stereotype.Service;
import com.soloproject.backend.account.AccountTokenCodec;
import com.soloproject.backend.auth.dto.EmailVerificationConfirmRequest;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

/**
 * 이메일 인증 오케스트레이션 (PX X5, SPEC §10.3·§10.4 R12, API §9.2). <b>트랜잭션을 열지 않는다</b>. 전체·IP 요청 제한과 형식 검증은 컨트롤러
 * 앞단({@code @RateLimited}·{@code @Valid})에서 이미 끝났다. 쓰기 트랜잭션은 {@link AccountLockTimeout#run}으로 감싸 55P03만
 * {@code 503 RESOURCE_BUSY}·{@code Retry-After: 5}로 바꾼다. 재설정 요청의 "55P03 → 202" 예외는 여기 적용하지 않는다(재요청은 인증된
 * 본인 요청이라 계정 존재를 숨길 필요가 없다).
 * <p>
 * 이메일·토큰·링크를 로그·예외 메시지·응답에 넣지 않는다.
 */
@Service
public class EmailVerificationService {

    static final String REQUEST_OPERATION = "emailVerificationRequest";
    static final String CONFIRM_OPERATION = "emailVerificationConfirm";

    /** 60초 간격 제한에만 걸렸을 때의 사용자 안내 (2026-12-11 사용자 확정) */
    public static final String INTERVAL_LIMIT_MESSAGE = "1분 후 다시 요청해 주세요.";
    /** 최근 1시간 3회 한도에 걸렸을 때의 사용자 안내. 두 제한에 함께 걸리면 이 문구가 우선이다 (2026-12-11 사용자 확정) */
    public static final String HOURLY_LIMIT_MESSAGE = "1시간 이후 다시 요청해 주세요.";

    private final AccountLockTimeout accountLockTimeout;
    private final EmailVerificationWriter writer;

    public EmailVerificationService(AccountLockTimeout accountLockTimeout, EmailVerificationWriter writer) {
        this.accountLockTimeout = accountLockTimeout;
        this.writer = writer;
    }

    /**
     * 인증 메일 재요청.
     *
     * @return 새 메일을 발급했으면 true(호출자는 202), 이미 인증된 사용자면 false(호출자는 204)
     * @throws ApiException 사용자별 발급 제한이면 {@code 429 TOO_MANY_REQUESTS} + 실제 다음 발급 가능 시각까지의 {@code Retry-After}
     */
    public boolean request(long userId) {
        EmailVerificationWriter.ResendResult result =
                accountLockTimeout.run(REQUEST_OPERATION, () -> writer.resend(userId));
        return switch (result.status()) {
            case ISSUED -> true;
            case ALREADY_VERIFIED -> false;
            // 제한 종류별 확정 문구(2026-12-11, 둘 다면 1시간 문구)와 실제 남은 초의 Retry-After. 코드·상태는 공통 TOO_MANY_REQUESTS 그대로
            case LIMITED -> throw ApiException.withRetryAfter(ErrorCode.TOO_MANY_REQUESTS, limitMessage(result.limit()),
                    result.retryAfterSeconds());
        };
    }

    /** 사용자별 발급 제한 종류의 확정 안내 문구. 1시간 한도가 간격 제한보다 우선한다({@link EmailVerificationWriter#evaluate}가 종류를 정한다) */
    static String limitMessage(EmailVerificationWriter.LimitKind kind) {
        return switch (kind) {
            case HOURLY -> HOURLY_LIMIT_MESSAGE;
            case INTERVAL -> INTERVAL_LIMIT_MESSAGE;
        };
    }

    /** 인증 확인. 발급 형식(43자 Base64URL)이 아니면 DB 없이 INVALID_TOKEN, 아니면 쓰기 트랜잭션에서 확인·소비한다 */
    public void confirm(EmailVerificationConfirmRequest request) {
        String rawToken = request.token();
        if (!isIssuableFormat(rawToken)) {
            throw EmailVerificationWriter.invalidToken();
        }
        accountLockTimeout.runVoid(CONFIRM_OPERATION, () -> writer.confirm(rawToken));
    }

    /**
     * 발급할 수 있는 토큰 형식: Base64URL(패딩 없음) 정확히 {@value AccountTokenCodec#RAW_TOKEN_LENGTH}자. X4의 같은 검사
     * ({@code PasswordResetService.isIssuableFormat})와 같은 규칙이지만, 기능 간 결합과 X4 운영 코드 변경을 피하려고 따로 둔다.
     */
    static boolean isIssuableFormat(String rawToken) {
        if (rawToken == null || rawToken.length() != AccountTokenCodec.RAW_TOKEN_LENGTH) {
            return false;
        }
        for (int i = 0; i < rawToken.length(); i++) {
            char c = rawToken.charAt(i);
            boolean base64Url = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!base64Url) {
                return false;
            }
        }
        return true;
    }
}
