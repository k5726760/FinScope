package com.soloproject.backend.runway;

import java.time.LocalDate;
import java.util.Objects;

import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.profile.domain.WorkDays;

/**
 * 런웨이 계산에 쓰는 재무 프로필 값의 불변 사본 (P6-3). 짧은 읽기 트랜잭션 안에서 만들고 트랜잭션이 끝난 뒤에만 쓴다
 * (지연 로딩·관리 엔티티 없음). 시뮬레이션 가정값은 이 사본에서 새 값을 만들 뿐 원본·DB를 바꾸지 않는다.
 *
 * @param targetSavings 프로필의 기본 목표 저축액 ({@code financial_profiles.target_savings}, 0 이상). 런웨이 계산(SPEC §3.D)에는
 *                      쓰지 않고, 급여 시뮬레이션에서 요청이 생략했을 때의 기본값이다(SPEC §3.E, P6-4)
 * @param workDays      DAILY 근무 요일 (그 밖의 주기는 null, PX X11)
 * @param expectedMonthlyIncome IRREGULAR 예상 월 소득 (없으면 null, 그 밖의 주기는 null, PX X12). 런웨이 계산에는 쓰지 않고
 *                      예상 순현금흐름 참고값에만 쓴다
 */
public record RunwayProfile(long version, long currentBalance, LocalDate balanceAsOf, PayCycle payCycle, long payAmount,
                            Integer payday, LocalDate payAnchorDate, long targetSavings, WorkDays workDays,
                            Long expectedMonthlyIncome) {

    public RunwayProfile {
        Objects.requireNonNull(balanceAsOf, "balanceAsOf");
        Objects.requireNonNull(payCycle, "payCycle");
    }

    /** 근무 요일이 없는 프로필 (X10까지의 생성자, 호환 유지) */
    public RunwayProfile(long version, long currentBalance, LocalDate balanceAsOf, PayCycle payCycle, long payAmount,
                         Integer payday, LocalDate payAnchorDate, long targetSavings) {
        this(version, currentBalance, balanceAsOf, payCycle, payAmount, payday, payAnchorDate, targetSavings, null, null);
    }

    /** 예상 월 소득이 없는 프로필 (X11까지의 생성자, 호환 유지) */
    public RunwayProfile(long version, long currentBalance, LocalDate balanceAsOf, PayCycle payCycle, long payAmount,
                         Integer payday, LocalDate payAnchorDate, long targetSavings, WorkDays workDays) {
        this(version, currentBalance, balanceAsOf, payCycle, payAmount, payday, payAnchorDate, targetSavings, workDays, null);
    }
}
