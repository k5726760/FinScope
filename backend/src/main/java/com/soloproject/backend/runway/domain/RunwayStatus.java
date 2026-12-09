package com.soloproject.backend.runway.domain;

/** 런웨이 상태 (SPEC §3.D 상태표). 새 상태값을 만들지 않는다 */
public enum RunwayStatus {
    /** 장기 흑자(net ≥ 0), 기간 안에 잔액 ≤ 0인 날 없음 */
    SUSTAINABLE,
    /** 장기 흑자(net ≥ 0)지만 기간 안에 잔액 ≤ 0인 날 있음 */
    CASH_SHORTAGE,
    /** 장기 적자(net < 0). 기간 안 소진이 없으면 depletesBeyondHorizon */
    DEPLETING
}
