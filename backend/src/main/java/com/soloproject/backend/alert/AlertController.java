package com.soloproject.backend.alert;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorMessages;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.alert.dto.AlertPage;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.openapi.OpenApiConfig;
import com.soloproject.backend.global.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/** 알림 목록·읽음 (API §6, P6-5). 사용자 ID는 JWT sub에서만 얻는다 (AGENTS §5). */
@Tag(name = "알림", description = "이상 지출·일일 예산 초과 알림 조회와 읽음 처리 (API §6). 알림 생성은 분석 파이프라인이 한다")
@SecurityRequirement(name = OpenApiConfig.BEARER)
@RestController
public class AlertController {

    private final AlertService service;

    public AlertController(AlertService service) {
        this.service = service;
    }

    @Operation(summary = "알림 목록 (커서 페이지네이션)",
            description = "정렬: createdAt, id 내림차순. unreadOnly를 바꾸면 커서 없이 첫 페이지부터 다시 조회한다. "
                    + "커서는 정렬 키만 담으며 페이지 사이에 생긴 알림·읽음 변경까지 고정한 스냅샷을 보장하지 않는다")
    @ApiResponse(responseCode = "200", description = "items, nextCursor(마지막 페이지면 null), hasNext")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: unreadOnly가 true/false가 아님, limit 범위 밖·형식 오류, 잘못된 cursor")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED: 인증 없음 또는 토큰 오류")
    @ApiResponse(responseCode = "500", description = "INTERNAL_ERROR: 저장된 알림 데이터 오류 포함(내부 정보 없이 traceId만)")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자 (PX X6). 인증 후에는 같은 JWT로 바로 이용할 수 있다")
    @GetMapping("/api/v1/me/alerts")
    public AlertPage list(
            @AuthenticationPrincipal Jwt jwt,
            @Parameter(description = "true면 읽지 않은 알림만. 허용 값은 true/false뿐이다(기본 false)",
                    schema = @Schema(type = "boolean", defaultValue = "false", allowableValues = {"true", "false"}))
            @RequestParam(value = "unreadOnly", required = false) String unreadOnly,
            @Parameter(description = "페이지 크기 1~100", example = "50") @RequestParam(defaultValue = "50")
            @Min(value = 1, message = "must be between 1 and 100") @Max(value = 100, message = "must be between 1 and 100") int limit,
            @Parameter(description = "이전 응답의 nextCursor. 첫 페이지는 비운다") @RequestParam(required = false) String cursor) {
        return service.list(CurrentUser.id(jwt), unreadOnly(unreadOnly), limit, cursor);
    }

    @Operation(summary = "알림 읽음 처리", description = "본문 없음. 이미 읽은 알림도 204(멱등)")
    @ApiResponse(responseCode = "204", description = "읽음 처리됨 (본문 없음)")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: alertId 형식 오류")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED: 인증 없음 또는 토큰 오류")
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: 없거나 다른 사용자의 알림 (구분하지 않는다)")
    @ApiResponse(responseCode = "500", description = "INTERNAL_ERROR")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자 (PX X6). 인증 후에는 같은 JWT로 바로 이용할 수 있다")
    @PatchMapping("/api/v1/me/alerts/{alertId}/read")
    public ResponseEntity<Void> read(@AuthenticationPrincipal Jwt jwt, @PathVariable long alertId) {
        service.markRead(CurrentUser.id(jwt), alertId);
        return ResponseEntity.noContent().build();
    }

    /**
     * API §6: 기본 false, true/false 외의 값은 400. Spring 기본 boolean 변환은 yes·on·1 등도 받아들이므로
     * 이 API에서만 문자열로 받아 정확히 두 값만 허용한다(전역 변환 설정은 바꾸지 않는다). 대소문자도 구분한다.
     */
    static boolean unreadOnly(String value) {
        if (value == null) {
            return false;
        }
        return switch (value) {
            case "true" -> true;
            case "false" -> false;
            default -> throw ApiException.invalid(FieldErrorDetail.of("unreadOnly", "must be true or false",
                    InputErrorKind.UNSUPPORTED_VALUE, InputErrorMessages.booleanValue(InputErrorMessages.label("unreadOnly"))));
        };
    }
}
