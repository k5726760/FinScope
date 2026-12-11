package com.soloproject.backend.auth.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 이메일 인증 메일 재요청의 {@code 202} 본문 (API §9.2, PX X5, 2026-12-11 결정 1). 메일 발송 요청이 접수됐다는 뜻이며 실제 SMTP 발송·수신을
 * 보장하지 않는다. 이미 인증된 사용자는 본문 없는 {@code 204}다.
 */
@Schema(description = "이메일 인증 메일 재요청 접수")
public record EmailVerificationAcceptedResponse(
        @Schema(example = MESSAGE) String message) {

    public static final String MESSAGE = "인증 메일 발송을 요청했습니다. 메일이 오지 않으면 스팸 메일함을 확인하거나 1분 후 다시 요청해 주세요. "
            + "인증 메일은 1시간 이내 최대 3회 발급할 수 있습니다.";

    public static final EmailVerificationAcceptedResponse ACCEPTED = new EmailVerificationAcceptedResponse(MESSAGE);
}
