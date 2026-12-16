package com.soloproject.backend.account.profile.image;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soloproject.backend.global.config.SecurityConfig;
import com.soloproject.backend.global.ratelimit.FixedWindowRateLimiter;
import com.soloproject.backend.global.security.JsonSecurityErrorHandler;

/**
 * 프로필 사진 설정 등록과 업로드 사전 검사 필터 등록 (PY Y2).
 * 필터 순서 {@value #PRECHECK_FILTER_ORDER}는 Spring Security 필터 체인(기본 -100)보다 뒤이고, 서블릿({@code DispatcherServlet})보다 앞이다.
 */
@Configuration
@EnableConfigurationProperties(ProfileImageProperties.class)
public class ProfileImageConfig {

    /** Spring Security 기본 필터 순서(-100) 뒤 */
    static final int PRECHECK_FILTER_ORDER = 0;

    @Bean
    public FilterRegistrationBean<ProfileImageUploadPrecheckFilter> profileImageUploadPrecheckFilter(
            FixedWindowRateLimiter limiter, JsonSecurityErrorHandler errors) {
        FilterRegistrationBean<ProfileImageUploadPrecheckFilter> bean =
                new FilterRegistrationBean<>(new ProfileImageUploadPrecheckFilter(limiter, errors));
        bean.addUrlPatterns(SecurityConfig.PROFILE_IMAGE_PATH);
        bean.setOrder(PRECHECK_FILTER_ORDER);
        bean.setName("profileImageUploadPrecheckFilter");
        return bean;
    }
}
