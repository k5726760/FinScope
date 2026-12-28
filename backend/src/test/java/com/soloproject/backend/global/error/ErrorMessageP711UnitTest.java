package com.soloproject.backend.global.error;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * P7-11C1 공통 오류 문구 3건 (2026-12-28 사용자 승인) — 단위, Spring·DB 없음.
 * message만 바꿨고 상태 코드와 오류 코드는 그대로다. 기능별 상세 문구(재무 프로필 없음·거래·업로드·공지)는 이 공통 문구로 덮어쓰지 않는다.
 */
class ErrorMessageP711UnitTest {

    @Test
    void commonMessagesAreTheConfirmedSentencesAndStatusesAreKept() {
        assertThat(ErrorCode.RESOURCE_NOT_FOUND.defaultMessage()).isEqualTo("요청한 정보를 찾을 수 없습니다.");
        assertThat(ErrorCode.RESOURCE_NOT_FOUND.status().value()).isEqualTo(404);
        assertThat(ErrorCode.PROFILE_REQUIRED.defaultMessage()).isEqualTo("재무정보를 먼저 등록해 주세요.");
        assertThat(ErrorCode.PROFILE_REQUIRED.status().value()).isEqualTo(422);
        assertThat(ErrorCode.INTERNAL_ERROR.defaultMessage()).isEqualTo("서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.");
        assertThat(ErrorCode.INTERNAL_ERROR.status().value()).isEqualTo(500);
    }
}
