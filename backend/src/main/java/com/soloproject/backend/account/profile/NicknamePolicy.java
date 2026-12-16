package com.soloproject.backend.account.profile;

import java.text.Normalizer;

import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.InputErrorMessages;

import tools.jackson.databind.JsonNode;

/**
 * 닉네임 정규화·검증 (PY Y1, SPEC §11.2, 설계 §5.2). 회원가입과 {@code PATCH /api/v1/me}가 같은 규칙을 쓴다. 앞 단계에서 결정되면 멈춘다.
 * <ol>
 *   <li>타입: JSON 문자열 또는 {@code null}만 (숫자·불리언·객체·배열 → {@value #REASON_NOT_STRING}). 문자열로 바꿔 받지 않는다.</li>
 *   <li>NFC 정규화 ({@link Normalizer.Form#NFC}). 이후 단계와 저장은 NFC 값이다.</li>
 *   <li>앞뒤 공백 제거 ({@link String#strip()}, 유니코드 공백·전각 공백 포함).</li>
 *   <li>빈 값이면 {@code NULL}(미등록·비우기). {@code null}도 {@code NULL}.</li>
 *   <li>내부 공백 ({@link Character#isWhitespace}·{@link Character#isSpaceChar}) → {@value #REASON_SPACES}.</li>
 *   <li>길이: 코드 포인트 {@value #MIN_LENGTH}~{@value #MAX_LENGTH} → 아니면 {@value #REASON_LENGTH}.</li>
 *   <li>허용 문자: 한글 완성형 U+AC00–U+D7A3, ASCII {@code A–Z a–z 0–9 _ -}만 → 아니면 {@value #REASON_CHARS}.</li>
 *   <li>예약어 ({@link ReservedNicknames}) → {@value #REASON_RESERVED}.</li>
 * </ol>
 * 닉네임은 표시용이며 인증 주체·권한 판정·소유권 식별에 쓰지 않는다. 중복을 허용한다. 값은 로그에 남기지 않는다(AGENTS §5).
 */
public final class NicknamePolicy {

    public static final String FIELD = "nickname";
    public static final int MIN_LENGTH = 2;
    public static final int MAX_LENGTH = 12;

    public static final String REASON_MISSING = "must be present";
    public static final String REASON_NOT_STRING = "must be a string";
    public static final String REASON_SPACES = "must not contain spaces";
    public static final String REASON_LENGTH = "must be between 2 and 12 characters";
    public static final String REASON_CHARS = "must contain only Korean, letters, digits, '_' or '-'";
    public static final String REASON_RESERVED = "is reserved";

    private NicknamePolicy() {
    }

    /**
     * 검증 결과. {@code reason}이 {@code null}이면 통과이고 {@code value}가 저장할 값이다({@code null} = 미등록·비우기).
     */
    public record Result(String value, String reason) {

        static Result ok(String value) {
            return new Result(value, null);
        }

        static Result fail(String reason) {
            return new Result(null, reason);
        }

        public boolean valid() {
            return reason == null;
        }

        /** 실패한 결과의 필드 오류 (사용자 입력 원문은 넣지 않는다) */
        public FieldErrorDetail error(String field) {
            if (reason == null) {
                throw new IllegalStateException("valid nickname has no error");
            }
            return NicknamePolicy.error(field, reason);
        }
    }

    /** JSON 값 검사: 없음({@code null})·JSON null → 미등록, 문자열 → {@link #evaluate(String)}, 그 밖의 타입 → 거부 */
    public static Result evaluate(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return Result.ok(null);
        }
        if (!node.isString()) {
            return Result.fail(REASON_NOT_STRING);
        }
        return evaluate(node.asString());
    }

    public static Result evaluate(String raw) {
        if (raw == null) {
            return Result.ok(null);
        }
        String value = Normalizer.normalize(raw, Normalizer.Form.NFC).strip();
        if (value.isEmpty()) {
            return Result.ok(null);
        }
        if (value.codePoints().anyMatch(cp -> Character.isWhitespace(cp) || Character.isSpaceChar(cp))) {
            return Result.fail(REASON_SPACES);
        }
        int length = value.codePointCount(0, value.length());
        if (length < MIN_LENGTH || length > MAX_LENGTH) {
            return Result.fail(REASON_LENGTH);
        }
        if (!value.codePoints().allMatch(NicknamePolicy::allowed)) {
            return Result.fail(REASON_CHARS);
        }
        if (ReservedNicknames.isReserved(value)) {
            return Result.fail(REASON_RESERVED);
        }
        return Result.ok(value);
    }

    static boolean allowed(int cp) {
        return ReservedNicknames.isHangul(cp) || (cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z') || (cp >= '0' && cp <= '9')
                || cp == '_' || cp == '-';
    }

    /** 사유별 유형·한국어 문구 (설계 §5.2 문구표). 알 수 없는 사유는 설계 오류다 */
    public static FieldErrorDetail error(String field, String reason) {
        return switch (reason) {
            case REASON_MISSING -> FieldErrorDetail.of(field, reason, InputErrorKind.REQUIRED, InputErrorMessages.nicknameMissing());
            case REASON_NOT_STRING -> FieldErrorDetail.of(field, reason, InputErrorKind.FORMAT, InputErrorMessages.nicknameNotString());
            case REASON_SPACES -> FieldErrorDetail.of(field, reason, InputErrorKind.FORMAT, InputErrorMessages.nicknameSpaces());
            case REASON_LENGTH -> FieldErrorDetail.of(field, reason, InputErrorKind.RANGE,
                    InputErrorMessages.nicknameLength(MIN_LENGTH, MAX_LENGTH));
            case REASON_CHARS -> FieldErrorDetail.of(field, reason, InputErrorKind.FORMAT, InputErrorMessages.nicknameChars());
            case REASON_RESERVED -> FieldErrorDetail.of(field, reason, InputErrorKind.UNSUPPORTED_VALUE,
                    InputErrorMessages.nicknameReserved());
            default -> throw new IllegalArgumentException("unknown nickname reason");
        };
    }
}
