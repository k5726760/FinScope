package com.soloproject.backend.ledger.domain;

import java.util.List;
import java.util.Map;
import java.util.Objects;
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

    /**
     * @param code        표준 카테고리 코드 (저장값·요청값·분석 입력값, 바뀌지 않는다)
     * @param displayName 사용자 화면 표시용 한국어 이름 (2026-12-03 P6-7d 개선 WU-D, 결정 D5). 표시 메타데이터일 뿐 저장·요청·분석에 쓰지 않는다
     */
    public record Category(String code, String displayName, boolean fixedByRule, boolean recurrenceExcluded) {
    }

    /** 코드 → 한국어 표시명 (D5 승인 표 22개). 코드 목록(CODES)과 정확히 같은 키여야 한다(단위 테스트가 대조) */
    private static final Map<String, String> DISPLAY_NAMES = Map.ofEntries(
            Map.entry("Restaurants", "외식"),
            Map.entry("Fast Food", "패스트푸드"),
            Map.entry("Coffee Shops", "카페"),
            Map.entry("Alcohol & Bars", "주류·주점"),
            Map.entry("Food & Dining", "기타 식비"),
            Map.entry("Groceries", "장보기"),
            Map.entry("Gas & Fuel", "주유·연료비"),
            Map.entry("Shopping", "쇼핑"),
            Map.entry("Electronics & Software", "전자제품·소프트웨어"),
            Map.entry("Entertainment", "공연·여가"),
            Map.entry("Movies & DVDs", "영화·영상"),
            Map.entry("Music", "음악"),
            Map.entry("Television", "TV·OTT"),
            Map.entry("Haircut", "미용"),
            Map.entry("Home Improvement", "인테리어·집수리"),
            Map.entry("Mortgage & Rent", "주거비"),
            Map.entry("Utilities", "공과금"),
            Map.entry("Internet", "인터넷"),
            Map.entry("Mobile Phone", "휴대폰 요금"),
            Map.entry("Auto Insurance", "자동차 보험"),
            Map.entry(CREDIT_CARD_PAYMENT, "카드 대금"),
            Map.entry("Paycheck", "급여"));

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
            .map(c -> new Category(c, Objects.requireNonNull(DISPLAY_NAMES.get(c), c), FIXED_BY_RULE.contains(c),
                    RECURRENCE_EXCLUDED.contains(c)))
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

    /** 한국어 표시명. 표준 코드가 아니면 {@code null} (표시용, 저장·분석에 쓰지 않는다) */
    public static String displayName(String code) {
        return code == null ? null : DISPLAY_NAMES.get(code);
    }

    public static boolean isCardPayment(String code) {
        return CREDIT_CARD_PAYMENT.equals(code);
    }
}
