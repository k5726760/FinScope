package com.soloproject.backend.global.error;

import org.springframework.http.HttpStatus;

/**
 * 오류 코드 (SPEC §6 표에 있는 것만 쓴다. 새 코드가 필요하면 SPEC에 먼저 추가한다, AGENTS §7).
 */
public enum ErrorCode {

    INVALID_INCOME_INCREASE(HttpStatus.BAD_REQUEST, "인상 후 급여가 현재 급여 이하입니다."),
    INVALID_FILE_FORMAT(HttpStatus.BAD_REQUEST, "지원하지 않는 CSV 형식입니다."),
    INVALID_REQUEST(HttpStatus.BAD_REQUEST, "입력값이 올바르지 않습니다."),
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "이메일 또는 비밀번호가 올바르지 않습니다."),
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "인증이 필요합니다."),
    RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND, "리소스를 찾을 수 없습니다."),
    EMAIL_ALREADY_EXISTS(HttpStatus.CONFLICT, "이미 가입된 이메일입니다."),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.CONFLICT, "같은 Idempotency-Key로 다른 요청을 보냈습니다."),
    CONCURRENT_MODIFICATION(HttpStatus.CONFLICT, "다른 요청이 먼저 수정했습니다. 다시 조회한 뒤 시도하세요."),
    TRANSACTION_NOT_EDITABLE(HttpStatus.CONFLICT, "CSV로 올린 거래는 수정하거나 삭제할 수 없습니다."),
    IMPORT_IN_PROGRESS(HttpStatus.CONFLICT, "현재 다른 CSV 파일을 처리하고 있습니다. 완료 후 다시 시도해 주세요."),
    FILE_TOO_LARGE(HttpStatus.CONTENT_TOO_LARGE, "CSV 파일은 최대 10MB까지 업로드할 수 있습니다."),
    INSUFFICIENT_TRANSACTION_DATA(HttpStatus.UNPROCESSABLE_CONTENT, "분석에 필요한 거래 데이터가 부족합니다."),
    PROFILE_REQUIRED(HttpStatus.UNPROCESSABLE_CONTENT, "재무 프로필을 먼저 등록하세요."),
    AMOUNT_OUT_OF_RANGE(HttpStatus.UNPROCESSABLE_CONTENT, "계산 결과가 표시할 수 있는 금액 범위를 넘었습니다."),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "서버 오류가 발생했습니다."),
    ANALYTICS_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "분석 서버를 사용할 수 없습니다.");

    private final HttpStatus status;
    private final String defaultMessage;

    ErrorCode(HttpStatus status, String defaultMessage) {
        this.status = status;
        this.defaultMessage = defaultMessage;
    }

    public HttpStatus status() {
        return status;
    }

    public String defaultMessage() {
        return defaultMessage;
    }
}
