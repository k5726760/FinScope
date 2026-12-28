package com.soloproject.backend.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.soloproject.backend.account.AccountTokenCodec;
import com.soloproject.backend.auth.dto.PasswordResetConfirmRequest;
import com.soloproject.backend.auth.dto.PasswordResetRequest;
import com.soloproject.backend.auth.dto.PasswordResetVerificationRequest;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

/**
 * 비밀번호 재설정 오케스트레이션 (PX X4, SPEC §10.3·§10.4 R11·R13·S7, API §9.2). <b>트랜잭션을 열지 않는다</b>(BCrypt는 트랜잭션 밖, AGENTS §2).
 * 전체·IP 요청 제한과 형식 검증은 컨트롤러 앞단({@code @RateLimited}·{@code @Valid})에서 이미 끝났다.
 * <ul>
 *   <li>요청: 쓰기 트랜잭션({@link PasswordResetWriter#issue})을 {@link AccountLockTimeout#run}으로 감싼다. <b>이 API에 한해</b> 그
 *       변환 결과인 {@code 503 RESOURCE_BUSY}(원인 SQLSTATE 55P03, 트랜잭션은 이미 전체 롤백됨)만 같은 {@code 202}로 처리하고 민감정보 없는
 *       WARN을 남긴다(2026-12-10 사용자 확정, 재시도 없음). 그 밖의 예외(500 등)는 그대로 전파한다.</li>
 *   <li>링크 확인: 확인과 같은 발급 형식 검사와 사전 조회만 한다. 잠금·소비·갱신·BCrypt·메일이 없고, 이 결과는 확인의 검사를 대신하지 않는다.</li>
 *   <li>확인: 발급 형식(43자 Base64URL)이 아니면 DB·BCrypt 없이 INVALID_TOKEN → 잠그지 않는 사전 조회로 후보가 없으면 BCrypt 없이
 *       INVALID_TOKEN → 잠금 밖에서 새 해시 계산 → 쓰기 트랜잭션에서 다시 확인·소비({@link PasswordResetWriter#confirm}). 55P03은 기존대로
 *       503이다. 실패 원인은 응답·로그에서 구분하지 않는다.</li>
 * </ul>
 * 이메일·토큰·비밀번호·해시를 로그·예외 메시지·응답에 넣지 않는다.
 */
@Service
public class PasswordResetService {

    private static final Logger log = LoggerFactory.getLogger(PasswordResetService.class);

    static final String REQUEST_OPERATION = "passwordResetRequest";
    static final String CONFIRM_OPERATION = "passwordResetConfirm";

    private final PasswordEncoder passwordEncoder;
    private final AccountLockTimeout accountLockTimeout;
    private final PasswordResetWriter writer;

    public PasswordResetService(PasswordEncoder passwordEncoder, AccountLockTimeout accountLockTimeout, PasswordResetWriter writer) {
        this.passwordEncoder = passwordEncoder;
        this.accountLockTimeout = accountLockTimeout;
        this.writer = writer;
    }

    /** 결과와 관계없이 호출자는 같은 202를 준다. 잠금 대기 초과(55P03)만 여기서 흡수한다 */
    public void request(PasswordResetRequest request) {
        try {
            accountLockTimeout.runVoid(REQUEST_OPERATION, () -> writer.issue(request.email()));
        } catch (ApiException e) {
            if (e.errorCode() != ErrorCode.RESOURCE_BUSY) {
                throw e;
            }
            // 토큰 미발급·기존 토큰 유지·메일 없음(트랜잭션 전체 롤백 뒤). 이메일·사용자 id는 남기지 않는다
            log.warn("password reset request not issued reason=LOCK_TIMEOUT");
        }
    }

    /** 지금 쓸 수 있는 링크인지만 본다. 아무것도 바꾸지 않는다 */
    public void verify(PasswordResetVerificationRequest request) {
        requireCandidate(request.token());
    }

    /** 성공하면 해시·token_version·이메일 인증 시각이 바뀌고 성공 안내 메일이 커밋 후 등록된다 */
    public void confirm(PasswordResetConfirmRequest request) {
        String rawToken = request.token();
        requireCandidate(rawToken);
        String newHash = passwordEncoder.encode(request.newPassword());   // 원문 그대로 (trim·정규화 없음)
        accountLockTimeout.runVoid(CONFIRM_OPERATION, () -> writer.confirm(rawToken, newHash));
    }

    /** 발급 형식이 아니거나 후보가 없으면 INVALID_TOKEN. 원인은 구분하지 않는다 */
    private void requireCandidate(String rawToken) {
        if (!isIssuableFormat(rawToken) || !writer.hasCandidate(rawToken)) {
            throw PasswordResetWriter.invalidToken();
        }
    }

    /** 발급할 수 있는 토큰 형식: Base64URL(패딩 없음) 정확히 43자. 아니면 어떤 토큰과도 맞지 않는다 */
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
