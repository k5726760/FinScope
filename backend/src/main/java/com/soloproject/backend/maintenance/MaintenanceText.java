package com.soloproject.backend.maintenance;

/**
 * 점검 안내·점검 문구의 문자 검사 (SPEC §10.7 Q6, PX X9 E3). 길이는 DB {@code char_length}와 같은 유니코드 코드 포인트로 센다.
 * NUL 문자와 짝 없는 서로게이트는 PostgreSQL UTF-8 텍스트에 저장할 수 없으므로 거부한다(공지 X8 D6과 같은 기준).
 */
final class MaintenanceText {

    private MaintenanceText() {
    }

    /** NUL 문자와 짝 없는 서로게이트가 없으면 true */
    static boolean encodable(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\u0000') {
                return false;
            }
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    return false;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return false;
            }
        }
        return true;
    }

    static int codePoints(String value) {
        return value.codePointCount(0, value.length());
    }
}
