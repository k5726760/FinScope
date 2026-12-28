package com.soloproject.backend.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.security.CodeSource;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.soloproject.backend.support.HttpApiTest;

/**
 * 운영 엔드포인트 접근 정책 완전성 (PX X6, SPEC §10.4, API §1.2, 2026-12-11 U2 확정). DB 태그 통합 테스트(실제 Spring 컨텍스트).
 * <p>
 * {@link RequestMappingHandlerMapping}이 실제로 등록한 운영 컨트롤러의 (HTTP 메서드, 경로 패턴) 조합을 모두 열거해 아래 분류표와
 * 1:1로 대조한다. 분류 없는 운영 엔드포인트가 새로 생기거나 분류표의 항목이 사라지면 실패한다.
 * <ul>
 *   <li>대상 판정(2026-12-11 보완, 이름 기준 제외 폐지): 핸들러 클래스가 실제로 로드된 위치로 나눈다. Gradle main 출력
 *       ({@code build/classes/java/main/})이면 운영 핸들러로 전부 대상이다(이름에 {@code Test}가 들어도 제외하지 않는다).
 *       test 출력({@code build/classes/java/test/})이면 테스트 전용 핸들러, jar에서 로드되고 패키지가 {@code org.springframework.}·
 *       {@code org.springdoc.}이면 프레임워크 핸들러(Spring Boot 오류 처리기·springdoc)로 제외하고 목록을 출력·단언한다.
 *       로드 위치를 알 수 없거나 위 셋 중 어디에도 맞지 않으면 조용히 제외하지 않고 실패한다.</li>
 *   <li>분류: PUBLIC(permitAll), JWT(JWT만, /me 예외 3개), JWT_SPECIAL(기존 특수: /api/v1/auth 아래이지만 JWT 필요한 인증 재요청),
 *       EMAIL_VERIFIED(JWT + 이메일 인증, 금융 API 17개), ADMIN(관리자, X7부터 4개),
 *       JWT_EMAIL_EXEMPT_MAINTENANCE_BLOCKED(PY Y1부터: JWT만·이메일 인증 예외이지만 점검 중 차단, Y1에서는 PATCH /me 1개).</li>
 *   <li>(2026-12-16 PY Y1, 의도된 계약 변경) 닉네임 수정 {@code PATCH /api/v1/me}가 생겨 운영 엔드포인트가 50개 → 51개가 되었다. 기존 JWT
 *       분류(이메일 인증 예외 + 점검 허용)의 "점검 중 허용" 단언을 약화하지 않으려고 새 분류로 나눴다. Y3 완료 목표(55개)는 Y2·Y3에서 더한다.</li>
 *   <li>(2026-12-16 PY Y2, 의도된 계약 변경) 프로필 사진 3개가 생겨 51개 → 54개다. 조회·삭제는 JWT_EMAIL_EXEMPT_MAINTENANCE_BLOCKED(1 → 3),
 *       등록 {@code PUT}은 이메일 인증이 필요한 비금융 API라 EMAIL_VERIFIED(17 → 18, 금융 API 17개 + 사진 등록 1개). 점검 중 인증 요청 차단은
 *       18 → 21, 점검 허용은 기존 JWT 3개 그대로다.</li>
 *   <li>(2026-12-16 PY Y3, 의도된 계약 변경) 회원 탈퇴 {@code POST /api/v1/me/withdrawal}이 생겨 54개 → 55개다. 이메일 인증 예외이지만 점검 중
 *       차단이라 JWT_EMAIL_EXEMPT_MAINTENANCE_BLOCKED(3 → 4). EMAIL_VERIFIED 18·점검 허용 JWT 3개 그대로, 점검 중 인증 요청 차단 21 → 22.</li>
 *   <li>(2026-12-18 P7-B, 의도된 계약 변경) 조회 API 3개({@code GET /api/v1/me/spending/summary}·{@code /spending/anomalies}·
 *       {@code /budget/daily})가 생겨 55개 → 58개다. 금융 데이터 조회라 EMAIL_VERIFIED(18 → 21), 점검 중 인증 요청 차단 22 → 25.
 *       다른 분류 개수는 그대로다.</li>
 *   <li>(2026-12-24, 의도된 계약 변경) 현재 비밀번호 확인 {@code POST /api/v1/me/password-verification}이 생겨 58개 → 59개다. 회원 탈퇴와 같은
 *       JWT_EMAIL_EXEMPT_MAINTENANCE_BLOCKED(4 → 5), 점검 중 인증 요청 차단 25 → 26. 다른 분류 개수는 그대로다.</li>
 *   <li>(2026-12-26, 의도된 계약 변경) 권한 부여 전 회원 확인 {@code GET /api/v1/admin/users/{userId}}가 생겨 59개 → 60개, ADMIN 18 → 19다. 나머지 분류는 그대로다.</li>
 *   <li>(2026-12-28 P7-11B, 의도된 계약 변경) 재설정 링크 확인 {@code POST /api/v1/auth/password-reset/verification}이 생겨 60개 → 61개, PUBLIC 11 → 12다.</li>
 *   <li>(2026-12-11 X7, 의도된 계약 변경) 관리자 API 4개가 생겨 운영 엔드포인트가 28개 → 32개, ADMIN이 0개 → 4개가 되었다.
 *       ADMIN 경로는 {@code /api/v1/admin/} 아래이고 이메일 인증 matcher에 걸리지 않으며(역할로만 보호), 토큰 없이 호출하면 401이다.</li>
 *   <li>확인: ① 열거 결과 = 분류표 ② 이메일 분류는 SecurityConfig의 실제 matcher로 판정(예외 3개·/me/** 기본 보호)
 *       ③ 토큰 없이 실제 HTTP로 호출해 PUBLIC은 401이 아니고 나머지는 401(부작용 없는 거부)</li>
 * </ul>
 */
class EndpointAccessPolicyIntegrationTest extends HttpApiTest {

    enum Access { PUBLIC, JWT, JWT_SPECIAL, EMAIL_VERIFIED, ADMIN, JWT_EMAIL_EXEMPT_MAINTENANCE_BLOCKED }

    /** "메서드 경로패턴" → 분류. 새 운영 엔드포인트는 여기에 명시적으로 분류해야 한다(미래의 비금융 /me API는 별도 결정, U2) */
    private static final Map<String, Access> POLICY = new TreeMap<>(Map.ofEntries(
            Map.entry("POST /api/v1/auth/signup", Access.PUBLIC),
            Map.entry("POST /api/v1/auth/login", Access.PUBLIC),
            Map.entry("POST /api/v1/auth/password-reset/request", Access.PUBLIC),
            Map.entry("POST /api/v1/auth/password-reset/confirm", Access.PUBLIC),
            Map.entry("POST /api/v1/auth/password-reset/verification", Access.PUBLIC),   // 2026-12-28
            Map.entry("POST /api/v1/auth/email-verification/confirm", Access.PUBLIC),
            Map.entry("GET /api/health", Access.PUBLIC),
            Map.entry("GET /api/v1/categories", Access.PUBLIC),
            Map.entry("GET /api/v1/me", Access.JWT),
            Map.entry("POST /api/v1/me/logout-all", Access.JWT),
            Map.entry("PUT /api/v1/me/password", Access.JWT),
            Map.entry("POST /api/v1/auth/email-verification/request", Access.JWT_SPECIAL),
            // 2026-12-16 PY Y1: 닉네임 수정 (이메일 인증 예외, 점검 중 차단)
            Map.entry("PATCH /api/v1/me", Access.JWT_EMAIL_EXEMPT_MAINTENANCE_BLOCKED),
            // 2026-12-16 PY Y2: 프로필 사진 조회·삭제(이메일 인증 예외, 점검 중 차단), 등록(이메일 인증 필요, 점검 중 차단)
            Map.entry("GET /api/v1/me/profile-image", Access.JWT_EMAIL_EXEMPT_MAINTENANCE_BLOCKED),
            Map.entry("DELETE /api/v1/me/profile-image", Access.JWT_EMAIL_EXEMPT_MAINTENANCE_BLOCKED),
            Map.entry("PUT /api/v1/me/profile-image", Access.EMAIL_VERIFIED),
            Map.entry("POST /api/v1/me/withdrawal", Access.JWT_EMAIL_EXEMPT_MAINTENANCE_BLOCKED),   // PY Y3
            Map.entry("POST /api/v1/me/password-verification", Access.JWT_EMAIL_EXEMPT_MAINTENANCE_BLOCKED),   // 2026-12-24
            Map.entry("GET /api/v1/me/financial-profile", Access.EMAIL_VERIFIED),
            Map.entry("PUT /api/v1/me/financial-profile", Access.EMAIL_VERIFIED),
            Map.entry("POST /api/v1/me/transactions", Access.EMAIL_VERIFIED),
            Map.entry("GET /api/v1/me/transactions", Access.EMAIL_VERIFIED),
            Map.entry("GET /api/v1/me/transactions/{transactionId}", Access.EMAIL_VERIFIED),
            Map.entry("PATCH /api/v1/me/transactions/{transactionId}", Access.EMAIL_VERIFIED),
            Map.entry("DELETE /api/v1/me/transactions/{transactionId}", Access.EMAIL_VERIFIED),
            Map.entry("PATCH /api/v1/me/transactions/{transactionId}/expense-type", Access.EMAIL_VERIFIED),
            Map.entry("POST /api/v1/me/imports", Access.EMAIL_VERIFIED),
            Map.entry("GET /api/v1/me/imports", Access.EMAIL_VERIFIED),
            Map.entry("GET /api/v1/me/imports/{importId}", Access.EMAIL_VERIFIED),
            Map.entry("GET /api/v1/me/forecast", Access.EMAIL_VERIFIED),
            Map.entry("GET /api/v1/me/runway", Access.EMAIL_VERIFIED),
            Map.entry("POST /api/v1/me/runway/simulations", Access.EMAIL_VERIFIED),
            Map.entry("POST /api/v1/me/income-simulations", Access.EMAIL_VERIFIED),
            Map.entry("GET /api/v1/me/alerts", Access.EMAIL_VERIFIED),
            Map.entry("PATCH /api/v1/me/alerts/{alertId}/read", Access.EMAIL_VERIFIED),
            // 2026-12-18 P7-B: 소비 요약·이상 지출 목록·일일 예산 (API §5.6~§5.8)
            Map.entry("GET /api/v1/me/spending/summary", Access.EMAIL_VERIFIED),
            Map.entry("GET /api/v1/me/spending/anomalies", Access.EMAIL_VERIFIED),
            Map.entry("GET /api/v1/me/budget/daily", Access.EMAIL_VERIFIED),
            // 2026-12-11 PX X7: 관리자 API (ROLE_ADMIN, API §9.3)
            Map.entry("PUT /api/v1/admin/users/{userId}/role", Access.ADMIN),
            Map.entry("GET /api/v1/admin/users/{userId}", Access.ADMIN),   // 2026-12-26
            Map.entry("GET /api/v1/admin/admins", Access.ADMIN),
            Map.entry("GET /api/v1/admin/audit-logs", Access.ADMIN),
            Map.entry("GET /api/v1/admin/ops/summary", Access.ADMIN),
            // 2026-12-11 PX X8: 공개 공지 조회 2개(인증 없음)와 관리자 공지 7개 (API §9.4)
            Map.entry("GET /api/v1/notices", Access.PUBLIC),
            Map.entry("GET /api/v1/notices/{id}", Access.PUBLIC),
            Map.entry("GET /api/v1/admin/notices", Access.ADMIN),
            Map.entry("POST /api/v1/admin/notices", Access.ADMIN),
            Map.entry("GET /api/v1/admin/notices/{id}", Access.ADMIN),
            Map.entry("PUT /api/v1/admin/notices/{id}", Access.ADMIN),
            Map.entry("DELETE /api/v1/admin/notices/{id}", Access.ADMIN),
            Map.entry("POST /api/v1/admin/notices/{id}/publish", Access.ADMIN),
            Map.entry("POST /api/v1/admin/notices/{id}/unpublish", Access.ADMIN),
            // PX X9: 공개 점검 안내·서비스 상태 2개, 관리자 점검 안내 5개·점검 모드 2개
            Map.entry("GET /api/v1/maintenance", Access.PUBLIC),
            Map.entry("GET /api/v1/service-status", Access.PUBLIC),
            Map.entry("GET /api/v1/admin/maintenance-windows", Access.ADMIN),
            Map.entry("POST /api/v1/admin/maintenance-windows", Access.ADMIN),
            Map.entry("GET /api/v1/admin/maintenance-windows/{id}", Access.ADMIN),
            Map.entry("PUT /api/v1/admin/maintenance-windows/{id}", Access.ADMIN),
            Map.entry("POST /api/v1/admin/maintenance-windows/{id}/cancel", Access.ADMIN),
            Map.entry("GET /api/v1/admin/service-mode", Access.ADMIN),
            Map.entry("PUT /api/v1/admin/service-mode", Access.ADMIN)));

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    enum Origin { PRODUCTION, TEST_SOURCE, FRAMEWORK }

    /**
     * 핸들러 클래스의 실제 로드 위치로 출처를 판정한다. 판정할 수 없으면 예외(조용한 제외 없음).
     * {@link HandlerMethod#getBeanType()}은 프록시가 아닌 사용자 클래스를 돌려준다.
     */
    static Origin origin(Class<?> type) {
        CodeSource source = type.getProtectionDomain() == null ? null : type.getProtectionDomain().getCodeSource();
        if (source == null || source.getLocation() == null) {
            throw new AssertionError("핸들러 로드 위치를 판정할 수 없다: " + type.getName());
        }
        String location = source.getLocation().toString().replace('\\', '/');
        String name = type.getName();
        if (location.endsWith("/build/classes/java/main/")) {
            return Origin.PRODUCTION;
        }
        if (location.endsWith("/build/classes/java/test/")) {
            return Origin.TEST_SOURCE;
        }
        if (location.endsWith(".jar") && (name.startsWith("org.springframework.") || name.startsWith("org.springdoc."))) {
            return Origin.FRAMEWORK;
        }
        throw new AssertionError("운영·테스트·프레임워크 어디에도 속하지 않는 핸들러: " + name + " (" + location + ")");
    }

    /** 제외된(운영이 아닌) 핸들러 클래스 → 출처. 실행 기록에 남기고 단언한다 */
    private TreeMap<String, Origin> excludedHandlers() {
        TreeMap<String, Origin> excluded = new TreeMap<>();
        for (HandlerMethod handler : handlerMapping.getHandlerMethods().values()) {
            Origin o = origin(handler.getBeanType());
            if (o != Origin.PRODUCTION) {
                excluded.put(handler.getBeanType().getName(), o);
            }
        }
        return excluded;
    }

    /** 실제 등록된 운영 엔드포인트 "메서드 경로패턴" 전체 */
    private TreeSet<String> registeredEndpoints() {
        TreeSet<String> endpoints = new TreeSet<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> e : handlerMapping.getHandlerMethods().entrySet()) {
            if (origin(e.getValue().getBeanType()) != Origin.PRODUCTION) {
                continue;
            }
            RequestMappingInfo info = e.getKey();
            assertThat(info.getMethodsCondition().getMethods()).as("HTTP 메서드가 없는 운영 매핑: " + info).isNotEmpty();
            for (String pattern : info.getPatternValues()) {
                for (RequestMethod method : info.getMethodsCondition().getMethods()) {
                    endpoints.add(method.name() + " " + pattern);
                }
            }
        }
        return endpoints;
    }

    private static String concrete(String pattern) {
        return pattern.replaceAll("\\{[^}]+}", "1");
    }

    @Test
    void everyRegisteredProductionEndpointHasExactlyOneAccessClassification() {
        TreeSet<String> registered = registeredEndpoints();

        assertThat(registered).as("분류표에 없는 운영 엔드포인트가 있거나 분류표 항목이 사라졌다").isEqualTo(new TreeSet<>(POLICY.keySet()));
        assertThat(POLICY.values().stream().filter(a -> a == Access.EMAIL_VERIFIED).count()).isEqualTo(21);   // PY Y2: 17 → 18 (사진 등록), P7-B: 18 → 21
        assertThat(POLICY.values().stream().filter(a -> a == Access.JWT).count()).isEqualTo(3);
        assertThat(POLICY.values().stream().filter(a -> a == Access.ADMIN).count()).isEqualTo(19);  // X7: 0 → 4, X8: 4 → 11, X9: 11 → 18, 2026-12-26: 18 → 19 (의도된 변경)
        assertThat(POLICY.values().stream().filter(a -> a == Access.PUBLIC).count()).isEqualTo(12); // X8: 7 → 9 (공개 공지 GET 2개), X9: 9 → 11 (점검 안내·서비스 상태 GET), 2026-12-28: 11 → 12
        assertThat(POLICY.values().stream().filter(a -> a == Access.JWT_EMAIL_EXEMPT_MAINTENANCE_BLOCKED).count()).isEqualTo(5);  // PY Y1: 0 → 1, PY Y2: 1 → 3, PY Y3: 3 → 4, 2026-12-24: 4 → 5
        assertThat(POLICY.values().stream().filter(a -> a == Access.JWT_SPECIAL).count()).isEqualTo(1);
        assertThat(POLICY).hasSize(61);                                                               // X7: 28 → 32, X8: 32 → 41, X9: 41 → 50, PY Y1: 50 → 51, PY Y2: 51 → 54, PY Y3: 54 → 55, P7-B: 55 → 58, 2026-12-24: 58 → 59, 2026-12-26: 59 → 60, 2026-12-28: 60 → 61
        POLICY.forEach((endpoint, access) -> assertThat(endpoint.split(" ", 2)[1].startsWith("/api/v1/admin/"))
                .as(endpoint).isEqualTo(access == Access.ADMIN));

        // 제외 목록: 운영 패키지의 클래스는 test 출력에서 로드된 테스트 전용 핸들러일 때만 제외될 수 있다
        TreeMap<String, Origin> excluded = excludedHandlers();
        System.out.println("[x6-endpoint-policy] registered production endpoints=" + registered.size() + " excluded handlers=" + excluded);
        excluded.forEach((name, o) -> {
            if (name.startsWith("com.soloproject.")) {
                assertThat(o).as("운영 패키지인데 제외된 핸들러: " + name).isEqualTo(Origin.TEST_SOURCE);
            } else {
                assertThat(o).as(name).isEqualTo(Origin.FRAMEWORK);
            }
        });
    }

    @Test
    void emailVerificationClassificationMatchesTheRealSecurityMatchers() {
        POLICY.forEach((endpoint, access) -> {
            String[] mp = endpoint.split(" ", 2);
            MockHttpServletRequest request = new MockHttpServletRequest(mp[0], concrete(mp[1]));
            boolean exempt = SecurityConfig.EMAIL_VERIFICATION_EXEMPT.matches(request);
            boolean required = SecurityConfig.EMAIL_VERIFICATION_REQUIRED.matches(request);
            switch (access) {
                case EMAIL_VERIFIED -> assertThat(required && !exempt).as(endpoint).isTrue();
                case JWT, JWT_EMAIL_EXEMPT_MAINTENANCE_BLOCKED -> assertThat(exempt).as(endpoint).isTrue();
                case PUBLIC, JWT_SPECIAL, ADMIN -> assertThat(required || exempt).as(endpoint).isFalse();
            }
        });
    }

    @Test
    void anonymousCallsAreRejectedWith401ExceptOnPublicEndpoints() {
        POLICY.forEach((endpoint, access) -> {
            String[] mp = endpoint.split(" ", 2);
            String path = concrete(mp[1]);
            if (access == Access.PUBLIC) {
                return;   // 공개 API는 본문 검증·처리가 실행되므로 여기서는 부르지 않는다(각 API 통합 테스트가 담당)
            }
            Res r = switch (mp[0]) {
                case "GET" -> get(path);
                case "POST" -> postJson(path, "{}");
                case "PUT" -> putJson(path, "{}");
                case "PATCH" -> patchJson(path, "{}");
                case "DELETE" -> delete(path);
                default -> throw new IllegalStateException(endpoint);
            };
            assertThat(r.status()).as(endpoint).isEqualTo(401);
            assertThat(r.json().get("code").asString()).as(endpoint).isEqualTo("UNAUTHORIZED");
        });
        assertThat(get("/api/health").status()).isEqualTo(200);
        assertThat(get("/api/v1/categories").status()).isEqualTo(200);
        assertThat(get("/api/v1/notices").status()).isEqualTo(200);   // X8 공개 공지 목록
        assertThat(get("/api/v1/maintenance").status()).isEqualTo(200);      // X9 공개 점검 안내
        assertThat(get("/api/v1/service-status").status()).isEqualTo(200);   // X9 공개 서비스 상태
    }

    /**
     * PX X9: 점검 차단 분류가 실제 SecurityConfig 매처와 같다(SPEC §10.7 접근표). 금융 API 17개(EMAIL_VERIFIED)만 인증 요청 차단 대상,
     * 공개 API 중 회원가입 POST 하나만 익명 차단 대상이고 나머지(JWT 예외 3개·JWT_SPECIAL·관리자·다른 공개 API)는 차단하지 않는다.
     */
    @Test
    void maintenanceBlockingClassificationMatchesTheRealSecurityMatchers() {
        POLICY.forEach((endpoint, access) -> {
            String[] mp = endpoint.split(" ", 2);
            MockHttpServletRequest request = new MockHttpServletRequest(mp[0], concrete(mp[1]));
            boolean anonymousBlocked = SecurityConfig.MAINTENANCE_ANONYMOUS_BLOCKED.matches(request);
            boolean authenticatedBlocked = SecurityConfig.MAINTENANCE_AUTHENTICATED_BLOCKED.matches(request);
            assertThat(authenticatedBlocked).as(endpoint)
                    .isEqualTo(access == Access.EMAIL_VERIFIED || access == Access.JWT_EMAIL_EXEMPT_MAINTENANCE_BLOCKED);   // PY Y1
            assertThat(anonymousBlocked).as(endpoint).isEqualTo("POST /api/v1/auth/signup".equals(endpoint));
        });
        // PY Y1: 점검 시 인증 요청 차단 대상 수 = 금융 17 + 닉네임 수정 1 = 18, 점검 허용은 기존 JWT 3개 그대로
        // PY Y2: + 프로필 사진 조회·등록·삭제 3 = 21
        // PY Y3: + 회원 탈퇴 1 = 22
        // P7-B: + 소비 요약·이상 지출 목록·일일 예산 3 = 25
        // 2026-12-24: + 현재 비밀번호 확인 1 = 26
        assertThat(POLICY.entrySet().stream().filter(e -> {
            String[] mp = e.getKey().split(" ", 2);
            return SecurityConfig.MAINTENANCE_AUTHENTICATED_BLOCKED.matches(new MockHttpServletRequest(mp[0], concrete(mp[1])));
        }).count()).isEqualTo(26);
        assertThat(POLICY.entrySet().stream().filter(e -> {
            String[] mp = e.getKey().split(" ", 2);
            return SecurityConfig.MAINTENANCE_ALLOWED.matches(new MockHttpServletRequest(mp[0], concrete(mp[1])));
        }).map(Map.Entry::getValue)).containsExactly(Access.JWT, Access.JWT, Access.JWT);
        // 앞으로 생길 /me 하위 업무 API도 자동으로 차단 대상이다(점검 허용 3개는 정확한 메서드·경로만)
        assertThat(SecurityConfig.MAINTENANCE_AUTHENTICATED_BLOCKED.matches(new MockHttpServletRequest("GET", "/api/v1/me/future-api"))).isTrue();
        assertThat(SecurityConfig.MAINTENANCE_AUTHENTICATED_BLOCKED.matches(new MockHttpServletRequest("POST", "/api/v1/me"))).isTrue();
        assertThat(SecurityConfig.MAINTENANCE_AUTHENTICATED_BLOCKED.matches(new MockHttpServletRequest("GET", "/api/v1/me/password"))).isTrue();
    }
}
