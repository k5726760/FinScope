package com.soloproject.backend.global.error;

import org.springframework.http.HttpStatus;

/**
 * 오류 코드 (SPEC §6 표에 있는 것만 쓴다. 새 코드가 필요하면 SPEC에 먼저 추가한다, AGENTS §7).
 */
public enum ErrorCode {

    INVALID_FILE_FORMAT(HttpStatus.BAD_REQUEST, "지원하지 않는 CSV 형식입니다."),
    INVALID_REQUEST(HttpStatus.BAD_REQUEST, "입력값이 올바르지 않습니다."),
    /**
     * 계정 일회용 토큰을 쓸 수 없음 (PX X4, SPEC §6·§10.2·§10.4). 없음·위조·형식 불일치·만료·사용 완료·폐기·재발급으로 무효·목적 불일치·삭제된
     * 사용자를 구분하지 않는다. 문구는 X5 이메일 인증 확인도 같이 쓴다(2026-12-10 사용자 확정).
     */
    INVALID_TOKEN(HttpStatus.BAD_REQUEST, "유효하지 않거나 만료된 인증 토큰입니다."),
    /**
     * 비밀번호 변경의 현재 비밀번호 불일치 (PX X3, SPEC §6·§10.4 R10). 사용자별 15분 5회 한도에 센다(SPEC §10.3).
     * 문구는 2026-12-10 X3 사용자 확정.
     */
    CURRENT_PASSWORD_MISMATCH(HttpStatus.BAD_REQUEST, "현재 비밀번호가 일치하지 않습니다. 다시 입력해 주세요."),
    /**
     * 관리자 승격 대상 사용자의 이메일 인증이 끝나지 않음 (PX X7, SPEC §6·§10.5, 2026-12-09 Q7 확정). 대상 상태 조건이라 입력 검증
     * 실패({@link #INVALID_REQUEST})가 아니고 {@code errors}를 주지 않는다. 요청자 권한 부족(403)과 다르다.
     */
    TARGET_EMAIL_NOT_VERIFIED(HttpStatus.BAD_REQUEST, "이메일 인증을 완료한 사용자만 관리자로 지정할 수 있습니다."),
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "이메일 또는 비밀번호가 올바르지 않습니다."),
    /** 토큰 없음·만료·위조 등 모든 미인증 (원인은 드러내지 않는다). 문구는 2026-12-04 P6-7d 개선 F1 */
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "로그인이 필요합니다."),
    /**
     * 역할 부족 (PX X1, SPEC §6·§10.1). 관리자 API를 ROLE_ADMIN이 아닌 사용자가 호출. 소유권 위반·없는 리소스는 404이며
     * 403과 섞지 않는다(AGENTS §5).
     */
    FORBIDDEN(HttpStatus.FORBIDDEN, "이 기능을 사용할 권한이 없습니다."),
    /**
     * 이메일 미인증 사용자가 이메일 인증이 필요한 API(금융 API, {@code /api/v1/me/**} 기본 보호)를 호출 (PX X6, SPEC §6·§10.4).
     * 역할 부족({@link #FORBIDDEN})·인증 실패(401)·소유권 위반(404)과 섞지 않는다. 문구는 2026-12-11 사용자 확정(U1).
     */
    EMAIL_NOT_VERIFIED(HttpStatus.FORBIDDEN, "이메일 인증이 필요한 기능입니다. 인증을 완료한 후 이용해 주세요."),
    RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND, "리소스를 찾을 수 없습니다."),
    EMAIL_ALREADY_EXISTS(HttpStatus.CONFLICT, "이미 가입된 이메일입니다."),
    /** 같은 사용자·같은 키·다른 요청 해시. 수동 등록과 CSV 업로드가 같은 문구를 쓴다 (2026-12-04 P6-7d 개선 F11) */
    IDEMPOTENCY_KEY_REUSED(HttpStatus.CONFLICT, "이전 요청과 내용이 달라 처리할 수 없습니다. 입력 내용을 확인한 후 다시 시도해 주세요."),
    /**
     * 버전(ETag) 불일치·동시 최초 생성·JPA 낙관적 락 충돌의 공통(수정) 문구 (2026-12-04 P6-7d 개선 F12, F5①③ 통합).
     * 거래 삭제의 If-Match 불일치는 삭제 전용 문구를 쓴다({@code TransactionService#CONCURRENT_DELETE_MESSAGE}).
     */
    CONCURRENT_MODIFICATION(HttpStatus.CONFLICT, "최신 데이터와 일치하지 않아 수정할 수 없습니다. 최신 정보를 다시 조회한 후 시도해 주세요."),
    /** CSV(파일로 가져온) 거래의 수정·삭제. 지출 분류 확정은 허용된다 (2026-12-04 P6-7d 개선 F13) */
    TRANSACTION_NOT_EDITABLE(HttpStatus.CONFLICT, "파일로 가져온 거래는 거래 정보를 수정하거나 삭제할 수 없습니다. 지출 분류는 변경할 수 있습니다."),
    IMPORT_IN_PROGRESS(HttpStatus.CONFLICT, "현재 다른 CSV 파일을 처리하고 있습니다. 완료 후 다시 시도해 주세요."),
    /** 마지막 관리자의 권한 회수 (PX X7, SPEC §6·§10.5). 역할·token_version·감사 기록 모두 그대로다 */
    LAST_ADMIN_REQUIRED(HttpStatus.CONFLICT, "관리자는 최소 1명 필요합니다. 다른 사용자에게 관리자 권한을 부여한 후 다시 시도해 주세요."),
    /** 게시 중 고정 공지가 이미 5개 (PX X8, SPEC §6·§10.6 Q5). 공지·version·감사 기록 모두 그대로이고 기존 고정을 자동 해제하지 않는다 */
    NOTICE_PIN_LIMIT_EXCEEDED(HttpStatus.CONFLICT, "고정 공지는 최대 5개까지 게시할 수 있습니다. 다른 공지의 고정을 먼저 해제해 주세요."),
    /** 예측·런웨이 계산 중 데이터(세 버전·프로필 기준일)가 바뀜 (SPEC §1.4 공개 오류 매핑, 2026-12-01 P6-0 결정 ①) */
    DATA_CHANGED(HttpStatus.CONFLICT, "조회하는 동안 데이터가 바뀌었습니다. 다시 조회해 주세요."),
    FILE_TOO_LARGE(HttpStatus.CONTENT_TOO_LARGE, "CSV 파일은 최대 10MB까지 업로드할 수 있습니다."),
    /**
     * 요청 횟수 제한 초과 (PX X2, SPEC §6·§10.3). 엔드포인트 전체·IP·이메일·사용자·overflow 버킷. 응답에 {@code Retry-After}(창 끝까지 남은 초
     * 올림, 최소 1)를 준다(API §1.3). 재설정 요청의 계정 한도는 예외로 {@code 202}를 유지한다(X4).
     */
    TOO_MANY_REQUESTS(HttpStatus.TOO_MANY_REQUESTS, "시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요."),
    INSUFFICIENT_TRANSACTION_DATA(HttpStatus.UNPROCESSABLE_CONTENT, "분석을 하려면 최소 30일의 거래 데이터가 필요합니다."),
    PROFILE_REQUIRED(HttpStatus.UNPROCESSABLE_CONTENT, "재무 프로필을 먼저 등록하세요."),
    AMOUNT_OUT_OF_RANGE(HttpStatus.UNPROCESSABLE_CONTENT, "계산 결과가 표시할 수 있는 금액 범위를 넘었습니다."),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "서버 오류가 발생했습니다."),
    ANALYTICS_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "분석 서버를 사용할 수 없습니다."),
    /**
     * 같은 사용자의 분류·이상 판정이 아직 끝나지 않음 (PENDING·PROCESSING, 장애 아님, SPEC §1.4 공개 오류 매핑, 2026-12-01 P6-0 결정 ①).
     * Retry-After 없음. 문구는 2026-12-03 P6-7d 개선 D4 승인(PENDING은 아직 시작 전일 수 있어 "진행 중" 대신 "아직 완료되지 않음").
     */
    ANALYSIS_IN_PROGRESS(HttpStatus.SERVICE_UNAVAILABLE, "거래 분석이 아직 완료되지 않았습니다. 잠시 후 다시 조회해 주세요."),
    /**
     * 계정·역할 트랜잭션이 사용자 행 잠금을 5초 안에 얻지 못해 전체 롤백됨 (PX X1·X3~X7, SPEC §6·§10.8). 원인 사슬 SQLSTATE 55P03일 때만.
     * 아무것도 반영되지 않았고 자동 재시도하지 않는다. 응답에 {@code Retry-After: 5}를 준다(API §1.3).
     */
    RESOURCE_BUSY(HttpStatus.SERVICE_UNAVAILABLE, "다른 작업이 진행 중이라 요청을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요."),
    /** PX X9 점검 모드 ON: 회원가입·/me 차단 대상 API (SPEC §10.7). 종료 예정이 미래면 Retry-After */
    SERVICE_MAINTENANCE(HttpStatus.SERVICE_UNAVAILABLE, "서비스 점검 중입니다. 점검이 끝난 뒤 다시 이용해 주세요."),
    /** PX X9 점검 상태 조회 실패(UNKNOWN, OFF가 아님): 차단 대상 API (SPEC §10.7 Q4). Retry-After 30 */
    SERVICE_STATUS_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE,
            "서비스 상태를 확인할 수 없어 요청을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요.");

    /**
     * 관리자 전용 기능의 권한 부족 문구 (2026-12-15 X13 오류 문구 개선 1-3). 코드는 {@link #FORBIDDEN} 그대로이고, 관리자 API의
     * 보안 규칙 거부({@code JsonSecurityErrorHandler})와 잠금 뒤 서비스 재확인 거부에만 쓴다. 그 밖의 FORBIDDEN은 기본 문구를 쓴다.
     */
    public static final String ADMIN_REQUIRED_MESSAGE = "관리자 권한이 필요한 기능입니다.";

    /**
     * 마지막 관리자의 회원 탈퇴 거부 문구 (PY Y0 승인 명세, SPEC §11.4·API §10.4·설계 §5.7). 코드는 {@link #LAST_ADMIN_REQUIRED} 그대로이고
     * 회원 탈퇴에만 쓴다. 역할 회수의 기본 문구는 바꾸지 않는다.
     */
    public static final String LAST_ADMIN_WITHDRAWAL_MESSAGE =
            "관리자는 최소 1명 필요합니다. 다른 사용자에게 관리자 권한을 부여한 후 탈퇴해 주세요.";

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
