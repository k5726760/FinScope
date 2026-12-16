package com.soloproject.backend.auth;

import java.util.UUID;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.auth.dto.LoginRequest;
import com.soloproject.backend.auth.dto.MeResponse;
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
    /** PX X5: 회원가입 최초 이메일 인증 토큰 발급·커밋 후 메일 등록 (같은 회원가입 트랜잭션) */
    private final EmailVerificationWriter emailVerification;
    /** 없는 이메일로 로그인할 때도 BCrypt 비교를 한 번 해서 응답 시간으로 가입 여부가 드러나지 않게 한다. */
    private final String dummyHash;

    public AuthService(UserRepository users, PasswordEncoder passwordEncoder, JwtTokenService tokens,
                       AccountLockTimeout lockTimeout, EmailVerificationWriter emailVerification) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.tokens = tokens;
        this.lockTimeout = lockTimeout;
        this.emailVerification = emailVerification;
        this.dummyHash = passwordEncoder.encode(UUID.randomUUID().toString());
    }

    /**
     * 회원가입 중복 이메일 안내 (2026-12-11 사용자 확정). 코드·상태는 기존 {@code 409 EMAIL_ALREADY_EXISTS} 그대로이고 이 응답의 문구만 정한다.
     * {@code EMAIL_ALREADY_EXISTS}는 회원가입에서만 쓴다.
     */
    public static final String DUPLICATE_EMAIL_MESSAGE = "이미 등록된 이메일입니다. 다른 이메일을 입력해 주세요.";

    /**
     * 이미 있는 이메일(대소문자 무시)이면 409 EMAIL_ALREADY_EXISTS. PX X5(SPEC §10.4 R12): 같은 트랜잭션에서 새 사용자 행을 잠그고 최초
     * 이메일 인증 토큰을 발급하며, 인증 메일은 커밋 후에만 큐에 넣는다. 토큰 발급 등 DB 오류는 가입 전체 롤백(공통 500, 메일 없음)이고
     * 409로 바꾸지 않는다(409는 INSERT 0건일 때만). 커밋 후 메일 큐 등록·SMTP 실패는 가입 결과(201)를 바꾸지 않는다. 응답은 기존 그대로다.
     * PY Y1: 검증을 통과한 선택 닉네임(정규화 값, 미등록이면 NULL)을 같은 INSERT로 넣는다. 닉네임은 이메일 인증·로그인·역할과 무관하다.
     */
    @Transactional
    public UserResponse signup(SignupRequest request) {
        String hash = passwordEncoder.encode(request.password());
        if (users.insertIfEmailAvailable(request.email(), hash, request.normalizedNickname()) == 0) {
            throw new ApiException(ErrorCode.EMAIL_ALREADY_EXISTS, DUPLICATE_EMAIL_MESSAGE);
        }
        User user = users.findByEmailIgnoringCase(request.email())
                .orElseThrow(() -> new IllegalStateException("inserted user not found"));
        emailVerification.issueAtSignup(user.getId(), user.getEmail());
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
     * 토큰은 유효하지만 사용자가 없으면 401 UNAUTHORIZED. PX X1부터 role·emailVerified를, PY Y1부터 nickname과 ETag용 profile_version을
     * 함께 준다. 이 업무 조회는 요청당 인증 조회(AuthenticatedUserConverter)와 별개다.
     */
    @Transactional(readOnly = true)
    public MeResponse me(long userId) {
        return users.findById(userId)
                .map(MeResponse::from)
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
