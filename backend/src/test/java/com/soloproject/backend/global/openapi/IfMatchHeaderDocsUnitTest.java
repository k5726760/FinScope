package com.soloproject.backend.global.openapi;

import static org.assertj.core.api.Assertions.assertThat;

import com.soloproject.backend.profile.ProfileController;
import com.soloproject.backend.transaction.TransactionController;
import io.swagger.v3.oas.annotations.Parameter;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.RequestHeader;

/**
 * If-Match 요청 헤더 문서 (2026-12-03 P6-7d 개선 후보 6). Spring 컨텍스트·DB 없이 컨트롤러 어노테이션만 읽는다.
 * <ul>
 *   <li>고정 example이 없다: Swagger UI가 Try it out 입력 칸에 example을 미리 채워 최초 프로필 생성이 409로 실패하던 문제.</li>
 *   <li>설명이 ETag를 큰따옴표까지 그대로 보내는 방법을 안내하고, 프로필은 최초 생성 때 비워 두라고 안내한다.</li>
 *   <li>필수 여부(문서·실제 헤더 바인딩)는 바뀌지 않는다. 실제 필수 검사는 기존처럼 컨트롤러·서비스가 한다.</li>
 * </ul>
 * 생성된 OpenAPI 문서 전체 검증은 {@code OpenApiDocsEnabledIntegrationTest}(테스트 DB 사용)에 있다.
 */
class IfMatchHeaderDocsUnitTest {

    private record Doc(String where, Parameter parameter, RequestHeader header) {
    }

    private static Doc ifMatch(Class<?> controller, String methodName) {
        Method m = Arrays.stream(controller.getDeclaredMethods()).filter(x -> x.getName().equals(methodName))
                .findFirst().orElseThrow(() -> new AssertionError("no method " + methodName));
        java.lang.reflect.Parameter[] params = m.getParameters();
        for (java.lang.reflect.Parameter p : params) {
            Parameter doc = p.getAnnotation(Parameter.class);
            if (doc != null && "If-Match".equals(doc.name())) {
                return new Doc(controller.getSimpleName() + "." + methodName, doc, p.getAnnotation(RequestHeader.class));
            }
        }
        throw new AssertionError("no If-Match parameter on " + methodName);
    }

    private static List<Doc> all() {
        return List.of(ifMatch(ProfileController.class, "put"), ifMatch(TransactionController.class, "update"),
                ifMatch(TransactionController.class, "delete"),
                ifMatch(TransactionController.class, "confirmExpenseType"));
    }

    @Test
    void ifMatchHeadersHaveNoFixedExampleAndExplainQuotedEtags() {
        for (Doc d : all()) {
            assertThat(d.parameter().example()).as(d.where()).isEmpty();
            assertThat(d.parameter().examples()).as(d.where()).isEmpty();
            assertThat(d.parameter().schema().example()).as(d.where()).isEmpty();
            assertThat(d.parameter().description()).as(d.where()).contains("큰따옴표까지 그대로");
        }
    }

    @Test
    void profilePutExplainsCreateWithoutIfMatchAndUpdateWithEtag() {
        String description = ifMatch(ProfileController.class, "put").parameter().description();
        assertThat(description).contains("최초 생성: 비워 두세요", "기존 프로필 수정: 필수", "409");
    }

    @Test
    void requiredFlagsAndHeaderBindingAreUnchanged() {
        assertThat(ifMatch(ProfileController.class, "put").parameter().required()).isFalse();
        assertThat(ifMatch(TransactionController.class, "update").parameter().required()).isTrue();
        assertThat(ifMatch(TransactionController.class, "delete").parameter().required()).isFalse();
        assertThat(ifMatch(TransactionController.class, "confirmExpenseType").parameter().required()).isTrue();
        for (Doc d : all()) {
            // 바인딩은 기존처럼 선택(null 허용)이고, 필수 검사·형식 검사는 EntityTags가 한다
            assertThat(d.header()).as(d.where()).isNotNull();
            assertThat(d.header().value()).as(d.where()).isEqualTo("If-Match");
            assertThat(d.header().required()).as(d.where()).isFalse();
        }
    }
}
