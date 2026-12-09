package com.soloproject.backend.global.error;

import java.time.OffsetDateTime;
import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 공통 오류 응답 (AGENTS §7, API §1.5).
 * {@code errors}는 입력 검증 실패일 때만 포함한다. {@code traceId}는 {@code X-Request-Id}와 같다.
 */
@Schema(description = "공통 오류 응답 (AGENTS §7). errors는 입력 검증 실패일 때만 있다")
public record ErrorResponse(
        @Schema(description = "SPEC §6 오류 코드", example = "INVALID_REQUEST") String code,
        String message,
        OffsetDateTime timestamp,
        @Schema(description = "응답 헤더 X-Request-Id와 같은 값") String traceId,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<FieldErrorDetail> errors) {

    /**
     * 필드 이름은 요청 필드 이름(camelCase).
     * <ul>
     *   <li>{@code field}·{@code reason}: 기계 판독용 계약(API §1.5), 값이 바뀌지 않는다.</li>
     *   <li>{@code message}: 사용자용 한국어 설명(2026-12-03 P6-7d 개선 D1, 선택). 분류된 입력 오류에는 항상 있고, 분류할 수 없는 오류는
     *       생략한다. 화면 표시용이며 분기에 쓰지 않는다.</li>
     *   <li>{@code kind}: 최상위 문구를 정하기 위한 내부 값. 응답에 나가지 않는다.</li>
     * </ul>
     */
    public record FieldErrorDetail(
            @Schema(description = "요청 필드 이름(camelCase). 기계 판독용", example = "payAmount") String field,
            @Schema(description = "기계 판독용 오류 사유(영문, 값이 바뀌지 않는다). 화면에 그대로 표시하지 않는다",
                    example = "must be less than or equal to 999999999999") String reason,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            @Schema(description = "사용자용 한국어 설명(선택). 분류된 입력 오류에는 항상 있고 분류할 수 없는 오류는 생략한다. 분기에 쓰지 않는다",
                    nullable = true, example = "회당 급여 금액은 0원 이상 999,999,999,999원 이하로 입력해 주세요.") String message,
            @JsonIgnore @Schema(hidden = true) InputErrorKind kind) {

        /** 유형·설명 없는 기존 형태 (헤더 오류 등 유지 대상) */
        public FieldErrorDetail(String field, String reason) {
            this(field, reason, null, null);
        }

        /** 분류된 입력 오류: 유형과 사용자용 설명을 함께 둔다 */
        public static FieldErrorDetail of(String field, String reason, InputErrorKind kind, String message) {
            return new FieldErrorDetail(field, reason, message, kind);
        }
    }
}
