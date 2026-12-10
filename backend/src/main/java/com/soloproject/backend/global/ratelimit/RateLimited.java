package com.soloproject.backend.global.ratelimit;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 컨트롤러 메서드에 엔드포인트 전체 한도와 (있으면) IP 한도를 붙인다 (PX X2, SPEC §10.3 검사 순서 2·3).
 * {@link RateLimitInterceptor}가 인증(Security 필터) 뒤, 요청 본문을 읽기 전에 전체 → IP 순서로 센다.
 * 이메일·사용자 키의 실패 횟수 한도는 형식 검증 뒤 서비스·컨트롤러에서 따로 예약한다(검사 순서 5).
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface RateLimited {

    /** 엔드포인트 전체 한도 ({@link RateLimitPolicy.Kind#ENDPOINT_TOTAL}) */
    RateLimitPolicy total();

    /** IP 한도 ({@link RateLimitPolicy.Kind#KEYED}). 없는 엔드포인트는 비운다. 최대 1개 */
    RateLimitPolicy[] ip() default {};
}
