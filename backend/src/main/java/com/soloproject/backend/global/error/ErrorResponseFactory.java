package com.soloproject.backend.global.error;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.springframework.stereotype.Component;

import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.global.web.RequestIdFilter;

import jakarta.servlet.http.HttpServletRequest;

/** 오류 응답 본문을 만든다. 시각은 주입받은 Clock 기준 KST 오프셋(API §1.2). */
@Component
public class ErrorResponseFactory {

    private final Clock clock;

    public ErrorResponseFactory(Clock clock) {
        this.clock = clock;
    }

    public ErrorResponse create(ErrorCode code, String message, HttpServletRequest request,
                                List<ErrorResponse.FieldErrorDetail> errors) {
        OffsetDateTime now = OffsetDateTime.now(clock.withZone(TimeConfig.BUSINESS_ZONE)).truncatedTo(ChronoUnit.SECONDS);
        return new ErrorResponse(code.name(), message, now, RequestIdFilter.currentRequestId(request), errors);
    }

    public ErrorResponse create(ErrorCode code, HttpServletRequest request) {
        return create(code, code.defaultMessage(), request, null);
    }
}
