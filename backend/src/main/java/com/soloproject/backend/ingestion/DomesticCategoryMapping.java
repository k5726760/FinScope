package com.soloproject.backend.ingestion;

import java.util.Map;
import java.util.Optional;

import com.soloproject.backend.ledger.domain.StandardCategories;

/**
 * 가상 국내 카드 형식 {@code SOLO-CARD-V1}의 업종 → 표준 카테고리 매핑표 (SPEC §2.1 D2).
 * 명시적인 표만 쓰고, 표에 없는 업종은 추정하지 않는다(행 실패 UNKNOWN_CATEGORY, DATASET §4-3).
 * 표를 바꾸면 {@link #VERSION}을 올린다.
 */
public final class DomesticCategoryMapping {

    public static final String VERSION = "v1";

    private static final Map<String, String> MAPPING = Map.ofEntries(
            Map.entry("일반음식점", "Restaurants"),
            Map.entry("패스트푸드", "Fast Food"),
            Map.entry("커피전문점", "Coffee Shops"),
            Map.entry("주점", "Alcohol & Bars"),
            Map.entry("슈퍼마켓", "Groceries"),
            Map.entry("대형마트", "Groceries"),
            Map.entry("주유소", "Gas & Fuel"),
            Map.entry("이동통신", "Mobile Phone"),
            Map.entry("인터넷통신", "Internet"),
            Map.entry("공과금", "Utilities"),
            Map.entry("자동차보험", "Auto Insurance"),
            Map.entry("온라인쇼핑", "Shopping"),
            Map.entry("백화점", "Shopping"),
            Map.entry("전자제품", "Electronics & Software"),
            Map.entry("공연전시", "Entertainment"),
            Map.entry("영화관", "Movies & DVDs"),
            Map.entry("음원스트리밍", "Music"),
            Map.entry("OTT구독", "Television"),
            Map.entry("미용실", "Haircut"),
            Map.entry("인테리어", "Home Improvement"),
            Map.entry("주거비", "Mortgage & Rent"));

    static {
        MAPPING.values().forEach(code -> {
            if (!StandardCategories.contains(code)) {
                throw new IllegalStateException("not a standard category: " + code);
            }
        });
    }

    private DomesticCategoryMapping() {
    }

    /** 업종(앞뒤 공백 제거 후 정확히 일치) → 표준 카테고리 */
    public static Optional<String> toStandard(String industry) {
        return Optional.ofNullable(MAPPING.get(industry));
    }

    public static Map<String, String> entries() {
        return MAPPING;
    }
}
