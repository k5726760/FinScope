package com.soloproject.backend.notice;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.InputErrorMessages;
import com.soloproject.backend.notice.dto.NoticeRequest;

/**
 * 공지 생성·수정 요청 검증 (SPEC §10.6·§10.7 Q6, PX X8 D6). DB CHECK(SCHEMA §12.4)와 같은 기준이다:
 * <ul>
 *   <li>제목 1~100자, 본문 1~5,000자를 유니코드 코드 포인트로 센다(DB {@code char_length}와 같음, {@code String.length()}의 UTF-16 단위 아님).</li>
 *   <li>공백만인 값은 400(DB는 허용하지만 API가 더 엄격하다). NUL 문자·짝 없는 서로게이트는 DB에 그대로 저장할 수 없으므로 400.</li>
 *   <li>HTML 문자는 거부·변환하지 않고 일반 텍스트로 그대로 저장한다. 화면은 반드시 이스케이프해 표시한다(v-html 금지).</li>
 *   <li>시각은 초 단위로 버려 저장하고, 버린 값으로 {@code 종료 > 시작}을 확인한다(DB {@code ck_notices_period}와 같은 비교).
 *       연도는 1970~9999만 받는다(DB 범위 밖 값이 500이 되지 않게).</li>
 *   <li>{@code pinned}는 생략·null이면 false.</li>
 * </ul>
 */
record NoticeInput(String title, String body, boolean pinned, Instant publishStartsAt, Instant publishEndsAt) {

    static final int TITLE_MAX = 100;
    static final int BODY_MAX = 5_000;

    private static final Instant MIN_TIME = Instant.parse("1970-01-01T00:00:00Z");
    private static final Instant MAX_TIME = Instant.parse("9999-12-31T23:59:59Z");

    static NoticeInput from(NoticeRequest request) {
        List<FieldErrorDetail> errors = new ArrayList<>();
        if (request == null) {
            errors.add(FieldErrorDetail.of("body", "must not be null", InputErrorKind.REQUIRED, InputErrorMessages.jsonObject()));
            throw ApiException.invalid(errors);
        }
        text(errors, "title", "제목", request.title(), TITLE_MAX);
        text(errors, "body", "본문", request.body(), BODY_MAX);
        Instant starts = time(errors, "publishStartsAt", "공개 시작 시각", request.publishStartsAt());
        Instant ends = time(errors, "publishEndsAt", "공개 종료 시각", request.publishEndsAt());
        if (starts != null && ends != null && !ends.isAfter(starts)) {
            errors.add(FieldErrorDetail.of("publishEndsAt", "must be after publishStartsAt", InputErrorKind.RANGE,
                    "공개 종료 시각은 공개 시작 시각보다 뒤여야 합니다. (초 단위로 비교합니다)"));
        }
        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }
        return new NoticeInput(request.title(), request.body(), Boolean.TRUE.equals(request.pinned()), starts, ends);
    }

    private static void text(List<FieldErrorDetail> errors, String field, String label, String value, int max) {
        if (value == null || value.isBlank()) {
            errors.add(FieldErrorDetail.of(field, "must not be blank", InputErrorKind.REQUIRED,
                    InputErrorMessages.requiredNotBlank(label)));
            return;
        }
        if (!encodable(value)) {
            errors.add(FieldErrorDetail.of(field, "contains unsupported characters", InputErrorKind.FORMAT,
                    label + "에 사용할 수 없는 문자(NUL 또는 깨진 문자)가 있습니다."));
            return;
        }
        int length = value.codePointCount(0, value.length());
        if (length > max) {
            errors.add(FieldErrorDetail.of(field, "length must be between 1 and " + max, InputErrorKind.RANGE,
                    InputErrorMessages.length(label, 1, max)));
        }
    }

    /** NUL 문자와 짝 없는 서로게이트가 없으면 true (PostgreSQL UTF-8 text에 그대로 저장할 수 있음) */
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

    private static Instant time(List<FieldErrorDetail> errors, String field, String label, OffsetDateTime value) {
        if (value == null) {
            return null;
        }
        Instant i = value.toInstant().truncatedTo(ChronoUnit.SECONDS);
        if (i.isBefore(MIN_TIME) || i.isAfter(MAX_TIME)) {
            errors.add(FieldErrorDetail.of(field, "must be between 1970 and 9999", InputErrorKind.RANGE,
                    label + "은 1970년부터 9999년 사이로 입력해 주세요."));
            return null;
        }
        return i;
    }
}
