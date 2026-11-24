package com.soloproject.backend.transaction;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;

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
            throw ApiException.invalid("body", "must be a JSON object");
        }
        PatchFields p = new PatchFields();
        for (String name : body.propertyNames()) {
            JsonNode v = body.get(name);
            if (!ALLOWED.contains(name)) {
                errors.add(new FieldErrorDetail(name, "unknown or read-only field"));
                continue;
            }
            if (name.equals("accountName")) {
                p.accountNameSet = true;
                if (v.isNull()) {
                    p.accountName = null;
                } else if (!v.isString() || v.asString().length() > 50) {
                    errors.add(new FieldErrorDetail(name, "must be a string of at most 50 characters or null"));
                } else {
                    p.accountName = v.asString();
                }
                continue;
            }
            if (v == null || v.isNull()) {
                errors.add(new FieldErrorDetail(name, "must not be null"));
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
                        errors.add(new FieldErrorDetail(name, "must be a date (YYYY-MM-DD)"));
                    }
                }
                case "description" -> {
                    if (!v.isString() || v.asString().isBlank() || v.asString().length() > 200) {
                        errors.add(new FieldErrorDetail(name, "must be a non-blank string of at most 200 characters"));
                    } else {
                        p.description = v.asString();
                    }
                }
                case "amount" -> {
                    if (!v.isIntegralNumber() || !v.canConvertToLong() || v.asLong() < 1 || v.asLong() > 999_999_999_999L) {
                        errors.add(new FieldErrorDetail(name, "must be an integer between 1 and 999999999999"));
                    } else {
                        p.amount = v.asLong();
                    }
                }
                case "txType" -> {
                    if (!v.isString() || !Set.of("INCOME", "EXPENSE").contains(v.asString())) {
                        errors.add(new FieldErrorDetail(name, "must be INCOME or EXPENSE"));
                    } else {
                        p.txType = v.asString();
                    }
                }
                case "category" -> {
                    if (!v.isString()) {
                        errors.add(new FieldErrorDetail(name, "must be a string"));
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
