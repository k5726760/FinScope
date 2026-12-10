package com.soloproject.backend.auth.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 비밀번호 재설정 요청의 {@code 202} 본문 (API §9.2, PX X4). 계정 존재·계정 한도 초과·잠금 대기 초과와 관계없이 항상 같은 값이다.
 * 실제 메일 발송 성공을 뜻하지 않는다.
 */
@Schema(description = "비밀번호 재설정 요청 접수")
public record PasswordResetAcceptedResponse(
        @Schema(example = MESSAGE) String message) {

    public static final String MESSAGE = "입력한 이메일로 안내를 보냈습니다. 메일이 오지 않으면 잠시 후 다시 요청해 주세요.";

    public static final PasswordResetAcceptedResponse ACCEPTED = new PasswordResetAcceptedResponse(MESSAGE);
}
