package com.soloproject.backend.global.error;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.account.profile.image.ProfileImageErrors;
import com.soloproject.backend.auth.EmailVerificationService;

/**
 * PY Y4 오류 문구 최종 확정 (2026-12-17 사용자 승인, Y4-B 수동 검증 뒤) — 단위, Spring·DB 없음.
 * 9건은 사용자에게 보이는 message만 바꿨고 상태 코드·오류 코드·reason은 그대로다. 기대값은 운영 상수를 참조하지 않고 확정 문장을 직접 적는다.
 * 공통 미지원 입력 항목 문구(#4)와 기능별 전용 문구(CSV 용량, 이메일 인증 재요청 1분·1시간, 로그인 실패)는 바꾸지 않는다.
 * 실제 HTTP 응답은 각 통합 테스트(닉네임·사진·탈퇴·비밀번호 변경·이메일 인증 게이트·요청 제한)와 {@code ProfileImageMessageY4IntegrationTest}가 확인한다.
 */
class ErrorMessageY4UnitTest {

    @Test
    void nicknameMessagesAreTheConfirmedSentences() {
        assertThat(InputErrorMessages.nicknameChars()).isEqualTo("닉네임에는 한글, 영문, 숫자, 밑줄(_), 하이픈(-)만 사용할 수 있습니다.");   // #1
        assertThat(InputErrorMessages.nicknameMissing()).isEqualTo("변경할 닉네임을 입력해 주세요.");                                      // #2
        assertThat(InputErrorMessages.nicknameNotString()).isEqualTo("닉네임을 올바른 형식으로 입력해 주세요.");                            // #3
    }

    @Test
    void theCommonUnsupportedFieldMessageIsKept() {   // #4 유지 (회원가입·로그인·생성·수정 공통)
        assertThat(InputErrorMessages.unsupportedField()).isEqualTo("이 요청에서 지원하지 않는 입력 항목입니다.");
        assertThat(InputErrorMessages.unsupportedOrReadOnlyField()).isEqualTo("이 요청에서 지원하지 않거나 수정할 수 없는 입력 항목입니다.");
    }

    @Test
    void emailNotVerifiedMessageChangedButStatusIsKept() {   // #5
        assertThat(ErrorCode.EMAIL_NOT_VERIFIED.defaultMessage()).isEqualTo("이메일 인증이 필요한 기능입니다. 인증을 완료한 후 이용해 주세요.");
        assertThat(ErrorCode.EMAIL_NOT_VERIFIED.status().value()).isEqualTo(403);
    }

    @Test
    void photoMessagesChangedButReasonsAndTheCsvSizeMessageAreKept() {   // #6~#8
        assertThat(ProfileImageErrors.FORMAT_MESSAGE).isEqualTo("JPG, JPEG 또는 PNG 형식의 이미지 파일을 선택해 주세요.");
        assertThat(ProfileImageErrors.TOO_LARGE_MESSAGE).isEqualTo("2MB 이하의 이미지 파일을 선택해 주세요.");
        assertThat(ProfileImageErrors.DIMENSIONS_MESSAGE).isEqualTo("지원하지 않는 이미지 크기입니다. 다른 이미지를 선택해 주세요.");
        assertThat(ProfileImageErrors.FORMAT_REASON).isEqualTo("must be a JPEG or PNG image");
        assertThat(ProfileImageErrors.DIMENSIONS_REASON).isEqualTo("must be between 64x64 and 4096x4096 pixels");
        // 사진 외 문구와 CSV 용량 문구는 그대로
        assertThat(ProfileImageErrors.EMPTY_MESSAGE).isEqualTo("사진 파일을 선택해 주세요.");
        assertThat(ProfileImageErrors.UNREADABLE_MESSAGE).isEqualTo("사진을 읽을 수 없습니다. 다른 사진을 선택해 주세요.");
        assertThat(ErrorCode.FILE_TOO_LARGE.defaultMessage()).isEqualTo("CSV 파일은 최대 10MB까지 업로드할 수 있습니다.");
        assertThat(ErrorCode.FILE_TOO_LARGE.status().value()).isEqualTo(413);
    }

    @Test
    void currentPasswordMismatchMessageChangedButStatusIsKept() {   // #9 (탈퇴·비밀번호 변경 공통)
        assertThat(ErrorCode.CURRENT_PASSWORD_MISMATCH.defaultMessage()).isEqualTo("현재 비밀번호가 일치하지 않습니다. 다시 입력해 주세요.");
        assertThat(ErrorCode.CURRENT_PASSWORD_MISMATCH.status().value()).isEqualTo(400);
    }

    @Test
    void defaultRateLimitMessageChangedButFeatureSpecificMessagesAreKept() {   // #10
        assertThat(ErrorCode.TOO_MANY_REQUESTS.defaultMessage()).isEqualTo("시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.");
        assertThat(ErrorCode.TOO_MANY_REQUESTS.status().value()).isEqualTo(429);
        assertThat(EmailVerificationService.INTERVAL_LIMIT_MESSAGE).isEqualTo("1분 후 다시 요청해 주세요.");
        assertThat(EmailVerificationService.HOURLY_LIMIT_MESSAGE).isEqualTo("1시간 이후 다시 요청해 주세요.");
        // 로그인 실패 문구는 그대로
        assertThat(ErrorCode.INVALID_CREDENTIALS.defaultMessage()).isEqualTo("이메일 또는 비밀번호가 올바르지 않습니다.");
    }
}
