package com.soloproject.backend.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.soloproject.backend.admin.dto.AdminUserView;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.ratelimit.FixedWindowRateLimiter;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;

/** 단위 테스트 (2026-12-26, SPEC §10.5): 회원 확인의 한도 순서, 없는 회원 계산, 관리자별 분리, 로그 내용. DB·Spring 컨텍스트 없음. */
@ExtendWith(OutputCaptureExtension.class)
class AdminUserLookupServiceUnitTest {

    private static final long ACTOR = 9003L;
    private static final long TARGET = 42L;
    private static final AdminUserView USER = new AdminUserView(TARGET, "lookup-target@example.com", "ROLE_USER", true);

    private final FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(
            Clock.fixed(Instant.parse("2026-12-26T03:00:00Z"), ZoneId.of("Asia/Seoul")));
    private final AdminQueryService queries = mock(AdminQueryService.class);
    private final AdminUserLookupService service = new AdminUserLookupService(queries, limiter);

    private ApiException failure(long actor, long target) {
        return catchThrowableOfType(ApiException.class, () -> service.lookup(actor, target));
    }

    @Test
    void returnsTheUserWithOnlyFourValuesAndLogsNumbersOnly(CapturedOutput output) {
        when(queries.user(TARGET)).thenReturn(Optional.of(USER));

        assertThat(service.lookup(ACTOR, TARGET)).isEqualTo(USER);

        assertThat(Arrays.stream(AdminUserView.class.getRecordComponents()).map(c -> c.getName()))
                .containsExactly("userId", "email", "role", "emailVerified");
        assertThat(output.getAll()).contains("actorUserId=9003", "targetUserId=42").doesNotContain("lookup-target", "ROLE_USER");
        verify(queries).user(TARGET);
        verifyNoMoreInteractions(queries);
    }

    @Test
    void missingUsersCountTowardTheLimitAndThe21stTryIs429WithoutALookup(CapturedOutput output) {
        when(queries.user(anyLong())).thenReturn(Optional.empty());
        for (long id = 1; id <= 20; id++) {
            ApiException e = failure(ACTOR, id);
            assertThat(e.errorCode()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
            assertThat(e.getMessage()).isEqualTo("회원을 찾을 수 없습니다. 회원 번호를 확인해 주세요.");
        }

        ApiException limited = failure(ACTOR, 21);

        assertThat(limited.errorCode()).isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
        assertThat(limited.retryAfterSeconds()).isEqualTo(900L);
        verify(queries, times(20)).user(anyLong());
        assertThat(RateLimiterTestAccess.currentCount(limiter, RateLimitPolicy.ADMIN_USER_LOOKUP_USER, "9003")).isEqualTo(20);
        assertThat(output.getAll()).contains("lookup limited actorUserId=9003 targetUserId=21");
    }

    @Test
    void eachAdminHasTheirOwnLimit() {
        when(queries.user(TARGET)).thenReturn(Optional.of(USER));
        for (int i = 0; i < 20; i++) {
            service.lookup(ACTOR, TARGET);
        }
        assertThat(failure(ACTOR, TARGET).errorCode()).isEqualTo(ErrorCode.TOO_MANY_REQUESTS);

        assertThat(service.lookup(ACTOR + 1, TARGET)).isEqualTo(USER);
    }
}
