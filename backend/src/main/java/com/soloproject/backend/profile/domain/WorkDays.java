package com.soloproject.backend.profile.domain;

import java.time.DayOfWeek;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code DAILY} 근무 요일 (SPEC §10.9, SCHEMA §12.6, PX X11). DB {@code financial_profiles.work_days}는 비트마스크
 * (월 = 1, 화 = 2, 수 = 4, 목 = 8, 금 = 16, 토 = 32, 일 = 64, 유효 범위 1~127)이고 API는 요일 코드 목록이다.
 * <p>값은 마스크 하나라 입력 순서와 무관하게 같은 요일 집합이면 같은 값이다. 응답 목록은 항상 월요일 → 일요일 순서다.
 * 공휴일을 자동으로 빼지 않는다(확정된 한계).
 */
public record WorkDays(int mask) {

    public static final int MIN_MASK = 1;
    public static final int MAX_MASK = 127;

    /** API 요일 코드 (월 → 일 순서, 인덱스 i의 비트 = 1 << i) */
    public static final List<String> CODES = List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN");

    public WorkDays {
        if (mask < MIN_MASK || mask > MAX_MASK) {
            throw new IllegalArgumentException("workDays mask must be within 1..127");
        }
    }

    /**
     * 정확한 대문자 요일 코드 목록 → 근무 요일. 1~7개, 중복·목록 밖 값·null 요소는 {@link IllegalArgumentException}
     * (자동 대문자 변환·중복 제거를 하지 않는다). 사용자 입력 원문을 문구에 넣지 않는다.
     */
    public static WorkDays fromCodes(List<String> codes) {
        if (!isValidCodes(codes)) {
            throw new IllegalArgumentException("workDays must be 1 to 7 distinct day codes");
        }
        int mask = 0;
        for (String code : codes) {
            mask |= 1 << CODES.indexOf(code);
        }
        return new WorkDays(mask);
    }

    /** {@link #fromCodes}가 받는 목록인지 (1~7개, 모두 정확한 요일 코드, 중복 없음) */
    public static boolean isValidCodes(List<String> codes) {
        if (codes == null || codes.isEmpty() || codes.size() > CODES.size()) {
            return false;
        }
        int seen = 0;
        for (String code : codes) {
            int i = code == null ? -1 : CODES.indexOf(code);
            if (i < 0 || (seen & (1 << i)) != 0) {
                return false;
            }
            seen |= 1 << i;
        }
        return true;
    }

    /**
     * DB 값 → 근무 요일. NULL이면 {@code null}(DAILY가 아닌 주기). 범위 밖이면 계약 위반 {@link IllegalArgumentException}
     * (문구에 저장된 값을 넣지 않는다, {@link PayCycle#fromDatabase}와 같은 방식).
     */
    public static WorkDays fromDatabase(Integer stored) {
        if (stored == null) {
            return null;
        }
        if (stored < MIN_MASK || stored > MAX_MASK) {
            throw new IllegalArgumentException("work_days contract violation: unsupported stored value");
        }
        return new WorkDays(stored);
    }

    /** 근무 요일 수 k (1~7) */
    public int count() {
        return Integer.bitCount(mask);
    }

    public boolean contains(DayOfWeek day) {
        return (mask & (1 << (day.getValue() - 1))) != 0;
    }

    /** 응답용 요일 코드 (월 → 일 순서) */
    public List<String> codes() {
        List<String> out = new ArrayList<>(count());
        for (int i = 0; i < CODES.size(); i++) {
            if ((mask & (1 << i)) != 0) {
                out.add(CODES.get(i));
            }
        }
        return List.copyOf(out);
    }
}
