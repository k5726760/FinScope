package com.soloproject.backend.ledger.domain;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 표준 카테고리 (API §4.5). 목록은 D1의 카테고리 22개를 후보로 썼다(DATASET §2.1).
 * 분류 정책은 SPEC §3.A를 그대로 따른다:
 * - 카테고리 규칙 FIXED: Mortgage & Rent, Utilities, Mobile Phone, Internet, Auto Insurance, Television
 * - 반복 판정 제외: Restaurants, Groceries, Gas & Fuel, Shopping, Fast Food, Coffee Shops, Alcohol & Bars,
 *   Food & Dining, Entertainment, Home Improvement, Electronics & Software
 * - Credit Card Payment는 카드대금 이체로 집계에서 제외한다(SPEC §2.2 규칙 2, exclusion_reason = CARD_PAYMENT).
 */
public final class StandardCategories {

    public static final String CREDIT_CARD_PAYMENT = "Credit Card Payment";

    public record Category(String code, boolean fixedByRule, boolean recurrenceExcluded) {
    }

    private static final Set<String> FIXED_BY_RULE =
            Set.of("Mortgage & Rent", "Utilities", "Mobile Phone", "Internet", "Auto Insurance", "Television");

    private static final Set<String> RECURRENCE_EXCLUDED = Set.of("Restaurants", "Groceries", "Gas & Fuel", "Shopping",
            "Fast Food", "Coffee Shops", "Alcohol & Bars", "Food & Dining", "Entertainment", "Home Improvement",
            "Electronics & Software");

    private static final List<String> CODES = List.of(
            "Alcohol & Bars", "Auto Insurance", "Coffee Shops", CREDIT_CARD_PAYMENT, "Electronics & Software",
            "Entertainment", "Fast Food", "Food & Dining", "Gas & Fuel", "Groceries", "Haircut", "Home Improvement",
            "Internet", "Mobile Phone", "Mortgage & Rent", "Movies & DVDs", "Music", "Paycheck", "Restaurants",
            "Shopping", "Television", "Utilities");

    private static final List<Category> ALL = CODES.stream()
            .map(c -> new Category(c, FIXED_BY_RULE.contains(c), RECURRENCE_EXCLUDED.contains(c)))
            .toList();

    private static final Map<String, Category> BY_CODE =
            ALL.stream().collect(Collectors.toUnmodifiableMap(Category::code, Function.identity()));

    private StandardCategories() {
    }

    public static List<Category> all() {
        return ALL;
    }

    public static boolean contains(String code) {
        return code != null && BY_CODE.containsKey(code);
    }

    public static boolean isCardPayment(String code) {
        return CREDIT_CARD_PAYMENT.equals(code);
    }
}
