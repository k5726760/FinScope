package com.soloproject.backend.admin.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/** PUT /api/v1/admin/users/{userId}/role (API §9.3) */
@Schema(description = "역할 변경")
public record RoleChangeRequest(
        @NotNull(message = "must not be null") @Pattern(regexp = "ROLE_ADMIN|ROLE_USER", message = "must be ROLE_ADMIN or ROLE_USER")
        @Schema(allowableValues = {"ROLE_ADMIN", "ROLE_USER"}, example = "ROLE_ADMIN") String role) {
}
