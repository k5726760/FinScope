package com.soloproject.backend.auth;

import java.util.UUID;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.auth.dto.LoginRequest;
import com.soloproject.backend.auth.dto.SignupRequest;
import com.soloproject.backend.auth.dto.TokenResponse;
import com.soloproject.backend.auth.dto.UserResponse;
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
    /** 없는 이메일로 로그인할 때도 BCrypt 비교를 한 번 해서 응답 시간으로 가입 여부가 드러나지 않게 한다. */
    private final String dummyHash;

    public AuthService(UserRepository users, PasswordEncoder passwordEncoder, JwtTokenService tokens) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.tokens = tokens;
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

    /** 이메일이 없거나 비밀번호가 틀리면 둘 다 401 INVALID_CREDENTIALS (구분하지 않는다) */
    @Transactional(readOnly = true)
    public TokenResponse login(LoginRequest request) {
        User user = users.findByEmailIgnoringCase(request.email()).orElse(null);
        String hash = user == null ? dummyHash : user.getPasswordHash();
        boolean matches = passwordEncoder.matches(request.password(), hash);
        if (user == null || !matches) {
            throw new ApiException(ErrorCode.INVALID_CREDENTIALS);
        }
        JwtTokenService.IssuedToken token = tokens.issue(user.getId());
        return TokenResponse.bearer(token.value(), token.expiresInSeconds());
    }

    /** 토큰은 유효하지만 사용자가 없으면 401 UNAUTHORIZED */
    @Transactional(readOnly = true)
    public UserResponse me(long userId) {
        return users.findById(userId)
                .map(UserResponse::from)
                .orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));
    }
}
