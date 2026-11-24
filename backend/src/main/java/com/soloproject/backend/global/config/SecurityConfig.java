package com.soloproject.backend.global.config;

import static org.springframework.security.config.Customizer.withDefaults;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;

/**
 * 보안 설정 (초기 개발용).
 * - 지금은 모든 요청을 허용합니다. 로그인 기능을 만들 때 authorizeHttpRequests 부분을 좁히세요.
 * - REST API 기준이라 CSRF는 끄고, 세션은 만들지 않습니다(STATELESS).
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
            .csrf(csrf -> csrf.disable())
            .cors(withDefaults()) // WebConfig의 CORS 설정 사용
            .headers(headers -> headers.frameOptions(frame -> frame.sameOrigin())) // H2 콘솔용
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .formLogin(form -> form.disable())
            .httpBasic(basic -> basic.disable())
            .authorizeHttpRequests(auth -> auth
                // 예시: .requestMatchers("/api/admin/**").hasRole("ADMIN")
                .anyRequest().permitAll());
        return http.build();
    }

    /** 비밀번호 암호화 (회원가입 시 passwordEncoder.encode(...) 사용) */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }
}
