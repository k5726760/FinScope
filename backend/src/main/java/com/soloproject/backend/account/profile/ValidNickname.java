package com.soloproject.backend.account.profile;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

/**
 * 회원가입의 선택 닉네임 검사 (PY Y1, SPEC §11.2). 대상은 JSON 값 그대로({@code JsonNode})이고 {@link NicknamePolicy}의 단계를 그대로 쓴다.
 * 없음·JSON null·정리 후 빈 값은 통과(미등록)다. 위반이면 기계 판독용 사유(예 {@value NicknamePolicy#REASON_LENGTH})가 메시지가 되고,
 * 사용자 문구는 {@code InputErrorClassifier}가 같은 정책을 다시 적용해 정한다.
 */
@Documented
@Constraint(validatedBy = NicknameValidator.class)
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
@Retention(RetentionPolicy.RUNTIME)
public @interface ValidNickname {

    String message() default "invalid nickname";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
