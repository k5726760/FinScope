package com.soloproject.backend.ledger.domain;

import java.text.Normalizer;
import java.util.Locale;

/**
 * 적요·가맹점명 정규화 (SPEC §2.4, SCHEMA §5 normalized_description: 공백·대소문자·특수문자 정규화).
 * 규칙: NFKC → 소문자(Locale.ROOT) → 문자·숫자가 아닌 글자는 공백 → 연속 공백 하나로 → 앞뒤 공백 제거.
 * 예: "  Mike's  Construction Co. " → "mike s construction co". 반복 결제 감지·fingerprint·검색에 공통으로 쓴다.
 */
public final class DescriptionNormalizer {

    private DescriptionNormalizer() {
    }

    public static String normalize(String description) {
        if (description == null) {
            return "";
        }
        String nfkc = Normalizer.normalize(description, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(nfkc.length());
        boolean space = false;
        for (int i = 0; i < nfkc.length(); ) {
            int cp = nfkc.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isLetterOrDigit(cp)) {
                if (space && !sb.isEmpty()) {
                    sb.append(' ');
                }
                sb.appendCodePoint(cp);
                space = false;
            } else {
                space = true;
            }
        }
        return sb.toString();
    }
}
