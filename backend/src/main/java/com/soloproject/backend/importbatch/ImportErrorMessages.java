package com.soloproject.backend.importbatch;

/**
 * CSV 업로드 접수(API §4.1) 오류 응답의 사용자 표시용 {@code message}.
 * <p>
 * {@code message}는 화면에 보여 줄 설명일 뿐이다. 클라이언트는 {@code code}와 {@code errors[].field}·{@code reason}으로
 * 오류를 판별하고, 이 문자열에 의존하지 않는다(API §1.5). 그래서 문구를 바꿔도 HTTP 상태·코드·field·reason은 그대로다.
 * 실제로 구분되는 분기에만 전용 문구를 쓰고, 구분할 수 없는 원인은 추정하지 않는다.
 */
public final class ImportErrorMessages {

    // 400 INVALID_REQUEST (field / reason은 기존 값 유지)
    /** sourceType 누락·지원하지 않는 값 (요청값 KAGGLE_SAMPLE·DOMESTIC_CARD는 그대로, 2026-12-04 P6-7d 개선 F8) */
    public static final String SOURCE_TYPE = "데이터 유형은 국내 카드 거래 내역 또는 달러 거래 내역 중 하나를 선택해 주세요.";
    public static final String RATE_NOT_ALLOWED = "국내 카드 데이터는 원화이므로 환율을 입력할 수 없습니다.";
    public static final String RATE_REQUIRED = "원화 환산에 필요한 환율을 입력해 주세요.";
    public static final String RATE_INVALID = "환율은 0보다 큰 숫자로, 정수 8자리·소수 4자리 이내로 입력해 주세요.";
    public static final String FILE_REQUIRED = "업로드할 CSV 파일을 선택해 주세요.";
    public static final String FILENAME_TOO_LONG = "파일 이름은 255자 이하여야 합니다.";
    public static final String KEY_MISSING = "요청 식별 정보가 누락되었습니다. 다시 시도해 주세요.";
    public static final String KEY_INVALID = "요청 식별 정보가 올바르지 않습니다. 다시 시도해 주세요.";

    // 400 INVALID_FILE_FORMAT (code 유지, 분기별 문구)
    public static final String EXTENSION = "CSV(.csv) 파일만 업로드할 수 있습니다.";
    public static final String EMPTY_FILE = "빈 파일은 업로드할 수 없습니다.";
    public static final String ENCODING = "지원하지 않는 파일 인코딩입니다. UTF-8 또는 CP949 형식을 확인해 주세요.";
    public static final String HEADER_MISMATCH = "선택한 데이터 유형과 CSV 파일의 형식이 일치하지 않습니다.";
    /** 빈 줄만 있는 파일이다. 첫 줄이 있지만 항목 이름이 다르면 HEADER_MISMATCH다 */
    public static final String HEADER_MISSING = "CSV 파일에 내용이 없습니다. 첫 줄에 항목 이름이 있는 파일을 선택해 주세요.";
    public static final String MALFORMED_CSV = "CSV 파일의 구조가 올바르지 않습니다.";

    // 409 IDEMPOTENCY_KEY_REUSED: 전용 문구를 두지 않는다. 수동 등록과 같은 ErrorCode 기본 문구를 쓴다 (2026-12-04 P6-7d 개선 F11)

    private ImportErrorMessages() {
    }

    /** {@code InvalidFileFormatException}의 내부 사유를 사용자 문구로 바꾼다. 모르는 사유면 null(코드 기본 문구 사용) */
    static String forFileFormat(String reason) {
        if (reason == null) {
            return null;
        }
        return switch (reason) {
            case "INVALID_ENCODING" -> ENCODING;
            case "HEADER_MISMATCH" -> HEADER_MISMATCH;
            case "HEADER_MISSING" -> HEADER_MISSING;
            case "MALFORMED_CSV" -> MALFORMED_CSV;
            default -> null;
        };
    }
}
