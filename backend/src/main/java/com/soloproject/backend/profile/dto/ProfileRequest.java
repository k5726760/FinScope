package com.soloproject.backend.profile.dto;

import java.time.LocalDate;
import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import com.soloproject.backend.global.money.JsonIntegerAmountDeserializer;

import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * PUT /api/v1/me/financial-profile (API §3). 전체 교체.
 * 금액 범위는 API §1.2: currentBalance·payAmount·targetSavings 0 ~ 999,999,999,999.
 * 주기별 필드 조합(payday / payAnchorDate)과 balanceAsOf 미래 금지는 서비스에서 검사한다.
 * 금액 세 필드는 JSON 정수 토큰만 받는다({@link JsonIntegerAmountDeserializer}, 2026-12-02 P6-7a 후속: 소수·문자열 금액 수용 결함 수정).
 * <p>PX X11: {@code payCycle}에 WEEKLY·DAILY·NONE을 더하고 {@code workDays}(DAILY만, 요일 코드 배열)를 받는다. {@code payCycle}의
 * 기계 판독용 {@code reason}("must be MONTHLY or BIWEEKLY")은 기존 호환용 계약이라 그대로 두며 실제 허용값 목록을 뜻하지 않는다
 * (사용자 안내는 {@code message}, API §1.5·§9.5).
 * <p>PX X12: {@code payCycle}에 IRREGULAR(비정기 소득)를 더하고 {@code expectedMonthlyIncome}(IRREGULAR만, 선택)을 받는다. null은
 * "입력 안 함", 0은 "예상 소득 0원 명시"로 서로 다른 값이다. 예상 소득은 확정 소득이 아니다(런웨이 미래 입금에 쓰지 않는다).
 */
@Schema(description = "재무 프로필 (전체 교체). MONTHLY: payday 필수. BIWEEKLY·WEEKLY: payAnchorDate 필수. DAILY: workDays 필수. "
        + "NONE: payAmount 0, 지급 일정 필드 없음. IRREGULAR(비정기 소득): payAmount 0, 지급 일정 필드 없음, expectedMonthlyIncome 선택. "
        + "그 주기에서 쓰지 않는 필드는 null")
public record ProfileRequest(
        @NotNull(message = "must not be null") @Min(value = 0, message = "must be greater than or equal to 0")
        @Max(value = 999_999_999_999L, message = "must be less than or equal to 999999999999")
        @JsonDeserialize(using = JsonIntegerAmountDeserializer.class)
        @Schema(description = "현금성 자산(원)", example = "5000000") Long currentBalance,

        @NotNull(message = "must not be null")
        @Schema(description = "잔액 기준일 = 분석 기준일. 오늘(KST) 이하", example = "2019-10-01") LocalDate balanceAsOf,

        @NotNull(message = "must not be null")
        @Pattern(regexp = "MONTHLY|BIWEEKLY|WEEKLY|DAILY|NONE|IRREGULAR", message = "must be MONTHLY or BIWEEKLY")
        @Schema(allowableValues = {"MONTHLY", "BIWEEKLY", "WEEKLY", "DAILY", "NONE", "IRREGULAR"}, example = "BIWEEKLY") String payCycle,

        @NotNull(message = "must not be null") @Min(value = 0, message = "must be greater than or equal to 0")
        @Max(value = 999_999_999_999L, message = "must be less than or equal to 999999999999")
        @JsonDeserialize(using = JsonIntegerAmountDeserializer.class)
        @Schema(description = "회당 세후 급여(원). DAILY는 일급, NONE·IRREGULAR는 0만", example = "2690000") Long payAmount,

        @Min(value = 1, message = "must be between 1 and 28") @Max(value = 28, message = "must be between 1 and 28")
        @Schema(description = "MONTHLY만 1~28, 그 밖의 주기면 null", nullable = true) Integer payday,

        @Schema(description = "BIWEEKLY·WEEKLY만: 실제 지급일 하나(이후 14일·7일 간격), 그 밖의 주기면 null", example = "2019-09-27",
                nullable = true)
        LocalDate payAnchorDate,

        @Min(value = 0, message = "must be greater than or equal to 0")
        @Max(value = 999_999_999_999L, message = "must be less than or equal to 999999999999")
        @JsonDeserialize(using = JsonIntegerAmountDeserializer.class)
        @Schema(description = "목표 저축액(원), 생략 시 0", example = "0") Long targetSavings,

        @JsonDeserialize(using = WorkDaysJsonDeserializer.class)
        @Schema(description = "DAILY만: 근무 요일 MON·TUE·WED·THU·FRI·SAT·SUN 중 1~7개(대문자, 중복·빈 배열 불가), 그 밖의 주기면 null. "
                + "공휴일은 자동으로 빼지 않는다", example = "[\"MON\", \"WED\", \"FRI\"]", nullable = true)
        List<String> workDays,

        @Min(value = 0, message = "must be greater than or equal to 0")
        @Max(value = 999_999_999_999L, message = "must be less than or equal to 999999999999")
        @JsonDeserialize(using = JsonIntegerAmountDeserializer.class)
        @Schema(description = "IRREGULAR만: 예상 월 소득(원) 0 ~ 999,999,999,999, 선택. null = 입력 안 함, 0 = 0원 명시(서로 다른 값). "
                + "확정 소득이 아니라 런웨이 계산에 넣지 않고 일일 예산 기준과 예상 순현금흐름 참고값에만 쓴다. 그 밖의 주기면 null",
                example = "1500000", nullable = true)
        Long expectedMonthlyIncome) {

    /** 근무 요일이 없는 요청 (X10까지의 생성자, 호환 유지) */
    public ProfileRequest(Long currentBalance, LocalDate balanceAsOf, String payCycle, Long payAmount, Integer payday,
                          LocalDate payAnchorDate, Long targetSavings) {
        this(currentBalance, balanceAsOf, payCycle, payAmount, payday, payAnchorDate, targetSavings, null, null);
    }

    /** 예상 월 소득이 없는 요청 (X11까지의 생성자, 호환 유지) */
    public ProfileRequest(Long currentBalance, LocalDate balanceAsOf, String payCycle, Long payAmount, Integer payday,
                          LocalDate payAnchorDate, Long targetSavings, List<String> workDays) {
        this(currentBalance, balanceAsOf, payCycle, payAmount, payday, payAnchorDate, targetSavings, workDays, null);
    }
}
