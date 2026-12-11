package com.soloproject.backend.admin.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/** 역할 변경 결과 (API §9.3). 같은 역할이면 {@code changed = false}이고 아무것도 바뀌지 않았다 */
@Schema(description = "역할 변경 결과")
public record RoleChangeResponse(
        @Schema(example = "42") long userId,
        @Schema(allowableValues = {"ROLE_ADMIN", "ROLE_USER"}, example = "ROLE_ADMIN") String role,
        @Schema(description = "역할이 실제로 바뀌었는지", example = "true") boolean changed) {
}
