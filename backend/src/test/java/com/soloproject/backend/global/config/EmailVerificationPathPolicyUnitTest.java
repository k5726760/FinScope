package com.soloproject.backend.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * PX X6 경로 분류 단위 테스트 (DB·Spring 컨텍스트 없음, SPEC §10.4, 2026-12-11 U2 확정).
 * 이메일 인증 예외는 정확한 메서드·경로 조합뿐이고, 그 밖의 {@code /api/v1/me/**}는 모두 이메일 인증 기본 보호 대상이다.
 * <p>
 * PY Y1 (2026-12-16, 의도된 계약 변경): 닉네임 수정 {@code PATCH /api/v1/me}가 이메일 인증 예외에 더해져 3 → 4개다. 점검 허용 목록
 * ({@link SecurityConfig#MAINTENANCE_ALLOWED})은 이메일 인증 예외와 독립이며 기존 3개 그대로다.
 * <p>
 * PY Y2 (2026-12-16, 의도된 계약 변경): 프로필 사진 조회 {@code GET}·삭제 {@code DELETE /api/v1/me/profile-image}가 더해져 4 → 6개다
 * (메서드 이름 {@code exactlyFour…} → {@code exactlySix…}). 사진 등록 {@code PUT}은 이메일 인증이 필요하고, 세 사진 API 모두 점검 중 차단이다.
 * <p>
 * PY Y3 (2026-12-16, 의도된 계약 변경): 회원 탈퇴 {@code POST /api/v1/me/withdrawal}이 더해져 6 → 7개다(메서드 이름 {@code exactlySix…} →
 * {@code exactlySeven…}). Y1에서 "아직 예외 아님"을 확인하던 {@code laterPyEndpointsAreNotExemptYet}은 대상이 예외가 되어
 * {@code withdrawalPostIsExemptButBlockedDuringMaintenanceAndOnlyExactly}로 바꿨다(다른 메서드·비슷한 경로가 예외가 아니고 점검 중 차단됨을 더 확인).
 * <p>
 * 2026-12-24 (의도된 계약 변경): 현재 비밀번호 확인 {@code POST /api/v1/me/password-verification}이 더해져 7 → 8개다(메서드 이름 {@code exactlySeven…} →
 * {@code exactlyEight…}). 회원 탈퇴처럼 점검 중 차단이다.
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
    void exactlyEightMethodAndPathPairsAreExempt() {   // X6 3개 + PY Y1 PATCH /me + PY Y2 GET·DELETE /me/profile-image + PY Y3 POST /me/withdrawal + POST /me/password-verification
        assertThat(exempt("GET", "/api/v1/me")).isTrue();
        assertThat(exempt("POST", "/api/v1/me/logout-all")).isTrue();
        assertThat(exempt("PUT", "/api/v1/me/password")).isTrue();
        assertThat(exempt("PATCH", "/api/v1/me")).isTrue();
        assertThat(exempt("GET", "/api/v1/me/profile-image")).isTrue();
        assertThat(exempt("DELETE", "/api/v1/me/profile-image")).isTrue();
        assertThat(exempt("POST", "/api/v1/me/withdrawal")).isTrue();
        assertThat(exempt("POST", "/api/v1/me/password-verification")).isTrue();
        assertThat(needsEmailVerification("GET", "/api/v1/me")).isFalse();
        assertThat(needsEmailVerification("POST", "/api/v1/me/logout-all")).isFalse();
        assertThat(needsEmailVerification("PUT", "/api/v1/me/password")).isFalse();
        assertThat(needsEmailVerification("PATCH", "/api/v1/me")).isFalse();
        assertThat(needsEmailVerification("GET", "/api/v1/me/profile-image")).isFalse();
        assertThat(needsEmailVerification("DELETE", "/api/v1/me/profile-image")).isFalse();
        assertThat(needsEmailVerification("POST", "/api/v1/me/withdrawal")).isFalse();
        assertThat(needsEmailVerification("POST", "/api/v1/me/password-verification")).isFalse();
    }

    /** PY Y2: 사진 등록 PUT은 이메일 인증 예외가 아니다(이메일 인증 필요). 사진 세 API 모두 점검 중 차단이다 */
    @Test
    void profileImagePutNeedsEmailVerificationAndAllThreeAreBlockedDuringMaintenance() {
        assertThat(exempt("PUT", "/api/v1/me/profile-image")).isFalse();
        assertThat(needsEmailVerification("PUT", "/api/v1/me/profile-image")).isTrue();
        for (String m : new String[] {"GET", "PUT", "DELETE"}) {
            assertThat(SecurityConfig.MAINTENANCE_ALLOWED.matches(request(m, "/api/v1/me/profile-image"))).as(m).isFalse();
            assertThat(SecurityConfig.MAINTENANCE_AUTHENTICATED_BLOCKED.matches(request(m, "/api/v1/me/profile-image"))).as(m).isTrue();
        }
        for (String[] c : new String[][] {{"POST", "/api/v1/me/profile-image"}, {"PATCH", "/api/v1/me/profile-image"},
                {"GET", "/api/v1/me/profile-image/x"}, {"GET", "/api/v1/me/profile-images"}, {"DELETE", "/api/v1/me/profile-image/"}}) {
            assertThat(exempt(c[0], c[1])).as(c[0] + " " + c[1]).isFalse();
        }
    }

    /** PY Y1: 점검 허용은 이메일 인증 예외와 독립된 3개다. 닉네임 수정은 이메일 인증 예외지만 점검 중에는 차단된다 */
    @Test
    void maintenanceAllowedListIsIndependentAndStaysThree() {
        for (String[] c : new String[][] {{"GET", "/api/v1/me"}, {"POST", "/api/v1/me/logout-all"}, {"PUT", "/api/v1/me/password"}}) {
            assertThat(SecurityConfig.MAINTENANCE_ALLOWED.matches(request(c[0], c[1]))).as(c[0] + " " + c[1]).isTrue();
            assertThat(SecurityConfig.MAINTENANCE_AUTHENTICATED_BLOCKED.matches(request(c[0], c[1]))).as(c[0] + " " + c[1]).isFalse();
        }
        assertThat(SecurityConfig.MAINTENANCE_ALLOWED.matches(request("PATCH", "/api/v1/me"))).isFalse();
        assertThat(SecurityConfig.MAINTENANCE_AUTHENTICATED_BLOCKED.matches(request("PATCH", "/api/v1/me"))).isTrue();
        for (String[] c : new String[][] {{"POST", "/api/v1/me"}, {"PUT", "/api/v1/me"}, {"DELETE", "/api/v1/me"},
                {"GET", "/api/v1/me/password"}, {"GET", "/api/v1/me/profile-image"}, {"POST", "/api/v1/me/withdrawal"}}) {
            assertThat(SecurityConfig.MAINTENANCE_ALLOWED.matches(request(c[0], c[1]))).as(c[0] + " " + c[1]).isFalse();
            assertThat(SecurityConfig.MAINTENANCE_AUTHENTICATED_BLOCKED.matches(request(c[0], c[1]))).as(c[0] + " " + c[1]).isTrue();
        }
    }

    /** PY Y3: 회원 탈퇴는 POST만 이메일 인증 예외이고 점검 중 차단이다. 다른 메서드·비슷한 경로는 예외가 아니다 */
    @Test
    void withdrawalPostIsExemptButBlockedDuringMaintenanceAndOnlyExactly() {
        assertThat(SecurityConfig.MAINTENANCE_ALLOWED.matches(request("POST", "/api/v1/me/withdrawal"))).isFalse();
        assertThat(SecurityConfig.MAINTENANCE_AUTHENTICATED_BLOCKED.matches(request("POST", "/api/v1/me/withdrawal"))).isTrue();
        for (String[] c : new String[][] {{"GET", "/api/v1/me/withdrawal"}, {"PUT", "/api/v1/me/withdrawal"},
                {"DELETE", "/api/v1/me/withdrawal"}, {"POST", "/api/v1/me/withdrawal/x"}, {"POST", "/api/v1/me/withdrawals"},
                {"POST", "/api/v1/me/withdrawal/"}}) {
            assertThat(exempt(c[0], c[1])).as(c[0] + " " + c[1]).isFalse();
            assertThat(needsEmailVerification(c[0], c[1])).as(c[0] + " " + c[1]).isTrue();
        }
    }

    /** 2026-12-24: 현재 비밀번호 확인도 POST 정확한 경로만 이메일 인증 예외이고 점검 중 차단이다 */
    @Test
    void passwordVerificationPostIsExemptButBlockedDuringMaintenanceAndOnlyExactly() {
        assertThat(SecurityConfig.MAINTENANCE_ALLOWED.matches(request("POST", "/api/v1/me/password-verification"))).isFalse();
        assertThat(SecurityConfig.MAINTENANCE_AUTHENTICATED_BLOCKED.matches(request("POST", "/api/v1/me/password-verification"))).isTrue();
        for (String[] c : new String[][] {{"GET", "/api/v1/me/password-verification"}, {"PUT", "/api/v1/me/password-verification"},
                {"DELETE", "/api/v1/me/password-verification"}, {"POST", "/api/v1/me/password-verification/x"},
                {"POST", "/api/v1/me/password-verifications"}, {"POST", "/api/v1/me/password-verification/"}}) {
            assertThat(exempt(c[0], c[1])).as(c[0] + " " + c[1]).isFalse();
            assertThat(needsEmailVerification(c[0], c[1])).as(c[0] + " " + c[1]).isTrue();
        }
    }

    @Test
    void otherMethodsOnTheExemptPathsAreNotExempt() {
        for (String[] c : new String[][] {
                {"POST", "/api/v1/me"}, {"PUT", "/api/v1/me"}, {"DELETE", "/api/v1/me"},   // PY Y1: PATCH /me는 예외가 되어 뺐다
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
