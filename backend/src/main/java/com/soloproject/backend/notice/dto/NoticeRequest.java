package com.soloproject.backend.notice.dto;

import java.time.OffsetDateTime;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * POST·PUT /api/v1/admin/notices (API §9.4, PX X8). PUT은 모든 필드를 이 값으로 교체한다. 알 수 없는 필드는 400(엄격 DTO, WebConfig).
 * 검증(필수·공백·코드 포인트 길이·기간)은 {@code NoticeInput}이 한다. 시각은 오프셋을 포함한 ISO-8601이고 초 단위로 저장한다(초 미만 버림).
 */
@Schema(description = "공지 생성·수정 요청. 제목·본문은 일반 텍스트(HTML을 해석하지 않는다)")
public record NoticeRequest(
        @Schema(description = "제목 1~100자(유니코드 코드 포인트). 공백만으로는 안 된다", example = "서비스 이용 안내") String title,
        @Schema(description = "본문 1~5,000자(유니코드 코드 포인트). 공백만으로는 안 된다", example = "공지 본문입니다.") String body,
        @Schema(description = "상단 고정. 생략·null이면 false. 게시 중 고정은 최대 5개", nullable = true, example = "false") Boolean pinned,
        @Schema(description = "노출 시작(포함). null이면 게시 즉시", nullable = true, example = "2026-12-12T09:00:00+09:00")
        OffsetDateTime publishStartsAt,
        @Schema(description = "노출 종료(제외). null이면 종료 없음. 시작이 있으면 시작보다 뒤여야 한다", nullable = true,
                example = "2026-12-31T00:00:00+09:00") OffsetDateTime publishEndsAt) {
}
