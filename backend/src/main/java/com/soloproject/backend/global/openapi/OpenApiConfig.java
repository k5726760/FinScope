package com.soloproject.backend.global.openapi;

import java.util.Map;
import java.util.Set;

import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soloproject.backend.global.config.SecurityConfig;
import com.soloproject.backend.global.error.ErrorResponse;

import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.PathItem.HttpMethod;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;

/**
 * OpenAPI 문서 설정 (springdoc). 문서 자체는 local 프로필에서만 켜진다(application.yml / application-local.yml).
 * <ul>
 *   <li>JWT Bearer 보안 스키마 {@value #BEARER}: Swagger UI의 Authorize 버튼으로 토큰을 넣는다. 업무 API의 인증 규칙은 바꾸지 않는다.</li>
 *   <li>모든 4xx·5xx 응답에 공통 오류 형식(ErrorResponse, AGENTS §7)을 붙이고, 모든 API에 500, 인증 API에 401을 추가한다.</li>
 *   <li>점검 중 막히는 API에만 점검 503 설명을 붙인다. 이미 있는 503 설명은 지우지 않고 뒤에 덧붙인다.</li>
 * </ul>
 */
@Configuration
@OpenAPIDefinition(info = @Info(title = "FinScope API",
        version = "v1",
        description = "개인 재무 관리 서비스 FinScope의 API: 회원과 인증, 재무정보, 거래와 CSV 업로드, 소비 분석과 일일 예산, "
                + "지출 예측과 잔액 전망, 소득 변화 분석, 알림, 공지와 점검 안내, 관리자 기능. 오류 응답은 모두 공통 형식(code, message, timestamp, traceId, errors)."))
@SecurityScheme(name = OpenApiConfig.BEARER, type = SecuritySchemeType.HTTP, scheme = "bearer", bearerFormat = "JWT",
        description = "POST /api/v1/auth/login 응답의 accessToken 값만 넣는다('Bearer ' 접두사 없이). 60분 뒤 만료.")
public class OpenApiConfig {

    public static final String BEARER = "bearerAuth";
    static final String ERROR_REF = "#/components/schemas/ErrorResponse";
    static final String MAINTENANCE_503 = "SERVICE_MAINTENANCE·SERVICE_STATUS_UNAVAILABLE: 점검 중";
    /** 점검 중에도 허용되는 /me API. 실제 규칙(SecurityConfig)과 같은지는 MaintenanceOpenApiContractIntegrationTest가 확인한다 */
    private static final Set<String> MAINTENANCE_ALLOWED = Set.of("GET " + SecurityConfig.ME_PATH,
            "POST " + SecurityConfig.LOGOUT_ALL_PATH, "PUT " + SecurityConfig.PASSWORD_CHANGE_PATH);

    @Bean
    @SuppressWarnings("rawtypes")
    public OpenApiCustomizer commonErrorResponses() {
        return openApi -> {
            if (openApi.getComponents() == null) {
                openApi.setComponents(new Components());
            }
            Map<String, Schema> errorSchemas = ModelConverters.getInstance().readAll(ErrorResponse.class);
            errorSchemas.forEach(openApi.getComponents()::addSchemas);
            if (openApi.getPaths() == null) {
                return;
            }
            openApi.getPaths().forEach((path, item) -> item.readOperationsMap().forEach((method, op) -> {
                if (op.getResponses() == null) {
                    return;
                }
                boolean secured = op.getSecurity() != null && !op.getSecurity().isEmpty();
                if (secured && !op.getResponses().containsKey("401")) {
                    op.getResponses().addApiResponse("401", new ApiResponse()
                            .description("UNAUTHORIZED: 토큰 없음·위조·만료"));
                }
                if (!op.getResponses().containsKey("500")) {
                    op.getResponses().addApiResponse("500", new ApiResponse()
                            .description("INTERNAL_ERROR: 예상하지 못한 오류(내부 정보 없이 traceId만)"));
                }
                if (blockedDuringMaintenance(method, path)) {
                    describeMaintenance(op.getResponses());
                }
                // 실제 4xx·5xx 응답 본문은 항상 ErrorResponse다. springdoc이 반환 타입을 오류 응답에도 자동으로 붙이므로 덮어쓴다.
                op.getResponses().forEach((code, response) -> {
                    if (code.startsWith("4") || code.startsWith("5")) {
                        response.setContent(new Content().addMediaType("application/json",
                                new MediaType().schema(new Schema<>().$ref(ERROR_REF))));
                    }
                });
            }));
        };
    }

    private static boolean blockedDuringMaintenance(HttpMethod method, String path) {
        if (path.equals(SecurityConfig.SIGNUP_PATH)) {
            return method == HttpMethod.POST;
        }
        boolean me = path.equals(SecurityConfig.ME_PATH) || path.startsWith(SecurityConfig.ME_PATH + "/");
        return me && !MAINTENANCE_ALLOWED.contains(method + " " + path);
    }

    private static void describeMaintenance(ApiResponses responses) {
        ApiResponse existing = responses.get("503");
        if (existing == null) {
            responses.addApiResponse("503", new ApiResponse().description(MAINTENANCE_503));
        } else if (!existing.getDescription().contains("SERVICE_MAINTENANCE")) {
            existing.setDescription(existing.getDescription() + " / " + MAINTENANCE_503);
        }
    }
}
