package com.soloproject.backend.maintenance;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.InputErrorMessages;
import com.soloproject.backend.maintenance.dto.MaintenanceWindowRequest;

/**
 * 점검 안내 등록·수정 입력 (SPEC §10.7 Q6, SCHEMA §12.5, PX X9). DB CHECK와 같은 기준이다:
 * 제목 1~100자·본문 1~2,000자(유니코드 코드 포인트), 공백만·NUL·짝 없는 서로게이트 400, 시작·종료 필수, 초 미만은 버리고 버린 값으로
 * {@code 종료 > 시작}을 확인한다(DB {@code ck_maintenance_windows_period}와 같은 비교), 연도 1970~9999. 과거 시각도 받는다(조회용 데이터).
 */
record MaintenanceWindowInput(String title, String body, Instant scheduledStartAt, Instant scheduledEndAt) {

    static final int TITLE_MAX = 100;
    static final int BODY_MAX = 2_000;

    private static final Instant MIN_TIME = Instant.parse("1970-01-01T00:00:00Z");
    private static final Instant MAX_TIME = Instant.parse("9999-12-31T23:59:59Z");

    static MaintenanceWindowInput from(MaintenanceWindowRequest request) {
        List<FieldErrorDetail> errors = new ArrayList<>();
        if (request == null) {
            errors.add(FieldErrorDetail.of("body", "must not be null", InputErrorKind.REQUIRED, InputErrorMessages.jsonObject()));
            throw ApiException.invalid(errors);
        }
        text(errors, "title", "제목", request.title(), TITLE_MAX);
        text(errors, "body", "본문", request.body(), BODY_MAX);
        Instant starts = time(errors, "scheduledStartAt", "점검 시작 예정 시각", request.scheduledStartAt());
        Instant ends = time(errors, "scheduledEndAt", "점검 종료 예정 시각", request.scheduledEndAt());
        if (starts != null && ends != null && !ends.isAfter(starts)) {
            errors.add(FieldErrorDetail.of("scheduledEndAt", "must be after scheduledStartAt", InputErrorKind.RANGE,
                    "점검 종료 예정 시각은 시작 예정 시각보다 뒤여야 합니다. (초 단위로 비교합니다)"));
        }
        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }
        return new MaintenanceWindowInput(request.title(), request.body(), starts, ends);
    }

    /** 저장된 행과 비교해 바뀐 필드 이름 (같으면 빈 목록 = no-op) */
    List<String> changedFields(MaintenanceWindowRow row) {
        List<String> changed = new ArrayList<>();
        if (!row.title().equals(title)) {
            changed.add("title");
        }
        if (!row.body().equals(body)) {
            changed.add("body");
        }
        if (!Objects.equals(row.scheduledStartAt(), scheduledStartAt)) {
            changed.add("scheduledStartAt");
        }
        if (!Objects.equals(row.scheduledEndAt(), scheduledEndAt)) {
            changed.add("scheduledEndAt");
        }
        return changed;
    }

    private static void text(List<FieldErrorDetail> errors, String field, String label, String value, int max) {
        if (value == null || value.isBlank()) {
            errors.add(FieldErrorDetail.of(field, "must not be blank", InputErrorKind.REQUIRED, InputErrorMessages.requiredNotBlank(label)));
            return;
        }
        if (!MaintenanceText.encodable(value)) {
            errors.add(FieldErrorDetail.of(field, "contains unsupported characters", InputErrorKind.FORMAT,
                    label + "에 사용할 수 없는 문자(NUL 또는 깨진 문자)가 있습니다."));
            return;
        }
        if (MaintenanceText.codePoints(value) > max) {
            errors.add(FieldErrorDetail.of(field, "length must be between 1 and " + max, InputErrorKind.RANGE,
                    InputErrorMessages.length(label, 1, max)));
        }
    }

    private static Instant time(List<FieldErrorDetail> errors, String field, String label, OffsetDateTime value) {
        if (value == null) {
            errors.add(FieldErrorDetail.of(field, "must not be null", InputErrorKind.REQUIRED, InputErrorMessages.required(label)));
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
