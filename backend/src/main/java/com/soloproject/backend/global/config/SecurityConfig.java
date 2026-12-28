package com.soloproject.backend.global.config;

import java.time.Clock;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.AndRequestMatcher;
import org.springframework.security.web.util.matcher.NegatedRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

import com.soloproject.backend.global.security.AuthenticatedUserConverter;
import com.soloproject.backend.global.security.EmailVerifiedAuthorizationManager;
import com.soloproject.backend.global.security.JsonSecurityErrorHandler;
import com.soloproject.backend.maintenance.MaintenanceGateFilter;
import com.soloproject.backend.maintenance.ServiceModeCache;

/**
 * 보안 설정 (API §1.4, §2).
 * - REST API라 CSRF·세션·폼 로그인을 쓰지 않는다(STATELESS). 인증은 JWT Bearer 토큰만.
 * - 회원가입·로그인·헬스체크·API 문서만 인증 없이 허용하고 나머지는 인증이 필요하다.
 * (기존 "모든 요청 허용" 초기 설정을 P1 명세에 맞게 교체함)
 * <p>
 * PX X1 (SPEC §10.1): JWT 검증 뒤 {@link AuthenticatedUserConverter}가 요청당 users를 1회 읽어 ver·역할을 확인한다.
 * 관리자 API({@value #ADMIN_PATHS})는 현재 DB 역할이 ROLE_ADMIN이어야 하고 아니면 403이다. 관리자 API 자체는 X7에서 만든다.
 * <p>
 * PX X6 (SPEC §10.4, 2026-12-11 U2 확정): {@value #ME_PATHS} 아래는 <b>기본적으로</b> JWT 인증 + 이메일 인증 완료가 필요하다
 * ({@link EmailVerifiedAuthorizationManager}, 미인증이면 403 EMAIL_NOT_VERIFIED). 이메일 인증 예외는 정확한 메서드·경로 조합
 * ({@link #EMAIL_VERIFICATION_EXEMPT}, X6 3개 → PY Y1 4개 → PY Y2 6개 → PY Y3 7개 → 현재 비밀번호 확인 8개)뿐이고 이 예외도 JWT 인증은 필요하다. 규칙 순서는 공개 → 이메일 인증 예외(JWT만) → /me 기본 보호
 * → 관리자 → 나머지 JWT다. 새 /me 하위 API는 자동으로 이메일 인증이 필요하며, 비금융 API를 그 아래에 둘 때는 예외 여부를 명시적으로
 * 결정한다. 기본 보호라서 미인증 사용자가 없는 /me 하위 경로나 지원하지 않는 메서드를 부르면 404·405 대신 403을 받을 수 있다.
 * 판정 순서는 401(JWT·사용자 조회) → (X9 점검 503 자리) → 403 → 404(서비스의 user_id 조건 조회)다.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    /** BCrypt(cost 10) (API §2.1) */
    public static final int BCRYPT_STRENGTH = 10;

    /** API 문서 경로 (springdoc). 문서가 켜졌을 때(로컬 프로필)만 인증 없이 연다. */
    static final String[] API_DOC_PATHS = {"/v3/api-docs", "/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html"};

    /** H2 콘솔 경로 (application-h2.yml의 spring.h2.console.path와 같다) */
    static final String H2_CONSOLE_PATH = "/h2-console/**";

    /** 관리자 API 경로 (API §9.3, X7에서 구현). X1은 권한 규칙만 준비한다 */
    static final String ADMIN_PATHS = "/api/v1/admin/**";

    /** PX X4 비밀번호 재설정 요청 (인증 불필요, API §9.2) */
    public static final String PASSWORD_RESET_REQUEST_PATH = "/api/v1/auth/password-reset/request";
    /** 비밀번호 재설정 링크 확인 (인증 불필요, API §9.2). 토큰을 소비하지 않는다 */
    public static final String PASSWORD_RESET_VERIFICATION_PATH = "/api/v1/auth/password-reset/verification";
    /** PX X4 비밀번호 재설정 확인 (인증 불필요, API §9.2) */
    public static final String PASSWORD_RESET_CONFIRM_PATH = "/api/v1/auth/password-reset/confirm";
    /** PX X5 이메일 인증 메일 재요청 (<b>인증 필요</b>, API §9.2). permitAll 목록에 넣지 않는다(아래 anyRequest().authenticated()) */
    public static final String EMAIL_VERIFICATION_REQUEST_PATH = "/api/v1/auth/email-verification/request";
    /** PX X5 이메일 인증 확인 (인증 불필요, API §9.2) */
    public static final String EMAIL_VERIFICATION_CONFIRM_PATH = "/api/v1/auth/email-verification/confirm";

    /** PX X8 공개 공지 목록·상세 (API §9.4, 인증 불필요, GET만) */
    public static final String PUBLIC_NOTICE_LIST_PATH = "/api/v1/notices";
    public static final String PUBLIC_NOTICE_DETAIL_PATH = "/api/v1/notices/{id}";

    /** PX X9 공개 점검 안내·서비스 상태 (API §9.4, 인증 불필요, GET만) */
    public static final String PUBLIC_MAINTENANCE_PATH = "/api/v1/maintenance";
    public static final String PUBLIC_SERVICE_STATUS_PATH = "/api/v1/service-status";
    /** 회원가입 (인증 불필요, X9 점검 차단 대상) */
    public static final String SIGNUP_PATH = "/api/v1/auth/signup";

    /** PX X6 이메일 인증이 기본으로 필요한 경로 (본인 데이터 API 전체, 금융 API 7개 그룹 포함) */
    public static final String ME_PATHS = "/api/v1/me/**";
    /** 내 정보 조회 (X6 이메일 인증 예외, JWT 필요) */
    public static final String ME_PATH = "/api/v1/me";
    /** 모든 기기 로그아웃 (X6 이메일 인증 예외, JWT 필요) */
    public static final String LOGOUT_ALL_PATH = "/api/v1/me/logout-all";
    /** 비밀번호 변경 (X6 이메일 인증 예외, JWT 필요) */
    public static final String PASSWORD_CHANGE_PATH = "/api/v1/me/password";
    /** PY Y2 프로필 사진 조회·등록·삭제 (JWT 필요. GET·DELETE는 이메일 인증 예외, PUT은 이메일 인증 필요, 셋 다 점검 중 차단) */
    public static final String PROFILE_IMAGE_PATH = "/api/v1/me/profile-image";
    /** PY Y3 회원 탈퇴 (JWT 필요, POST만 이메일 인증 예외, 점검 중 차단) */
    public static final String WITHDRAWAL_PATH = "/api/v1/me/withdrawal";
    /** 현재 비밀번호 확인 (JWT 필요, POST만 이메일 인증 예외, 점검 중 차단). 미인증 사용자도 탈퇴할 수 있어 탈퇴와 같은 정책이다 */
    public static final String PASSWORD_VERIFICATION_PATH = "/api/v1/me/password-verification";

    /**
     * PX X6 이메일 인증 예외: 정확한 메서드·경로 조합만 (와일드카드·접두사 없음). JWT 인증은 그대로 필요하다.
     * 예: {@code GET /api/v1/me/password}, {@code POST /api/v1/me}, {@code PUT /api/v1/me/password/x}는 예외가 아니다.
     * PY Y1(SPEC §10.4 U2 PY 주석, 설계 §7.6): 닉네임 수정 {@code PATCH /api/v1/me}를 더해 3 → 4개.
     * PY Y2: 프로필 사진 조회 {@code GET}·삭제 {@code DELETE /api/v1/me/profile-image}를 더해 4 → 6개. 사진 등록 {@code PUT}은 예외가 아니다
     * (이메일 인증 필요). PY Y3: 회원 탈퇴 {@code POST /api/v1/me/withdrawal}를 더해 6 → 7개. 2026-12-24: 현재 비밀번호 확인 {@code POST /api/v1/me/password-verification}을 더해 7 → 8개.
     * 이메일 인증 예외라는 이유로 점검 중 허용되지 않는다(점검 허용은 {@link #MAINTENANCE_ALLOWED}, 독립 목록).
     */
    static final RequestMatcher EMAIL_VERIFICATION_EXEMPT = new OrRequestMatcher(
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, ME_PATH),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, LOGOUT_ALL_PATH),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.PUT, PASSWORD_CHANGE_PATH),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.PATCH, ME_PATH),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, PROFILE_IMAGE_PATH),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.DELETE, PROFILE_IMAGE_PATH),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, WITHDRAWAL_PATH),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, PASSWORD_VERIFICATION_PATH));

    /**
     * PY Y1 점검 허용 목록 (SPEC §10.7 PY 주석, 설계 §7.6): 인증된 {@value #ME_PATHS} 요청 중 점검 {@code ON}·{@code UNKNOWN}에도 허용하는 정확한
     * 메서드·경로 3개. X9의 기존 허용 대상(당시 이메일 인증 예외 3개)과 같고, 이메일 인증 예외 목록과 <b>독립적으로</b> 관리한다.
     */
    static final RequestMatcher MAINTENANCE_ALLOWED = new OrRequestMatcher(
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, ME_PATH),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, LOGOUT_ALL_PATH),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.PUT, PASSWORD_CHANGE_PATH));

    /** PX X6 이메일 인증 기본 보호 범위 ({@value #ME_PATHS}, 모든 메서드) */
    static final RequestMatcher EMAIL_VERIFICATION_REQUIRED = PathPatternRequestMatcher.withDefaults().matcher(ME_PATHS);

    /**
     * PX X9 점검 차단 대상 (SPEC §10.7 접근표). 익명으로 들어오는 회원가입 POST 하나와, 인증된 요청의 {@value #ME_PATHS} 중 점검 허용 3개를 뺀
     * 모든 경로(금융 API, PY Y1 닉네임 수정, PY Y2 프로필 사진 조회·등록·삭제, PY Y3 회원 탈퇴, 현재 비밀번호 확인, 앞으로 생길 /me 하위 업무 API). 관리자·로그인·계정 복구·공개 조회는 대상이 아니다.
     * PY Y1: 빼는 목록을 이메일 인증 예외에서 독립 상수 {@link #MAINTENANCE_ALLOWED}로 바꿨다(이메일 인증 예외가 4개가 되어도 점검 허용은 3개).
     */
    static final RequestMatcher MAINTENANCE_ANONYMOUS_BLOCKED = PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, SIGNUP_PATH);
    static final RequestMatcher MAINTENANCE_AUTHENTICATED_BLOCKED = new AndRequestMatcher(EMAIL_VERIFICATION_REQUIRED,
            new NegatedRequestMatcher(MAINTENANCE_ALLOWED));

    /**
     * H2 콘솔을 인증 없이 열지 (2026-12-04 P6-7d 개선 F3). h2 프로필이 켜져 있고 콘솔 설정도 true일 때만 연다.
     * 다른 프로필에서 콘솔 설정만 true로 바꾸면 콘솔 경로는 일반 API처럼 인증이 필요하다(JWT가 없으면 401).
     */
    static boolean h2ConsoleOpen(Environment env) {
        return env.acceptsProfiles(Profiles.of("h2"))
                && env.getProperty("spring.h2.console.enabled", Boolean.class, false);
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, JsonSecurityErrorHandler errorHandler,
                                                   AuthenticatedUserConverter authenticatedUserConverter,
                                                   EmailVerifiedAuthorizationManager emailVerified,
                                                   ServiceModeCache serviceModeCache, Clock clock,
                                                   @Value("${springdoc.api-docs.enabled:false}") boolean apiDocsEnabled,
                                                   Environment env)
            throws Exception {
        boolean h2Console = h2ConsoleOpen(env);
        http
            .csrf(csrf -> csrf.disable())
            .cors(Customizer.withDefaults()) // WebConfig의 CorsConfigurationSource 사용
            .headers(headers -> headers.frameOptions(frame -> frame.sameOrigin())) // H2 콘솔(h2 프로필)용
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .formLogin(form -> form.disable())
            .httpBasic(basic -> basic.disable())
            .logout(logout -> logout.disable())
            .authorizeHttpRequests(auth -> {
                auth.requestMatchers(HttpMethod.POST, SIGNUP_PATH, "/api/v1/auth/login").permitAll()
                    // PX X4: 비밀번호 재설정 요청·링크 확인·확인 POST 세 경로만 (와일드카드 없음)
                    .requestMatchers(HttpMethod.POST, PASSWORD_RESET_REQUEST_PATH, PASSWORD_RESET_VERIFICATION_PATH,
                            PASSWORD_RESET_CONFIRM_PATH).permitAll()
                    // PX X5: 이메일 인증 확인 POST 한 경로만 (재요청은 인증된 본인만 하므로 열지 않는다)
                    .requestMatchers(HttpMethod.POST, EMAIL_VERIFICATION_CONFIRM_PATH).permitAll()
                    .requestMatchers(HttpMethod.GET, "/api/health", "/api/v1/categories").permitAll()
                    // PX X8: 공개 공지 조회 GET 두 경로만 (관리자 공지 경로·다른 메서드는 열지 않는다)
                    .requestMatchers(HttpMethod.GET, PUBLIC_NOTICE_LIST_PATH, PUBLIC_NOTICE_DETAIL_PATH).permitAll()
                    // PX X9: 공개 점검 안내·서비스 상태 GET 두 경로만
                    .requestMatchers(HttpMethod.GET, PUBLIC_MAINTENANCE_PATH, PUBLIC_SERVICE_STATUS_PATH).permitAll()
                    .requestMatchers("/error").permitAll();
                if (h2Console) {
                    auth.requestMatchers(H2_CONSOLE_PATH).permitAll(); // h2 프로필 + 콘솔 설정 true일 때만 (F3)
                }
                if (apiDocsEnabled) {
                    // 문서 화면·JSON만 연다. 문서에서 호출하는 업무 API는 아래 규칙대로 JWT가 필요하다.
                    auth.requestMatchers(API_DOC_PATHS).permitAll();
                }
                // PX X6: 이메일 인증 예외(JWT만, PY Y1부터 4개, PY Y2부터 6개) → /me 기본 보호(JWT + 이메일 인증). 예외를 반드시 먼저 둔다
                auth.requestMatchers(EMAIL_VERIFICATION_EXEMPT).authenticated();
                auth.requestMatchers(EMAIL_VERIFICATION_REQUIRED).access(emailVerified);
                auth.requestMatchers(ADMIN_PATHS).hasRole("ADMIN");   // 역할은 JWT가 아니라 요청마다 읽은 현재 DB 값 (X1)
                auth.anyRequest().authenticated();
            })
            .oauth2ResourceServer(oauth2 -> oauth2
                .jwt(jwt -> jwt.jwtAuthenticationConverter(authenticatedUserConverter))
                .authenticationEntryPoint(errorHandler)
                .accessDeniedHandler(errorHandler)
                // Bearer 인증 실패 처리기를 직접 지정한다: 인증 조회 DB 오류만 500, 나머지는 401 (SPEC §10.1)
                .withObjectPostProcessor(new ObjectPostProcessor<BearerTokenAuthenticationFilter>() {
                    @Override
                    public <O extends BearerTokenAuthenticationFilter> O postProcess(O filter) {
                        filter.setAuthenticationFailureHandler(errorHandler);
                        return filter;
                    }
                }))
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint(errorHandler)
                .accessDeniedHandler(errorHandler))
            // PX X9: JWT 인증 뒤·인가 앞의 점검 차단 (401 → 503 → 403 → 404, SPEC §10.1). 빈으로 등록하지 않는다
            .addFilterBefore(new MaintenanceGateFilter(MAINTENANCE_ANONYMOUS_BLOCKED, MAINTENANCE_AUTHENTICATED_BLOCKED,
                    serviceModeCache, errorHandler, clock), AuthorizationFilter.class);
        return http.build();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(BCRYPT_STRENGTH);
    }
}
