package com.soloproject.backend.global.web;

import java.io.IOException;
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
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestIdFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Request-Id";
    public static final String ATTRIBUTE = RequestIdFilter.class.getName() + ".requestId";
    public static final String MDC_KEY = "traceId";

    private static final Pattern SAFE = Pattern.compile("^[A-Za-z0-9._:-]{1,100}$");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String requestId = resolve(request.getHeader(HEADER));
        request.setAttribute(ATTRIBUTE, requestId);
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
        if (headerValue != null && SAFE.matcher(headerValue).matches()) {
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
        }
        return generated;
    }
}
