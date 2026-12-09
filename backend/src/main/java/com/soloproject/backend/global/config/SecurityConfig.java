package com.soloproject.backend.global.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;

import com.soloproject.backend.global.security.JsonSecurityErrorHandler;

/**
 * 보안 설정 (API §1.4, §2).
 * - REST API라 CSRF·세션·폼 로그인을 쓰지 않는다(STATELESS). 인증은 JWT Bearer 토큰만.
 * - 회원가입·로그인·헬스체크·API 문서만 인증 없이 허용하고 나머지는 인증이 필요하다.
 * (기존 "모든 요청 허용" 초기 설정을 P1 명세에 맞게 교체함)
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
                auth.requestMatchers(HttpMethod.POST, "/api/v1/auth/signup", "/api/v1/auth/login").permitAll()
                    .requestMatchers(HttpMethod.GET, "/api/health", "/api/v1/categories").permitAll()
                    .requestMatchers("/error").permitAll();
                if (h2Console) {
                    auth.requestMatchers(H2_CONSOLE_PATH).permitAll(); // h2 프로필 + 콘솔 설정 true일 때만 (F3)
                }
                if (apiDocsEnabled) {
                    // 문서 화면·JSON만 연다. 문서에서 호출하는 업무 API는 아래 규칙대로 JWT가 필요하다.
                    auth.requestMatchers(API_DOC_PATHS).permitAll();
                }
                auth.anyRequest().authenticated();
            })
            .oauth2ResourceServer(oauth2 -> oauth2
                .jwt(Customizer.withDefaults())
                .authenticationEntryPoint(errorHandler)
                .accessDeniedHandler(errorHandler))
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint(errorHandler)
                .accessDeniedHandler(errorHandler));
        return http.build();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(BCRYPT_STRENGTH);
    }
}
