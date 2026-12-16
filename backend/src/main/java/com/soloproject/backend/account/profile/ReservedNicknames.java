package com.soloproject.backend.account.profile;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 닉네임 예약어 9개와 비교 규칙 (PY Y1, SPEC §11.2, 설계 §5.2, 2026-12-16 Y0 3차 결정으로 {@code 핀스코프} 추가). 목록 변경은 사용자 승인 사항이다.
 * <p>
 * 과도한 차단을 피하는 토큰 방식이다. 입력은 {@link NicknamePolicy}의 허용 문자 검사(한글 완성형·ASCII 영문·숫자·{@code _}·{@code -})를
 * 통과한 값이어야 한다.
 * <ol>
 *   <li>비교용 문자열: {@code toLowerCase(Locale.ROOT)} (허용 문자가 ASCII·한글뿐이라 로케일 영향 없음).</li>
 *   <li>토큰 분리: {@code _}·{@code -}·숫자는 구분자이고, 문자 종류가 바뀌는 곳(라틴 ↔ 한글)도 경계다.
 *       예 {@code FinScope_Admin01} → {@code finscope}, {@code admin} / {@code 관리자kim} → {@code 관리자}, {@code kim}.</li>
 *   <li>영문 예약어와 {@code 시스템}·서비스명 {@code 핀스코프}: 어떤 토큰과 <b>완전히 같을 때</b> 차단한다(부분 문자열은 차단하지 않음:
 *       {@code badminton}·{@code adminkim}·{@code 시스템공학도}·{@code 핀스코프팬}은 허용).</li>
 *   <li>{@code 관리자}·{@code 운영자}: 한글 토큰 안에 <b>포함</b>되면 차단한다({@code 김관리자}·{@code 관리자님}).</li>
 * </ol>
 * 한계(의도한 선택): 붙여 쓴 영문({@code adminkim})·유사 문자({@code adm1n})는 막지 않는다. 닉네임은 권한 판정에 쓰지 않는다.
 */
public final class ReservedNicknames {

    /** 예약어 9개 (표시 순서는 SPEC §11.2와 같다) */
    public static final List<String> ALL = List.of("관리자", "운영자", "시스템", "핀스코프", "FinScope", "admin", "administrator",
            "system", "operator");

    /** 토큰과 완전히 같을 때만 차단하는 예약어 (소문자) */
    static final Set<String> EXACT_TOKENS = Set.of("finscope", "admin", "administrator", "system", "operator", "시스템", "핀스코프");

    /** 한글 토큰 안에 포함되면 차단하는 예약어 */
    static final Set<String> CONTAINED_IN_HANGUL_TOKEN = Set.of("관리자", "운영자");

    private ReservedNicknames() {
    }

    public static boolean isReserved(String nickname) {
        for (String token : tokens(nickname)) {
            if (EXACT_TOKENS.contains(token)) {
                return true;
            }
            if (isHangul(token.codePointAt(0))) {
                for (String word : CONTAINED_IN_HANGUL_TOKEN) {
                    if (token.contains(word)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** 비교용 토큰 (소문자). 구분자({@code _}·{@code -}·숫자)는 토큰에 넣지 않는다 */
    static List<String> tokens(String nickname) {
        String lower = nickname.toLowerCase(Locale.ROOT);
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int currentKind = 0;
        for (int i = 0; i < lower.length(); ) {
            int cp = lower.codePointAt(i);
            i += Character.charCount(cp);
            int kind = isHangul(cp) ? 1 : isLatin(cp) ? 2 : 0;
            if (kind == 0 || (currentKind != 0 && kind != currentKind)) {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
            }
            if (kind != 0) {
                current.appendCodePoint(cp);
            }
            currentKind = kind;
        }
        if (current.length() > 0) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    static boolean isHangul(int cp) {
        return cp >= 0xAC00 && cp <= 0xD7A3;
    }

    private static boolean isLatin(int cp) {
        return (cp >= 'a' && cp <= 'z') || (cp >= 'A' && cp <= 'Z');
    }
}
