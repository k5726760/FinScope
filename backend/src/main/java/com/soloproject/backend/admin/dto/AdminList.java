package com.soloproject.backend.admin.dto;

import java.time.OffsetDateTime;
import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;

/** GET /api/v1/admin/admins (API §9.3). 관리자만, 페이지 없음 */
@Schema(description = "관리자 목록")
public record AdminList(List<Item> items) {

    @Schema(description = "관리자")
    public record Item(
            @Schema(example = "1") long userId,
            @Schema(example = "admin@example.com") String email,
            @Schema(description = "표시용 닉네임(보조 정보, 미등록이면 null, PY Y1). 권한 판정·대상 지정에 쓰지 않는다", nullable = true,
                    example = "운영담당") String nickname,
            @Schema(description = "마지막 ROLE_GRANT·BOOTSTRAP_PROMOTE 감사 기록 시각(KST, 초 단위). 기록이 없으면 null", nullable = true)
            OffsetDateTime grantedAt) {
    }
}
