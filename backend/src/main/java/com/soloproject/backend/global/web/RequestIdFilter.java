package com.soloproject.backend.global.web;

import java.io.IOException;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 요청마다 {@code X-Request-Id}를 정한다 (API §1.1, AGENTS §6~7).
 * 요청 헤더가 안전한 형식이면 그 값을, 없거나 형식이 맞지 않으면 UUID를 쓴다.
 * 모든 응답 헤더에 넣고, 오류 응답의 {@code traceId}와 로그(MDC {@code traceId})에 같은 값을 쓴다.
 * Spring Security 필터보다 먼저 실행되어 401 응답에도 같은 값이 들어간다.
 * <p>
 * (2026-12-11 PX X7 보안 보완) 서버가 직접 만든 ID는 내부 요청 속성 {@link #GENERATED_ATTRIBUTE}에 그 값 자체로 표시한다.
 * 요청 속성은 클라이언트가 HTTP로 넣을 수 없으므로, 헤더로 받은 값은 UUID 형식이어도 서버 생성 값으로 분류되지 않는다.
 * 영구 저장(감사 기록)은 {@link #serverGeneratedRequestId}만 쓴다. 헤더 채택 규칙·응답 헤더·traceId·로그는 그대로다.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestIdFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Request-Id";
    public static final String ATTRIBUTE = RequestIdFilter.class.getName() + ".requestId";
    public static final String MDC_KEY = "traceId";
    /** 서버가 직접 만든 요청 ID 표시 (값 = 그 ID). 내부 전용이며 요청 헤더로 설정될 수 없다. */
    public static final String GENERATED_ATTRIBUTE = RequestIdFilter.class.getName() + ".generatedRequestId";

    private static final Pattern SAFE = Pattern.compile("^[A-Za-z0-9._:-]{1,100}$");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(HEADER);
        String requestId = resolve(header);
        request.setAttribute(ATTRIBUTE, requestId);
        if (!isAcceptedHeader(header)) {
            request.setAttribute(GENERATED_ATTRIBUTE, requestId);   // 헤더 없음·형식 불일치 → 서버 생성
        }
        response.setHeader(HEADER, requestId);
        MDC.put(MDC_KEY, requestId);
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_KEY);
        }
    }

    /** 헤더 값이 안전하면 그대로, 아니면 새 UUID (로그 주입·과도한 길이 방지) */
    public static String resolve(String headerValue) {
        if (isAcceptedHeader(headerValue)) {
            return headerValue;
        }
        return UUID.randomUUID().toString();
    }

    /** 현재 요청의 ID. 필터를 거치지 않은 경우(이론상)에도 null을 주지 않는다. */
    public static String currentRequestId(HttpServletRequest request) {
        Object value = request == null ? null : request.getAttribute(ATTRIBUTE);
        if (value instanceof String s) {
            return s;
        }
        String generated = UUID.randomUUID().toString();
        if (request != null) {
            request.setAttribute(ATTRIBUTE, generated);
            request.setAttribute(GENERATED_ATTRIBUTE, generated);
        }
        return generated;
    }

    /**
     * 현재 요청 ID가 서버가 직접 만든 값일 때만 그 값을 준다. 클라이언트가 보낸 값(형식과 무관)이거나 출처를 확인할 수 없으면 비어 있다.
     * 출처는 문자열 형식이 아니라 이 필터가 남긴 내부 표시와 현재 ID의 일치로만 판단한다.
     */
    public static Optional<String> serverGeneratedRequestId(HttpServletRequest request) {
        if (request == null) {
            return Optional.empty();
        }
        Object current = request.getAttribute(ATTRIBUTE);
        Object generated = request.getAttribute(GENERATED_ATTRIBUTE);
        if (current instanceof String id && generated instanceof String mark && id.equals(mark)) {
            return Optional.of(id);
        }
        return Optional.empty();
    }

    private static boolean isAcceptedHeader(String headerValue) {
        return headerValue != null && SAFE.matcher(headerValue).matches();
    }
}
