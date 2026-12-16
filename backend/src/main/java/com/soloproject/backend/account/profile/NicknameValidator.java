package com.soloproject.backend.account.profile;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

import tools.jackson.databind.JsonNode;

/** {@link ValidNickname} 검사기. 위반 메시지는 {@link NicknamePolicy}의 기계 판독용 사유 그대로다(중괄호·$ 없음 → 보간되지 않는다) */
public class NicknameValidator implements ConstraintValidator<ValidNickname, JsonNode> {

    @Override
    public boolean isValid(JsonNode value, ConstraintValidatorContext context) {
        NicknamePolicy.Result result = NicknamePolicy.evaluate(value);
        if (result.valid()) {
            return true;
        }
        context.disableDefaultConstraintViolation();
        context.buildConstraintViolationWithTemplate(result.reason()).addConstraintViolation();
        return false;
    }
}
