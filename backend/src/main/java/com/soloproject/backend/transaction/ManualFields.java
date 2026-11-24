package com.soloproject.backend.transaction;

import java.time.LocalDate;

/** 수동 거래에서 사용자가 입력·수정할 수 있는 원장 값 (SPEC §2.7, API §4.4) */
public record ManualFields(LocalDate transactedOn, String description, long amount, String txType, String category,
                           String accountName) {
}
