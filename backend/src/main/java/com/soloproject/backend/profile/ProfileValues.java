package com.soloproject.backend.profile;

import java.time.LocalDate;

import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.profile.domain.WorkDays;

/**
 * 검증을 통과한 프로필 값 (내부 값 객체). {@code workDays}는 DAILY만 (그 밖의 주기는 null, PX X11).
 * {@code expectedMonthlyIncome}은 IRREGULAR만 (null = 입력 안 함, 0 = 0원 명시, 그 밖의 주기는 null, PX X12)
 */
public record ProfileValues(long currentBalance, LocalDate balanceAsOf, PayCycle payCycle, long payAmount,
                            Integer payday, LocalDate payAnchorDate, long targetSavings, WorkDays workDays,
                            Long expectedMonthlyIncome) {
}
