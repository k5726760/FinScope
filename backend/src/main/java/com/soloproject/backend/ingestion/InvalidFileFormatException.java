package com.soloproject.backend.ingestion;

/** 파일 전체를 읽을 수 없음: 인코딩·헤더 불일치, 잘못된 CSV 구조 (접수 단계면 400 INVALID_FILE_FORMAT, SPEC §2.5) */
public final class InvalidFileFormatException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public InvalidFileFormatException(String reason) {
        super(reason);
    }
}
