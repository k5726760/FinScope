package com.soloproject.backend.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** 2026-12-03 P6-7d 개선 WU-D: 카테고리 표시명 22개 (결정 D5). Spring·DB 없음 */
class StandardCategoriesDisplayNameTest {

    /** 기존 코드 순서·규칙 (WU-D 전 값). 표시명 추가로 바뀌면 안 된다 */
    private static final List<String> CODES_BEFORE = List.of(
            "Alcohol & Bars", "Auto Insurance", "Coffee Shops", "Credit Card Payment", "Electronics & Software",
            "Entertainment", "Fast Food", "Food & Dining", "Gas & Fuel", "Groceries", "Haircut", "Home Improvement",
            "Internet", "Mobile Phone", "Mortgage & Rent", "Movies & DVDs", "Music", "Paycheck", "Restaurants",
            "Shopping", "Television", "Utilities");

    private static final Map<String, String> APPROVED = new LinkedHashMap<>();

    static {
        APPROVED.put("Restaurants", "외식");
        APPROVED.put("Fast Food", "패스트푸드");
        APPROVED.put("Coffee Shops", "카페");
        APPROVED.put("Alcohol & Bars", "주류·주점");
        APPROVED.put("Food & Dining", "기타 식비");
        APPROVED.put("Groceries", "장보기");
        APPROVED.put("Gas & Fuel", "주유·연료비");
        APPROVED.put("Shopping", "쇼핑");
        APPROVED.put("Electronics & Software", "전자제품·소프트웨어");
        APPROVED.put("Entertainment", "공연·여가");
        APPROVED.put("Movies & DVDs", "영화·영상");
        APPROVED.put("Music", "음악");
        APPROVED.put("Television", "TV·OTT");
        APPROVED.put("Haircut", "미용");
        APPROVED.put("Home Improvement", "인테리어·집수리");
        APPROVED.put("Mortgage & Rent", "주거비");
        APPROVED.put("Utilities", "공과금");
        APPROVED.put("Internet", "인터넷");
        APPROVED.put("Mobile Phone", "휴대폰 요금");
        APPROVED.put("Auto Insurance", "자동차 보험");
        APPROVED.put("Credit Card Payment", "카드 대금");
        APPROVED.put("Paycheck", "급여");
    }

    @Test
    void everyCodeHasTheApprovedDisplayNameAndCodesAndOrderAreUnchanged() {
        assertThat(StandardCategories.all()).extracting(StandardCategories.Category::code).containsExactlyElementsOf(CODES_BEFORE);
        assertThat(APPROVED).hasSize(22);
        assertThat(APPROVED.keySet()).containsExactlyInAnyOrderElementsOf(CODES_BEFORE);
        for (StandardCategories.Category c : StandardCategories.all()) {
            assertThat(c.displayName()).as(c.code()).isEqualTo(APPROVED.get(c.code()));
            assertThat(StandardCategories.displayName(c.code())).isEqualTo(c.displayName());
        }
        assertThat(StandardCategories.all()).extracting(StandardCategories.Category::displayName).doesNotHaveDuplicates();
    }

    @Test
    void rulesAreUnchangedAndDisplayNamesAreNotAcceptedAsCodes() {
        assertThat(StandardCategories.all()).filteredOn(StandardCategories.Category::fixedByRule)
                .extracting(StandardCategories.Category::code)
                .containsExactlyInAnyOrder("Mortgage & Rent", "Utilities", "Mobile Phone", "Internet", "Auto Insurance",
                        "Television");
        assertThat(StandardCategories.all()).filteredOn(StandardCategories.Category::recurrenceExcluded)
                .extracting(StandardCategories.Category::code)
                .containsExactlyInAnyOrder("Restaurants", "Groceries", "Gas & Fuel", "Shopping", "Fast Food",
                        "Coffee Shops", "Alcohol & Bars", "Food & Dining", "Entertainment", "Home Improvement",
                        "Electronics & Software");
        for (String name : APPROVED.values()) {
            assertThat(StandardCategories.contains(name)).as(name).isFalse();   // 요청·CSV 검증은 코드만 받는다
        }
        assertThat(StandardCategories.contains("Restaurants")).isTrue();
        assertThat(StandardCategories.displayName("Unknown Code")).isNull();
        assertThat(StandardCategories.displayName(null)).isNull();
    }
}
