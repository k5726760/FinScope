package com.soloproject.backend.global.exception;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.validation.FieldError;
import org.springframework.validation.method.ParameterValidationResult;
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
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.InputErrorMessages;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolation;

/**
 * 모든 예외를 공통 오류 형식으로 바꾼다 (AGENTS §7).
 * 500 응답에는 내부 예외 메시지나 스택 트레이스를 담지 않는다.
 * (기존 ProblemDetail 형식 처리기를 명세 형식으로 교체함)
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final ErrorResponseFactory factory;
    private final WithdrawnUserForeignKeyResolver withdrawnUserFk;

    /**
     * 기존 단위 테스트용(Spring 컨텍스트 없이 만든 처리기). 23503 → 401 판단기가 없으므로 무결성 오류는 PY Y3 전과 같은 공통 500이다
     * (fail-closed). 운영 빈은 아래 {@code @Autowired} 생성자를 쓴다.
     */
    public GlobalExceptionHandler(ErrorResponseFactory factory) {
        this(factory, null);
    }

    @Autowired
    public GlobalExceptionHandler(ErrorResponseFactory factory, WithdrawnUserForeignKeyResolver withdrawnUserFk) {
        this.factory = factory;
        this.withdrawnUserFk = withdrawnUserFk;
    }

    /** 업무 오류. Retry-After 값이 있으면(503 RESOURCE_BUSY, PX X1) 헤더로도 준다(API §1.3) */
    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ErrorResponse> handleApi(ApiException e, HttpServletRequest request) {
        ErrorResponse body = factory.create(e.errorCode(), e.getMessage(), request, e.errors());
        if (e.retryAfterSeconds() != null) {
            return ResponseEntity.status(e.errorCode().status())
                    .header(HttpHeaders.RETRY_AFTER, Long.toString(e.retryAfterSeconds()))
                    .body(body);
        }
        return respond(e.errorCode().status(), body);
    }

    /** 낙관적 락 충돌(JPA @Version, WHERE version = :v 0건) → 409 CONCURRENT_MODIFICATION */
    @ExceptionHandler(org.springframework.orm.ObjectOptimisticLockingFailureException.class)
    public ResponseEntity<ErrorResponse> handleOptimisticLock(Exception e, HttpServletRequest request) {
        return respond(HttpStatus.CONFLICT, factory.create(ErrorCode.CONCURRENT_MODIFICATION, request));
    }

    /**
     * @Valid 요청 본문 검증 실패 → 400, 필드별 오류 포함. reason은 기존 어노테이션 문구 그대로이고, 유형·사용자용 설명은 실제 제약
     * 종류와 속성으로 정한다(2026-12-03 P6-7d 개선 WU-A).
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidation(MethodArgumentNotValidException e, HttpServletRequest request) {
        Class<?> owner = e.getBindingResult().getTarget() == null ? null : e.getBindingResult().getTarget().getClass();
        List<ErrorResponse.FieldErrorDetail> errors = e.getBindingResult().getFieldErrors().stream()
                .map(err -> InputErrorClassifier.fromViolation(owner, err.getField(), violation(err), err.getDefaultMessage()))
                .toList();
        return invalid(request, errors);
    }

    /** 경로·쿼리 파라미터 제약 검증 실패 → 400 (제약 종류·속성으로 분류) */
    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ErrorResponse> handleMethodValidation(HandlerMethodValidationException e,
                                                                HttpServletRequest request) {
        List<ErrorResponse.FieldErrorDetail> errors = e.getParameterValidationResults().stream()
                .flatMap(r -> r.getResolvableErrors().stream()
                        .map(err -> InputErrorClassifier.fromViolation(r.getMethodParameter().getContainingClass(),
                                r.getMethodParameter().getParameterName(), violation(r, err), err.getDefaultMessage())))
                .toList();
        return invalid(request, errors);
    }

    private static ConstraintViolation<?> violation(FieldError err) {
        try {
            return err.unwrap(ConstraintViolation.class);
        } catch (IllegalArgumentException e) {
            return null;   // Bean Validation이 아닌 오류: 분류하지 않는다
        }
    }

    private static ConstraintViolation<?> violation(ParameterValidationResult r, MessageSourceResolvable err) {
        try {
            return r.unwrap(err, ConstraintViolation.class);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ErrorResponse> handleMissingHeader(MissingRequestHeaderException e, HttpServletRequest request) {
        return invalid(request, List.of(new ErrorResponse.FieldErrorDetail(e.getHeaderName(), "required header is missing")));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ErrorResponse> handleMissingParam(MissingServletRequestParameterException e,
                                                            HttpServletRequest request) {
        return invalid(request, List.of(InputErrorClassifier.missingParameter(e.getParameterName())));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorResponse> handleTypeMismatch(MethodArgumentTypeMismatchException e,
                                                            HttpServletRequest request) {
        return invalid(request, List.of(InputErrorClassifier.typeMismatch(e.getName(), e.getRequiredType())));
    }

    /**
     * 본문을 읽지 못함 → 400 (본문 내용은 응답에 넣지 않는다).
     * 금액 토큰 거부·속성 경로가 있는 타입 불일치는 필드 오류(형식·범위·지원하지 않는 필드)로, 실제 JSON 문법 오류와 경로를 알 수 없는 오류는
     * 기존처럼 "요청 본문을 읽을 수 없습니다."·errors 없음으로 응답한다(2026-12-03 P6-7d 개선 WU-A).
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleUnreadable(HttpMessageNotReadableException e, HttpServletRequest request) {
        ErrorResponse.FieldErrorDetail field = InputErrorClassifier.fromUnreadable(e.getCause());
        if (field == null) {
            return respond(HttpStatus.BAD_REQUEST,
                    factory.create(ErrorCode.INVALID_REQUEST, InputErrorKind.SYNTAX_MESSAGE, request, null));
        }
        return invalid(request, List.of(field));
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

    /**
     * 업로드 크기 한도 초과 (multipart 10MB, SPEC §2.5) → 413 FILE_TOO_LARGE. CSV 업로드 문구·한도는 그대로다.
     * PY Y2: 프로필 사진 등록 경로({@code Content-Length} 없이 전역 멀티파트 한도를 넘은 경우)만 사진 문구를 준다(코드·상태 같음).
     */
    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    public ResponseEntity<ErrorResponse> handleUploadTooLarge(Exception e, HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (com.soloproject.backend.global.config.SecurityConfig.PROFILE_IMAGE_PATH.equals(path)) {
            return respond(HttpStatus.CONTENT_TOO_LARGE, factory.create(ErrorCode.FILE_TOO_LARGE,
                    com.soloproject.backend.account.profile.image.ProfileImageErrors.TOO_LARGE_MESSAGE, request, null));
        }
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

    /**
     * 무결성 오류 (PY Y3, SPEC §11.4, 설계 §7.3). 탈퇴와 겹친 진행 중 HTTP 요청의 users FK 위반(23503)이고 인증 주체 행이 이미 없을 때만
     * 401이다({@link WithdrawnUserForeignKeyResolver}의 조건 4개). 그 밖의 무결성 오류는 이 처리기 전과 같은 공통 500이다. 재확인 조회가
     * 실패하면 그 예외로 500이다(인증 우회 없음). 이 처리기는 트랜잭션 경계 밖에서 실행되므로 실패한 트랜잭션은 이미 롤백됐다.
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ErrorResponse> handleDataIntegrity(DataIntegrityViolationException e, HttpServletRequest request) {
        boolean withdrawn;
        try {
            withdrawn = withdrawnUserFk != null && withdrawnUserFk.isWithdrawnUserViolation(e);
        } catch (RuntimeException lookupFailure) {
            return handleUnexpected(lookupFailure, request);
        }
        if (withdrawn) {
            return respond(HttpStatus.UNAUTHORIZED, factory.create(ErrorCode.UNAUTHORIZED, request));
        }
        return handleUnexpected(e, request);
    }

    /** 예상하지 못한 예외 → 500. 내부 정보는 로그에만 남기고 응답에는 traceId만 준다. */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleUnexpected(Exception e, HttpServletRequest request) {
        ErrorResponse body = factory.create(ErrorCode.INTERNAL_ERROR, request);
        log.error("Unhandled exception traceId={} type={}", body.traceId(), e.getClass().getName(), e);
        return respond(HttpStatus.INTERNAL_SERVER_ERROR, body);
    }

    /** 최상위 문구는 오류 유형으로 정한다. 유형이 없는 오류(헤더 누락 등)가 있으면 기존 일반 문구 그대로다 */
    private ResponseEntity<ErrorResponse> invalid(HttpServletRequest request, List<ErrorResponse.FieldErrorDetail> errors) {
        return respond(HttpStatus.BAD_REQUEST,
                factory.create(ErrorCode.INVALID_REQUEST, InputErrorMessages.topMessage(errors), request, errors));
    }

    private static ResponseEntity<ErrorResponse> respond(HttpStatusCode status, ErrorResponse body) {
        return ResponseEntity.status(status).body(body);
    }
}
