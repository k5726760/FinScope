package com.soloproject.backend.maintenance;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.InputErrorMessages;
import com.soloproject.backend.maintenance.dto.ServiceModeRequest;

/**
 * 점검 모드 PUT 입력 (SPEC §10.7, PX X9 E2·E3). 전체 교체다.
 * <ul>
 *   <li>{@code enabled} 필수.</li>
 *   <li>{@code message}: null 허용. 값이 있으면 1~500 코드 포인트(DB {@code VARCHAR(500)}과 같은 문자 수 기준), 공백만·NUL·짝 없는 서로게이트는 400.</li>
 *   <li>{@code expectedEndAt}: null 허용, 과거 값도 허용(Retry-After만 생략, 자동 OFF 없음). 초 미만은 버리고 연도는 1970~9999.</li>
 * </ul>
 */
record ServiceModeInput(boolean enabled, String message, Instant expectedEndAt) {

    static final int MESSAGE_MAX = 500;

    private static final Instant MIN_TIME = Instant.parse("1970-01-01T00:00:00Z");
    private static final Instant MAX_TIME = Instant.parse("9999-12-31T23:59:59Z");

    static ServiceModeInput from(ServiceModeRequest request) {
        List<FieldErrorDetail> errors = new ArrayList<>();
        if (request == null) {
            errors.add(FieldErrorDetail.of("body", "must not be null", InputErrorKind.REQUIRED, InputErrorMessages.jsonObject()));
            throw ApiException.invalid(errors);
        }
        if (request.enabled() == null) {
            errors.add(FieldErrorDetail.of("enabled", "must not be null", InputErrorKind.REQUIRED,
                    InputErrorMessages.required("점검 모드 여부")));
        }
        String message = request.message();
        if (message != null) {
            if (message.isBlank()) {
                errors.add(FieldErrorDetail.of("message", "must not be blank", InputErrorKind.REQUIRED,
                        "점검 안내 문구는 비워 두거나(null) 공백이 아닌 내용을 입력해 주세요."));
            } else if (!MaintenanceText.encodable(message)) {
                errors.add(FieldErrorDetail.of("message", "contains unsupported characters", InputErrorKind.FORMAT,
                        "점검 안내 문구에 사용할 수 없는 문자(NUL 또는 깨진 문자)가 있습니다."));
            } else if (MaintenanceText.codePoints(message) > MESSAGE_MAX) {
                errors.add(FieldErrorDetail.of("message", "length must be between 1 and " + MESSAGE_MAX, InputErrorKind.RANGE,
                        InputErrorMessages.length("점검 안내 문구", 1, MESSAGE_MAX)));
            }
        }
        Instant end = null;
        if (request.expectedEndAt() != null) {
            end = request.expectedEndAt().toInstant().truncatedTo(ChronoUnit.SECONDS);
            if (end.isBefore(MIN_TIME) || end.isAfter(MAX_TIME)) {
                errors.add(FieldErrorDetail.of("expectedEndAt", "must be between 1970 and 9999", InputErrorKind.RANGE,
                        "점검 종료 예정 시각은 1970년부터 9999년 사이로 입력해 주세요."));
                end = null;
            }
        }
        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }
        return new ServiceModeInput(request.enabled(), message, end);
    }

    /** 저장된 행과 비교해 바뀐 필드 이름 (같으면 빈 목록 = no-op) */
    List<String> changedFields(ServiceModeRow row) {
        List<String> changed = new ArrayList<>();
        if (row.enabled() != enabled) {
            changed.add("enabled");
        }
        if (!Objects.equals(row.message(), message)) {
            changed.add("message");
        }
        if (!Objects.equals(row.expectedEndAt(), expectedEndAt)) {
            changed.add("expectedEndAt");
        }
        return changed;
    }
}
