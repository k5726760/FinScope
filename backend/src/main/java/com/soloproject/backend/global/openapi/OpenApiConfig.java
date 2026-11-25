package com.soloproject.backend.global.openapi;

import java.util.Map;

import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soloproject.backend.global.error.ErrorResponse;

import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.responses.ApiResponse;

/**
 * OpenAPI 문서 설정 (springdoc). 문서 자체는 local 프로필에서만 켜진다(application.yml / application-local.yml).
 * <ul>
 *   <li>JWT Bearer 보안 스키마 {@value #BEARER}: Swagger UI의 Authorize 버튼으로 토큰을 넣는다. 업무 API의 인증 규칙은 바꾸지 않는다.</li>
 *   <li>모든 4xx·5xx 응답에 공통 오류 형식(ErrorResponse, AGENTS §7)을 붙이고, 모든 API에 500, 인증 API에 401을 추가한다.</li>
 * </ul>
 */
@Configuration
@OpenAPIDefinition(info = @Info(title = "Asset Runway API",
        version = "v1",
        description = "P0~P2 범위: 인증, 재무 프로필, 수동 거래. 오류 응답은 모두 공통 형식(code, message, timestamp, traceId, errors)."))
@SecurityScheme(name = OpenApiConfig.BEARER, type = SecuritySchemeType.HTTP, scheme = "bearer", bearerFormat = "JWT",
        description = "POST /api/v1/auth/login 응답의 accessToken 값만 넣는다('Bearer ' 접두사 없이). 60분 뒤 만료.")
public class OpenApiConfig {

    public static final String BEARER = "bearerAuth";
    static final String ERROR_REF = "#/components/schemas/ErrorResponse";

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
            openApi.getPaths().values().forEach(path -> path.readOperations().forEach(op -> {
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
}
