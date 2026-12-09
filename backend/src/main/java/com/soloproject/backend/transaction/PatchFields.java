package com.soloproject.backend.transaction;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.InputErrorMessages;

import tools.jackson.databind.JsonNode;

/**
 * PATCH /api/v1/me/transactions/{id} 본문 (API §4.4): 바꿀 필드만 보낸다.
 * 보내지 않은 필드는 그대로 둔다. accountName만 null로 지울 수 있다. 모르는 필드는 400.
 */
public final class PatchFields {

    private static final Set<String> ALLOWED =
            Set.of("transactedOn", "description", "amount", "txType", "category", "accountName");

    private LocalDate transactedOn;
    private String description;
    private Long amount;
    private String txType;
    private String category;
    private boolean accountNameSet;
    private String accountName;

    private PatchFields() {
    }

    public static PatchFields parse(JsonNode body) {
        List<FieldErrorDetail> errors = new ArrayList<>();
        if (body == null || !body.isObject()) {
            throw ApiException.invalid(FieldErrorDetail.of("body", "must be a JSON object", InputErrorKind.FORMAT,
                    InputErrorMessages.jsonObject()));
        }
        PatchFields p = new PatchFields();
        for (String name : body.propertyNames()) {
            JsonNode v = body.get(name);
            if (!ALLOWED.contains(name)) {
                errors.add(FieldErrorDetail.of(name, "unknown or read-only field", InputErrorKind.UNSUPPORTED_FIELD,
                        InputErrorMessages.unsupportedOrReadOnlyField()));
                continue;
            }
            if (name.equals("accountName")) {
                p.accountNameSet = true;
                if (v.isNull()) {
                    p.accountName = null;
                } else if (!v.isString() || v.asString().length() > 50) {
                    errors.add(FieldErrorDetail.of(name, "must be a string of at most 50 characters or null",
                            v.isString() ? InputErrorKind.RANGE : InputErrorKind.FORMAT,
                            v.isString() ? InputErrorMessages.length(InputErrorMessages.label(name), 0, 50)
                                    : InputErrorMessages.typeFormat(InputErrorMessages.label(name))));
                } else {
                    p.accountName = v.asString();
                }
                continue;
            }
            if (v == null || v.isNull()) {
                errors.add(FieldErrorDetail.of(name, "must not be null", InputErrorKind.REQUIRED,
                        InputErrorMessages.required(InputErrorMessages.label(name))));
                continue;
            }
            switch (name) {
                case "transactedOn" -> {
                    try {
                        p.transactedOn = v.isString() ? LocalDate.parse(v.asString()) : null;
                    } catch (DateTimeParseException e) {
                        p.transactedOn = null;
                    }
                    if (p.transactedOn == null) {
                        errors.add(FieldErrorDetail.of(name, "must be a date (YYYY-MM-DD)", InputErrorKind.FORMAT,
                                InputErrorMessages.date(InputErrorMessages.label(name))));
                    }
                }
                case "description" -> {
                    if (!v.isString() || v.asString().isBlank() || v.asString().length() > 200) {
                        // 판정 집합은 그대로, 유형만 나눈다: 문자열 아님 → 형식, 비었거나 공백만 → 필수, 200자 초과 → 범위
                        String label = InputErrorMessages.label(name);
                        errors.add(!v.isString()
                                ? FieldErrorDetail.of(name, "must be a non-blank string of at most 200 characters",
                                        InputErrorKind.FORMAT, InputErrorMessages.typeFormat(label))
                                : v.asString().isBlank()
                                ? FieldErrorDetail.of(name, "must be a non-blank string of at most 200 characters",
                                        InputErrorKind.REQUIRED, InputErrorMessages.requiredNotBlank(label))
                                : FieldErrorDetail.of(name, "must be a non-blank string of at most 200 characters",
                                        InputErrorKind.RANGE, InputErrorMessages.length(label, 0, 200)));
                    } else {
                        p.description = v.asString();
                    }
                }
                case "amount" -> {
                    FieldErrorDetail amountError = InputErrorMessages.amountError(name, v, 1,
                            "must be an integer between 1 and 999999999999");
                    if (amountError != null) {
                        errors.add(amountError);
                    } else {
                        p.amount = v.asLong();
                    }
                }
                case "txType" -> {
                    if (!v.isString() || !Set.of("INCOME", "EXPENSE").contains(v.asString())) {
                        errors.add(FieldErrorDetail.of(name, "must be INCOME or EXPENSE",
                                v.isString() ? InputErrorKind.UNSUPPORTED_VALUE : InputErrorKind.FORMAT,
                                InputErrorMessages.allowedValues(InputErrorMessages.label(name), List.of("INCOME", "EXPENSE"))));
                    } else {
                        p.txType = v.asString();
                    }
                }
                case "category" -> {
                    if (!v.isString()) {
                        errors.add(FieldErrorDetail.of(name, "must be a string", InputErrorKind.FORMAT,
                                InputErrorMessages.typeFormat(InputErrorMessages.label(name))));
                    } else {
                        p.category = v.asString();
                    }
                }
                default -> throw new IllegalStateException(name);
            }
        }
        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }
        return p;
    }

    public ManualFields applyTo(ManualFields current) {
        return new ManualFields(
                transactedOn != null ? transactedOn : current.transactedOn(),
                description != null ? description : current.description(),
                amount != null ? amount : current.amount(),
                txType != null ? txType : current.txType(),
                category != null ? category : current.category(),
                accountNameSet ? accountName : current.accountName());
    }
}
