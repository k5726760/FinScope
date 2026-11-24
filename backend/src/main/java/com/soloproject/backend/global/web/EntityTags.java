package com.soloproject.backend.global.web;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.soloproject.backend.global.error.ApiException;

/** ETag / If-Match 처리 (API §1.3). 형식은 {@code "<version>"} (예: {@code "3"}). */
public final class EntityTags {

    public static final String IF_MATCH = "If-Match";

    private static final Pattern TAG = Pattern.compile("^\\s*(?:W/)?\"?(\\d{1,18})\"?\\s*$");

    private EntityTags() {
    }

    public static String format(long version) {
        return "\"" + version + "\"";
    }

    /** If-Match 값에서 버전을 꺼낸다. 형식이 틀리면 400 INVALID_REQUEST. */
    public static long parse(String ifMatch) {
        Matcher m = ifMatch == null ? null : TAG.matcher(ifMatch);
        if (m == null || !m.matches()) {
            throw ApiException.invalid(IF_MATCH, "must be an ETag value like \"3\"");
        }
        return Long.parseLong(m.group(1));
    }

    /** 필수 If-Match (없으면 400 INVALID_REQUEST) */
    public static long required(String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank()) {
            throw ApiException.invalid(IF_MATCH, "required header is missing");
        }
        return parse(ifMatch);
    }
}
