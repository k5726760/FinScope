package com.soloproject.backend.global.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.charset.StandardCharsets;
import java.security.CodeSource;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.admin.dto.RoleChangeRequest;
import com.soloproject.backend.notice.dto.NoticeRequest;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.exc.PropertyBindingException;
import tools.jackson.databind.json.JsonMapper;

/**
 * 단위 테스트 (PX X8 D7, API §9 "모든 새 요청 DTO는 엄격"): 운영 Controller(build/classes/java/main)의 모든 {@code @RequestBody} 타입이
 * {@link WebConfig#STRICT_BODY_TYPES}에 등록됐거나, 명세된 예외(JsonNode로 받아 직접 필드를 검사하는 소득 시뮬레이션·런웨이·거래 PATCH 본문, F7)다.
 * multipart 업로드는 {@code @RequestBody}가 아니므로 대상이 아니다. Spring 컨텍스트·DB 없음(클래스 스캔과 리플렉션만).
 * <p>
 * X7 역할 변경 요청(RoleChangeRequest)이 등록 누락으로 알 수 없는 필드를 무시하던 결함(설계 검토 D7)의 회귀 방지다.
 */
class StrictRequestBodyCompletenessUnitTest {

    /** 엄격 DTO 대상이 아닌 본문 타입과 근거 (WebConfig 주석·F7) */
    private static final Map<Class<?>, String> EXEMPT = Map.of(JsonNode.class,
            "JsonNode로 받아 컨트롤러가 허용 필드를 직접 검사한다(소득 시뮬레이션·런웨이·거래 PATCH, F7)");

    private static boolean production(Class<?> type) {
        CodeSource source = type.getProtectionDomain() == null ? null : type.getProtectionDomain().getCodeSource();
        return source != null && source.getLocation() != null
                && source.getLocation().toString().replace('\\', '/').endsWith("/build/classes/java/main/");
    }

    /** 운영 컨트롤러의 {@code @RequestBody} 타입 → 쓰는 곳(클래스#메서드) */
    private static TreeMap<String, TreeSet<String>> requestBodyTypes() throws ClassNotFoundException {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        TreeMap<String, TreeSet<String>> found = new TreeMap<>();
        int controllers = 0;
        for (BeanDefinition bd : scanner.findCandidateComponents("com.soloproject.backend")) {
            Class<?> controller = Class.forName(bd.getBeanClassName());
            if (!production(controller)) {
                continue;   // 테스트 소스의 테스트 전용 컨트롤러
            }
            controllers++;
            for (Method m : controller.getDeclaredMethods()) {
                for (Parameter p : m.getParameters()) {
                    if (p.isAnnotationPresent(RequestBody.class)) {
                        found.computeIfAbsent(p.getType().getName(), k -> new TreeSet<>()).add(controller.getSimpleName() + "#" + m.getName());
                    }
                }
            }
        }
        assertThat(controllers).as("운영 컨트롤러를 찾지 못함(스캔 경로 오류)").isGreaterThan(10);
        return found;
    }

    @Test
    void everyProductionRequestBodyTypeIsStrictOrADocumentedException() throws Exception {
        TreeMap<String, TreeSet<String>> types = requestBodyTypes();
        System.out.println("[x8-strict-body] request body types=" + types);
        TreeSet<String> missing = new TreeSet<>();
        for (String name : types.keySet()) {
            Class<?> type = Class.forName(name);
            if (!WebConfig.STRICT_BODY_TYPES.contains(type) && !EXEMPT.containsKey(type)) {
                missing.add(name + " " + types.get(name));
            }
        }
        assertThat(missing).as("엄격 DTO 등록이 빠진 요청 본문 타입").isEmpty();
        // 등록 목록에 쓰이지 않는 타입이 남아 있지 않다(목록과 실제 컨트롤러가 1:1)
        TreeSet<String> registered = new TreeSet<>();
        WebConfig.STRICT_BODY_TYPES.forEach(t -> registered.add(t.getName()));
        assertThat(types.keySet()).containsAll(registered);
        assertThat(types).containsKeys(RoleChangeRequest.class.getName(), NoticeRequest.class.getName());
    }

    // ------------------------------------------------------------------ D7: 역할 변경·공지 요청의 알 수 없는 필드 거부

    private static JacksonJsonHttpMessageConverter strictConverter() {
        JacksonJsonHttpMessageConverter c = new JacksonJsonHttpMessageConverter(
                JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build());
        WebConfig.registerStrictMappers(c);
        return c;
    }

    @SuppressWarnings("unchecked")
    private static Object read(Class<?> type, String json) throws Exception {
        MockHttpInputMessage m = new MockHttpInputMessage(json.getBytes(StandardCharsets.UTF_8));
        m.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        return ((HttpMessageConverter<Object>) (HttpMessageConverter<?>) strictConverter()).read((Class<Object>) (Class<?>) type, m);
    }

    @Test
    void roleChangeRequestRejectsUnknownFieldsButReadsTheNormalBody() throws Exception {
        assertThat(read(RoleChangeRequest.class, "{\"role\":\"ROLE_ADMIN\"}")).isEqualTo(new RoleChangeRequest("ROLE_ADMIN"));
        for (String extra : new String[] {"\"userId\":1", "\"tokenVersion\":0", "\"extra\":null"}) {
            HttpMessageNotReadableException e = catchThrowableOfType(HttpMessageNotReadableException.class,
                    () -> read(RoleChangeRequest.class, "{\"role\":\"ROLE_ADMIN\"," + extra + "}"));
            assertThat(e).as(extra).isNotNull();
            assertThat(e.getCause()).isInstanceOf(PropertyBindingException.class);
        }
    }

    @Test
    void noticeRequestRejectsUnknownFieldsButReadsTheNormalBody() throws Exception {
        String valid = "{\"title\":\"t\",\"body\":\"b\",\"pinned\":true,\"publishStartsAt\":null,\"publishEndsAt\":null}";
        assertThat(read(NoticeRequest.class, valid)).isEqualTo(new NoticeRequest("t", "b", true, null, null));
        for (String extra : new String[] {"\"status\":\"PUBLISHED\"", "\"version\":3", "\"html\":null"}) {
            HttpMessageNotReadableException e = catchThrowableOfType(HttpMessageNotReadableException.class,
                    () -> read(NoticeRequest.class, valid.replace("}", "," + extra + "}")));
            assertThat(e).as(extra).isNotNull();
            assertThat(e.getCause()).isInstanceOf(PropertyBindingException.class);
        }
    }
}
