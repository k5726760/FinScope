package com.soloproject.backend.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * PX X6 경로 분류 단위 테스트 (DB·Spring 컨텍스트 없음, SPEC §10.4, 2026-12-11 U2 확정).
 * 이메일 인증 예외는 정확한 메서드·경로 3개뿐이고, 그 밖의 {@code /api/v1/me/**}는 모두 이메일 인증 기본 보호 대상이다.
 */
class EmailVerificationPathPolicyUnitTest {

    private static MockHttpServletRequest request(String method, String path) {
        return new MockHttpServletRequest(method, path);
    }

    private static boolean exempt(String method, String path) {
        return SecurityConfig.EMAIL_VERIFICATION_EXEMPT.matches(request(method, path));
    }

    private static boolean required(String method, String path) {
        return SecurityConfig.EMAIL_VERIFICATION_REQUIRED.matches(request(method, path));
    }

    /** 실제 규칙 순서대로: 예외가 먼저 맞으면 JWT만, 아니면 /me 기본 보호 */
    private static boolean needsEmailVerification(String method, String path) {
        return !exempt(method, path) && required(method, path);
    }

    @Test
    void exactlyThreeMethodAndPathPairsAreExempt() {
        assertThat(exempt("GET", "/api/v1/me")).isTrue();
        assertThat(exempt("POST", "/api/v1/me/logout-all")).isTrue();
        assertThat(exempt("PUT", "/api/v1/me/password")).isTrue();
        assertThat(needsEmailVerification("GET", "/api/v1/me")).isFalse();
        assertThat(needsEmailVerification("POST", "/api/v1/me/logout-all")).isFalse();
        assertThat(needsEmailVerification("PUT", "/api/v1/me/password")).isFalse();
    }

    @Test
    void otherMethodsOnTheExemptPathsAreNotExempt() {
        for (String[] c : new String[][] {
                {"POST", "/api/v1/me"}, {"PUT", "/api/v1/me"}, {"DELETE", "/api/v1/me"}, {"PATCH", "/api/v1/me"},
                {"GET", "/api/v1/me/logout-all"}, {"PUT", "/api/v1/me/logout-all"},
                {"GET", "/api/v1/me/password"}, {"POST", "/api/v1/me/password"}, {"PATCH", "/api/v1/me/password"}}) {
            assertThat(exempt(c[0], c[1])).as(c[0] + " " + c[1]).isFalse();
            assertThat(needsEmailVerification(c[0], c[1])).as(c[0] + " " + c[1]).isTrue();
        }
    }

    @Test
    void similarPrefixesAndDeeperPathsAreNotExempt() {
        for (String[] c : new String[][] {
                {"GET", "/api/v1/me/"}, {"GET", "/api/v1/me/x"},
                {"POST", "/api/v1/me/logout-all/x"}, {"POST", "/api/v1/me/logout-allx"},
                {"PUT", "/api/v1/me/password/x"}, {"PUT", "/api/v1/me/passwords"},
                {"GET", "/api/v1/me/financial-profile"}}) {
            assertThat(exempt(c[0], c[1])).as(c[0] + " " + c[1]).isFalse();
            assertThat(needsEmailVerification(c[0], c[1])).as(c[0] + " " + c[1]).isTrue();
        }
    }

    @Test
    void allSeventeenFinancialMethodAndPathPairsNeedEmailVerification() {
        for (String[] c : new String[][] {
                {"GET", "/api/v1/me/financial-profile"}, {"PUT", "/api/v1/me/financial-profile"},
                {"POST", "/api/v1/me/transactions"}, {"GET", "/api/v1/me/transactions"},
                {"GET", "/api/v1/me/transactions/1"}, {"PATCH", "/api/v1/me/transactions/1"},
                {"DELETE", "/api/v1/me/transactions/1"}, {"PATCH", "/api/v1/me/transactions/1/expense-type"},
                {"POST", "/api/v1/me/imports"}, {"GET", "/api/v1/me/imports"}, {"GET", "/api/v1/me/imports/1"},
                {"GET", "/api/v1/me/forecast"},
                {"GET", "/api/v1/me/runway"}, {"POST", "/api/v1/me/runway/simulations"},
                {"POST", "/api/v1/me/income-simulations"},
                {"GET", "/api/v1/me/alerts"}, {"PATCH", "/api/v1/me/alerts/1/read"}}) {
            assertThat(needsEmailVerification(c[0], c[1])).as(c[0] + " " + c[1]).isTrue();
        }
    }

    @Test
    void publicAuthAndOtherAreasAreOutsideTheEmailVerificationRule() {
        for (String[] c : new String[][] {
                {"POST", "/api/v1/auth/signup"}, {"POST", "/api/v1/auth/login"},
                {"POST", "/api/v1/auth/password-reset/request"}, {"POST", "/api/v1/auth/password-reset/confirm"},
                {"POST", "/api/v1/auth/email-verification/request"}, {"POST", "/api/v1/auth/email-verification/confirm"},
                {"GET", "/api/v1/categories"}, {"GET", "/api/health"}, {"GET", "/api/v1/admin/users"},
                {"GET", "/api/v1/meX"}, {"GET", "/api/v1/mee/transactions"}}) {
            assertThat(exempt(c[0], c[1])).as(c[0] + " " + c[1]).isFalse();
            assertThat(required(c[0], c[1])).as(c[0] + " " + c[1]).isFalse();
        }
        assertThat(SecurityConfig.ME_PATHS).isEqualTo("/api/v1/me/**");
    }
}
