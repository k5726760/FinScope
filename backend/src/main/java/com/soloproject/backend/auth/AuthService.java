package com.soloproject.backend.auth;

import java.util.UUID;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.auth.dto.LoginRequest;
import com.soloproject.backend.auth.dto.SignupRequest;
import com.soloproject.backend.auth.dto.TokenResponse;
import com.soloproject.backend.auth.dto.UserResponse;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.security.JwtTokenService;
import com.soloproject.backend.user.User;
import com.soloproject.backend.user.UserRepository;

@Service
public class AuthService {

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenService tokens;
    private final AccountLockTimeout lockTimeout;
    /** 없는 이메일로 로그인할 때도 BCrypt 비교를 한 번 해서 응답 시간으로 가입 여부가 드러나지 않게 한다. */
    private final String dummyHash;

    public AuthService(UserRepository users, PasswordEncoder passwordEncoder, JwtTokenService tokens,
                       AccountLockTimeout lockTimeout) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.tokens = tokens;
        this.lockTimeout = lockTimeout;
        this.dummyHash = passwordEncoder.encode(UUID.randomUUID().toString());
    }

    /** 이미 있는 이메일(대소문자 무시)이면 409 EMAIL_ALREADY_EXISTS */
    @Transactional
    public UserResponse signup(SignupRequest request) {
        String hash = passwordEncoder.encode(request.password());
        if (users.insertIfEmailAvailable(request.email(), hash) == 0) {
            throw new ApiException(ErrorCode.EMAIL_ALREADY_EXISTS);
        }
        User user = users.findByEmailIgnoringCase(request.email())
                .orElseThrow(() -> new IllegalStateException("inserted user not found"));
        return UserResponse.from(user);
    }

    /**
     * 이메일이 없거나 비밀번호가 틀리면 둘 다 401 INVALID_CREDENTIALS (구분하지 않는다).
     * <p>
     * PX X1 (SPEC §10.1 로그인 경쟁 방지, AGENTS §2 "BCrypt는 트랜잭션 밖"): 트랜잭션을 열지 않는다. 이메일 조회 SELECT 한 번으로
     * id·password_hash·token_version을 함께 읽고(조회가 끝나면 그 연결은 바로 반납된다), BCrypt 비교에 성공하면 <b>그때 읽은</b>
     * token_version으로 ver를 넣는다. 검증 뒤 버전을 다시 읽지 않는다. 엔티티의 모든 필드는 기본 컬럼이라 지연 로딩이 없다.
     * 그 사이 비밀번호 변경·모든 기기 로그아웃으로 버전이 올랐다면 발급된 토큰은 다음 요청의 인증 조회에서 401이 된다.
     */
    public TokenResponse login(LoginRequest request) {
        User user = users.findByEmailIgnoringCase(request.email()).orElse(null);
        String hash = user == null ? dummyHash : user.getPasswordHash();
        boolean matches = passwordEncoder.matches(request.password(), hash);
        if (user == null || !matches) {
            throw new ApiException(ErrorCode.INVALID_CREDENTIALS);
        }
        JwtTokenService.IssuedToken token = tokens.issue(user.getId(), user.getTokenVersion());
        return TokenResponse.bearer(token.value(), token.expiresInSeconds());
    }

    /**
     * 토큰은 유효하지만 사용자가 없으면 401 UNAUTHORIZED. PX X1부터 role·emailVerified를 함께 준다.
     * 이 업무 조회는 요청당 인증 조회(AuthenticatedUserConverter)와 별개다.
     */
    @Transactional(readOnly = true)
    public UserResponse me(long userId) {
        return users.findById(userId)
                .map(UserResponse::withAuthState)
                .orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));
    }

    /**
     * 모든 기기 로그아웃 (SPEC §10.4 S6, PX X1): token_version + 1. 현재 토큰도 무효가 된다.
     * <ol>
     *   <li>{@code SET LOCAL lock_timeout = '5s'} (첫 문장, SPEC §10.8)</li>
     *   <li>① users {@code FOR NO KEY UPDATE} (없으면 401)</li>
     *   <li>{@code token_version = token_version + 1}</li>
     * </ol>
     * ledger_version·analysis_version을 바꾸지 않고 Outbox 이벤트를 만들지 않는다(SPEC §10.1 분석 버전과 분리).
     * 잠금 대기 초과(55P03)는 이 트랜잭션이 롤백된 뒤 바깥의 {@link AccountLockTimeout#run}이 503으로 바꾼다.
     */
    @Transactional
    public void logoutAll(long userId) {
        lockTimeout.apply();
        users.lockForAccountUpdate(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));
        if (users.incrementTokenVersion(userId) != 1) {
            throw new IllegalStateException("token_version update affected unexpected rows");
        }
    }
}
