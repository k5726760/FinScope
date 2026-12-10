package com.soloproject.backend.auth.dto;

import com.soloproject.backend.global.validation.Utf8MaxBytes;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * PUT /api/v1/me/password (API §9.2, PX X3). 엄격 DTO(알 수 없는 필드 거부, {@code WebConfig.STRICT_BODY_TYPES}).
 * <ul>
 *   <li>{@code currentPassword}: 로그인과 같은 입력 계약({@code @NotNull}만). 이전 정책(한글·20자 초과·공백 등)으로 가입한 사용자도 바꿀 수
 *       있도록 새 비밀번호 정책을 강제하지 않는다. BCrypt 비교는 로그인과 같은 {@code PasswordEncoder.matches}다.</li>
 *   <li>{@code newPassword}: 회원가입({@link SignupRequest})과 같은 규칙. 8~20자, 공백 제외 출력 가능한 ASCII, UTF-8 72바이트 안전장치.</li>
 * </ul>
 * 두 값 모두 trim·대소문자 변환·유니코드 정규화를 하지 않는다. 사용자 ID 등 다른 필드는 받지 않는다(사용자는 JWT에서만 얻는다).
 */
@Schema(description = "비밀번호 변경 요청")
public record PasswordChangeRequest(
        @NotNull(message = "must not be null")
        @Schema(description = "현재 비밀번호", example = "Passw0rd!demo", format = "password")
        String currentPassword,

        @NotNull(message = "must not be null")
        @Size(min = SignupRequest.PASSWORD_MIN_LENGTH, message = "must be at least 8 characters")
        @Size(max = SignupRequest.PASSWORD_MAX_LENGTH, message = "must be at most 20 characters")
        @Pattern(regexp = SignupRequest.PASSWORD_ALLOWED_CHARS,
                message = "must contain only ASCII letters, digits and symbols without spaces")
        @Utf8MaxBytes(72)
        @Schema(description = "새 비밀번호. 회원가입과 같은 규칙: 영문(대소문자 구분)·숫자·특수문자(공백 제외 출력 가능한 ASCII)로 8~20자, "
                + "현재 비밀번호와 달라야 한다 (예시 값은 문서용)",
                example = "N3w-Passw0rd!", format = "password", minLength = SignupRequest.PASSWORD_MIN_LENGTH,
                maxLength = SignupRequest.PASSWORD_MAX_LENGTH, pattern = SignupRequest.PASSWORD_ALLOWED_CHARS)
        String newPassword) {

    @Override
    public String toString() { // 비밀번호를 로그에 남기지 않는다 (AGENTS §5)
        return "PasswordChangeRequest[currentPassword=***, newPassword=***]";
    }
}
