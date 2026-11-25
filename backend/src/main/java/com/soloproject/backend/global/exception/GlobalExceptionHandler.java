package com.soloproject.backend.global.exception;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.error.ErrorResponse;
import com.soloproject.backend.global.error.ErrorResponseFactory;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 모든 예외를 공통 오류 형식으로 바꾼다 (AGENTS §7).
 * 500 응답에는 내부 예외 메시지나 스택 트레이스를 담지 않는다.
 * (기존 ProblemDetail 형식 처리기를 명세 형식으로 교체함)
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final ErrorResponseFactory factory;

    public GlobalExceptionHandler(ErrorResponseFactory factory) {
        this.factory = factory;
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ErrorResponse> handleApi(ApiException e, HttpServletRequest request) {
        return respond(e.errorCode().status(), factory.create(e.errorCode(), e.getMessage(), request, e.errors()));
    }

    /** 낙관적 락 충돌(JPA @Version, WHERE version = :v 0건) → 409 CONCURRENT_MODIFICATION */
    @ExceptionHandler(org.springframework.orm.ObjectOptimisticLockingFailureException.class)
    public ResponseEntity<ErrorResponse> handleOptimisticLock(Exception e, HttpServletRequest request) {
        return respond(HttpStatus.CONFLICT, factory.create(ErrorCode.CONCURRENT_MODIFICATION, request));
    }

    /** @Valid 요청 본문 검증 실패 → 400, 필드별 오류 포함 */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidation(MethodArgumentNotValidException e, HttpServletRequest request) {
        List<ErrorResponse.FieldErrorDetail> errors = e.getBindingResult().getFieldErrors().stream()
                .map(err -> new ErrorResponse.FieldErrorDetail(err.getField(), err.getDefaultMessage()))
                .toList();
        return invalid(request, errors);
    }

    /** 경로·쿼리 파라미터 제약 검증 실패 → 400 */
    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ErrorResponse> handleMethodValidation(HandlerMethodValidationException e,
                                                                HttpServletRequest request) {
        List<ErrorResponse.FieldErrorDetail> errors = e.getParameterValidationResults().stream()
                .flatMap(r -> r.getResolvableErrors().stream()
                        .map(err -> new ErrorResponse.FieldErrorDetail(
                                r.getMethodParameter().getParameterName(), err.getDefaultMessage())))
                .toList();
        return invalid(request, errors);
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ErrorResponse> handleMissingHeader(MissingRequestHeaderException e, HttpServletRequest request) {
        return invalid(request, List.of(new ErrorResponse.FieldErrorDetail(e.getHeaderName(), "required header is missing")));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ErrorResponse> handleMissingParam(MissingServletRequestParameterException e,
                                                            HttpServletRequest request) {
        return invalid(request, List.of(new ErrorResponse.FieldErrorDetail(e.getParameterName(), "required parameter is missing")));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorResponse> handleTypeMismatch(MethodArgumentTypeMismatchException e,
                                                            HttpServletRequest request) {
        return invalid(request, List.of(new ErrorResponse.FieldErrorDetail(e.getName(), "invalid value")));
    }

    /** JSON 형식 오류 → 400 (본문 내용은 응답에 넣지 않는다) */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleUnreadable(HttpMessageNotReadableException e, HttpServletRequest request) {
        return respond(HttpStatus.BAD_REQUEST,
                factory.create(ErrorCode.INVALID_REQUEST, "요청 본문을 읽을 수 없습니다.", request, null));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ErrorResponse> handleMethod(HttpRequestMethodNotSupportedException e, HttpServletRequest request) {
        return respond(HttpStatus.METHOD_NOT_ALLOWED,
                factory.create(ErrorCode.INVALID_REQUEST, "지원하지 않는 HTTP 메서드입니다.", request, null));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ErrorResponse> handleMediaType(HttpMediaTypeNotSupportedException e, HttpServletRequest request) {
        return respond(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                factory.create(ErrorCode.INVALID_REQUEST, "지원하지 않는 Content-Type입니다.", request, null));
    }

    /** 업로드 크기 한도 초과 (multipart 10MB, SPEC §2.5) → 413 FILE_TOO_LARGE */
    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    public ResponseEntity<ErrorResponse> handleUploadTooLarge(Exception e, HttpServletRequest request) {
        return respond(HttpStatus.CONTENT_TOO_LARGE, factory.create(ErrorCode.FILE_TOO_LARGE, request));
    }

    /** multipart 본문을 읽을 수 없음 → 400 INVALID_REQUEST */
    @ExceptionHandler(org.springframework.web.multipart.MultipartException.class)
    public ResponseEntity<ErrorResponse> handleMultipart(Exception e, HttpServletRequest request) {
        return respond(HttpStatus.BAD_REQUEST,
                factory.create(ErrorCode.INVALID_REQUEST, "업로드 요청을 읽을 수 없습니다.", request, null));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ErrorResponse> handleNotFound(NoResourceFoundException e, HttpServletRequest request) {
        return respond(HttpStatus.NOT_FOUND, factory.create(ErrorCode.RESOURCE_NOT_FOUND, request));
    }

    /** 예상하지 못한 예외 → 500. 내부 정보는 로그에만 남기고 응답에는 traceId만 준다. */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleUnexpected(Exception e, HttpServletRequest request) {
        ErrorResponse body = factory.create(ErrorCode.INTERNAL_ERROR, request);
        log.error("Unhandled exception traceId={} type={}", body.traceId(), e.getClass().getName(), e);
        return respond(HttpStatus.INTERNAL_SERVER_ERROR, body);
    }

    private ResponseEntity<ErrorResponse> invalid(HttpServletRequest request, List<ErrorResponse.FieldErrorDetail> errors) {
        return respond(HttpStatus.BAD_REQUEST,
                factory.create(ErrorCode.INVALID_REQUEST, ErrorCode.INVALID_REQUEST.defaultMessage(), request, errors));
    }

    private static ResponseEntity<ErrorResponse> respond(HttpStatusCode status, ErrorResponse body) {
        return ResponseEntity.status(status).body(body);
    }
}
