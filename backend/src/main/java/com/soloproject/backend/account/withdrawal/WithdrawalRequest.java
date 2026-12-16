package com.soloproject.backend.account.withdrawal;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;

/**
 * POST /api/v1/me/withdrawal (PY Y3, API §10.4, SPEC §11.4). 엄격 DTO(알 수 없는 필드 거부, {@code WebConfig.STRICT_BODY_TYPES}).
 * {@code currentPassword}는 비밀번호 변경의 현재 비밀번호와 같은 입력 계약({@code @NotNull}만)이다. 이전 정책으로 가입한 사용자도 탈퇴할 수
 * 있도록 새 비밀번호 정책을 강제하지 않는다. trim·대소문자 변환·유니코드 정규화를 하지 않는다. 사용자 id는 받지 않는다(JWT에서만 얻는다).
 */
@Schema(description = "회원 탈퇴 요청")
public record WithdrawalRequest(
        @NotNull(message = "must not be null")
        @Schema(description = "현재 비밀번호", example = "Passw0rd!demo", format = "password")
        String currentPassword) {

    @Override
    public String toString() { // 비밀번호를 로그에 남기지 않는다 (AGENTS §5)
        return "WithdrawalRequest[currentPassword=***]";
    }
}
