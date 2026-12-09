package com.soloproject.backend.global.db;

/**
 * DB 연결 대상·마이그레이션 승인·스키마 자동 변경 보호 검사 실패 (2026-12-08 승인, AGENTS §9.4).
 * 기동을 멈추기 위한 예외다. 잡아서 기록만 하고 계속 진행하지 않는다(fallback 금지).
 * 메시지에는 DB·계정 이름과 버전만 넣고 비밀번호·접속 문자열 전체는 넣지 않는다.
 */
public class DatabaseGuardException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    public DatabaseGuardException(String message) {
        super(message);
    }

    public DatabaseGuardException(String message, Throwable cause) {
        super(message, cause);
    }
}
