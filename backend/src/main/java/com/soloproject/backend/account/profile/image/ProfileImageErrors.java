package com.soloproject.backend.account.profile.image;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

/**
 * 프로필 사진 입력 오류 (PY Y2, SPEC §11.3·§6, API §10.3). 새 오류 코드는 없고 기존 {@code INVALID_REQUEST}(400)·{@code FILE_TOO_LARGE}(413)를 쓴다.
 * {@code FILE_TOO_LARGE}의 기본 문구는 CSV용이라 사진 응답에서는 사진 문구를 응답별로 준다(CSV 업로드 문구·크기 정책은 그대로).
 * 문구에 예외 클래스·경로·파일 이름을 넣지 않는다.
 */
public final class ProfileImageErrors {

    public static final String FIELD = "file";

    public static final String EMPTY_REASON = "must not be empty";
    public static final String EMPTY_MESSAGE = "사진 파일을 선택해 주세요.";
    public static final String FORMAT_REASON = "must be a JPEG or PNG image";
    public static final String FORMAT_MESSAGE = "JPG, JPEG 또는 PNG 형식의 이미지 파일을 선택해 주세요.";
    public static final String DIMENSIONS_REASON = "must be between 64x64 and 4096x4096 pixels";
    public static final String DIMENSIONS_MESSAGE = "지원하지 않는 이미지 크기입니다. 다른 이미지를 선택해 주세요.";
    public static final String UNREADABLE_REASON = "could not be read as an image";
    public static final String UNREADABLE_MESSAGE = "사진을 읽을 수 없습니다. 다른 사진을 선택해 주세요.";
    public static final String TOO_LARGE_MESSAGE = "2MB 이하의 이미지 파일을 선택해 주세요.";

    private ProfileImageErrors() {
    }

    public static ApiException of(ProfileImageProcessor.Reason reason) {
        return switch (reason) {
            case EMPTY -> ApiException.invalidWithFieldMessage(EMPTY_MESSAGE, FIELD, EMPTY_REASON);
            case TOO_LARGE -> tooLarge();
            case UNSUPPORTED_FORMAT -> ApiException.invalidWithFieldMessage(FORMAT_MESSAGE, FIELD, FORMAT_REASON);
            case BAD_DIMENSIONS -> ApiException.invalidWithFieldMessage(DIMENSIONS_MESSAGE, FIELD, DIMENSIONS_REASON);
            case UNREADABLE -> ApiException.invalidWithFieldMessage(UNREADABLE_MESSAGE, FIELD, UNREADABLE_REASON);
        };
    }

    public static ApiException tooLarge() {
        return new ApiException(ErrorCode.FILE_TOO_LARGE, TOO_LARGE_MESSAGE);
    }
}
