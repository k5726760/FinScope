package com.soloproject.backend.profile;

import java.time.LocalDate;

import com.soloproject.backend.profile.domain.PayCycle;

/** 검증을 통과한 프로필 값 (내부 값 객체) */
public record ProfileValues(long currentBalance, LocalDate balanceAsOf, PayCycle payCycle, long payAmount,
                            Integer payday, LocalDate payAnchorDate, long targetSavings) {
}
