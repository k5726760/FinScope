package com.soloproject.backend.global.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.support.MutableClock;

/**
 * PX X2 고정 창 요청 제한 (SPEC §10.3 Q2·U1, AGENTS §9.5 요청 제한). 순수 단위 테스트: 시각은 {@link MutableClock}으로 고정·이동한다.
 * 창 경계는 epoch 기준이라 시작 시각을 창 시작에 맞춘다(2026-12-10T00:00:00Z는 1분·15분·1시간 창의 시작).
 */
class FixedWindowRateLimiterUnitTest {

    private static final Instant WINDOW_START = Instant.parse("2026-12-10T00:00:00Z");

    private final MutableClock clock = new MutableClock(WINDOW_START, ZoneOffset.UTC);
    private final FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(clock);

    @Test
    void policiesHaveExactlyTheConfirmedNumbers() {
        assertThat(RateLimitPolicy.LOGIN_TOTAL).extracting(RateLimitPolicy::limit, RateLimitPolicy::window)
                .containsExactly(120, Duration.ofMinutes(1));
        assertThat(RateLimitPolicy.PASSWORD_RESET_REQUEST_TOTAL).extracting(RateLimitPolicy::limit, RateLimitPolicy::window)
                .containsExactly(120, Duration.ofHours(1));
        assertThat(RateLimitPolicy.PASSWORD_RESET_CONFIRM_TOTAL).extracting(RateLimitPolicy::limit, RateLimitPolicy::window)
                .containsExactly(120, Duration.ofMinutes(1));
        assertThat(RateLimitPolicy.EMAIL_VERIFICATION_CONFIRM_TOTAL)
                .extracting(RateLimitPolicy::limit, RateLimitPolicy::window).containsExactly(120, Duration.ofMinutes(1));
        assertThat(RateLimitPolicy.EMAIL_VERIFICATION_REQUEST_TOTAL)
                .extracting(RateLimitPolicy::limit, RateLimitPolicy::window).containsExactly(60, Duration.ofMinutes(1));
        assertThat(RateLimitPolicy.PASSWORD_CHANGE_TOTAL).extracting(RateLimitPolicy::limit, RateLimitPolicy::window)
                .containsExactly(60, Duration.ofMinutes(1));
        assertThat(RateLimitPolicy.LOGIN_IP).extracting(RateLimitPolicy::limit, RateLimitPolicy::window)
                .containsExactly(10, Duration.ofMinutes(1));
        assertThat(RateLimitPolicy.LOGIN_FAILURE_EMAIL).extracting(RateLimitPolicy::limit, RateLimitPolicy::window)
                .containsExactly(5, Duration.ofMinutes(15));
        assertThat(RateLimitPolicy.PASSWORD_RESET_REQUEST_IP).extracting(RateLimitPolicy::limit, RateLimitPolicy::window)
                .containsExactly(5, Duration.ofHours(1));
        assertThat(RateLimitPolicy.TOKEN_CONFIRM_IP).extracting(RateLimitPolicy::limit, RateLimitPolicy::window)
                .containsExactly(10, Duration.ofMinutes(15));
        assertThat(RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER)
                .extracting(RateLimitPolicy::limit, RateLimitPolicy::window).containsExactly(5, Duration.ofMinutes(15));
        // PY Y2: 프로필 사진 업로드 사용자 1시간 10회
        assertThat(RateLimitPolicy.PROFILE_IMAGE_UPLOAD_USER).extracting(RateLimitPolicy::kind, RateLimitPolicy::limit,
                RateLimitPolicy::window).containsExactly(RateLimitPolicy.Kind.KEYED, 10, Duration.ofHours(1));
        // 2026-12-24: 현재 비밀번호 확인 사용자 15분 10회
        assertThat(RateLimitPolicy.PASSWORD_VERIFICATION_USER).extracting(RateLimitPolicy::kind, RateLimitPolicy::limit,
                RateLimitPolicy::window).containsExactly(RateLimitPolicy.Kind.KEYED, 10, Duration.ofMinutes(15));
        // 2026-12-26: 관리자의 회원 확인 관리자별 15분 20회
        assertThat(RateLimitPolicy.ADMIN_USER_LOOKUP_USER).extracting(RateLimitPolicy::kind, RateLimitPolicy::limit,
                RateLimitPolicy::window).containsExactly(RateLimitPolicy.Kind.KEYED, 20, Duration.ofMinutes(15));
        // 2026-12-28: 재설정 링크 확인 전체 1분 120회, IP 15분 30회
        assertThat(RateLimitPolicy.PASSWORD_RESET_VERIFICATION_TOTAL).extracting(RateLimitPolicy::kind, RateLimitPolicy::limit,
                RateLimitPolicy::window).containsExactly(RateLimitPolicy.Kind.ENDPOINT_TOTAL, 120, Duration.ofMinutes(1));
        assertThat(RateLimitPolicy.PASSWORD_RESET_VERIFICATION_IP).extracting(RateLimitPolicy::kind, RateLimitPolicy::limit,
                RateLimitPolicy::window).containsExactly(RateLimitPolicy.Kind.KEYED, 30, Duration.ofMinutes(15));
        // 전체 버킷 7개, 개별 정책(= overflow 버킷) 9개 (의도된 변경: 2026-12-28 재설정 링크 확인 6 → 7·8 → 9, PY Y2 5 → 6, 2026-12-24 현재 비밀번호 확인 6 → 7, 2026-12-26 회원 확인 7 → 8)
        assertThat(java.util.Arrays.stream(RateLimitPolicy.values())
                .filter(p -> p.kind() == RateLimitPolicy.Kind.ENDPOINT_TOTAL)).hasSize(7);
        assertThat(java.util.Arrays.stream(RateLimitPolicy.values())
                .filter(p -> p.kind() == RateLimitPolicy.Kind.KEYED)).hasSize(9);
        assertThat(limiter.fixedEntries()).isEqualTo(16);   // PY Y2: 11 → 12, 2026-12-24: 12 → 13, 2026-12-26: 13 → 14, 2026-12-28: 14 → 16
        assertThat(FixedWindowRateLimiter.MAX_KEYS).isEqualTo(10_000);
    }

    @Test
    void limitIsExactWithinAWindowAndTheNextWindowStartsAtTheExclusiveEnd() {
        for (int i = 0; i < 10; i++) {
            assertThat(limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, "10.0.0.1").allowed()).isTrue();
        }
        clock.set(WINDOW_START.plus(Duration.ofMinutes(1)).minusMillis(1));   // 창 끝 1ms 전
        RateLimitDecision denied = limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, "10.0.0.1");
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterSeconds()).isEqualTo(1);   // 남은 1ms → 올림 1초
        assertThat(denied.reservation()).isNull();

        clock.set(WINDOW_START.plus(Duration.ofMinutes(1)));   // 창 끝(제외) = 다음 창 시작
        assertThat(limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, "10.0.0.1").allowed()).isTrue();
        assertThat(limiter.currentCount(RateLimitPolicy.LOGIN_IP, "10.0.0.1")).isEqualTo(1);
    }

    @Test
    void retryAfterIsTheRemainingSecondsOfTheWindowRoundedUpAndAtLeastOne() {
        for (int i = 0; i < 5; i++) {
            limiter.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "a@example.com");
        }
        clock.set(WINDOW_START.plusMillis(1));
        assertThat(limiter.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "a@example.com").retryAfterSeconds())
                .isEqualTo(900);   // 899.999초 → 900
        clock.set(WINDOW_START.plusSeconds(600));
        assertThat(limiter.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "a@example.com").retryAfterSeconds())
                .isEqualTo(300);
        assertThat(FixedWindowRateLimiter.retryAfterSeconds(WINDOW_START.toEpochMilli() + 60_000,
                WINDOW_START.toEpochMilli(), RateLimitPolicy.LOGIN_IP)).isEqualTo(1);   // 최소 1
    }

    @Test
    void windowsAreAlignedToTheEpochNotToTheFirstRequest() {
        clock.set(WINDOW_START.plusSeconds(59));
        for (int i = 0; i < 10; i++) {
            assertThat(limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, "k").allowed()).isTrue();
        }
        clock.set(WINDOW_START.plusSeconds(60));   // 1초 뒤 새 창: 경계 앞뒤로 최대 2배까지 몰릴 수 있다(한계)
        for (int i = 0; i < 10; i++) {
            assertThat(limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, "k").allowed()).isTrue();
        }
        assertThat(limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, "k").allowed()).isFalse();
    }

    @Test
    void reservationIsReturnedOnlyInTheSameWindowAndOnlyOnce() {
        RateLimitDecision d = limiter.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "a@example.com");
        assertThat(limiter.currentCount(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "a@example.com")).isEqualTo(1);
        assertThat(limiter.release(d.reservation())).isTrue();
        assertThat(limiter.currentCount(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "a@example.com")).isZero();
        assertThat(limiter.release(d.reservation())).as("중복 반환 없음").isFalse();
        assertThat(limiter.currentCount(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "a@example.com")).isZero();
    }

    @Test
    void reservationFromAnEarlierWindowDoesNotChangeTheNewWindow() {
        RateLimitDecision old = limiter.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "a@example.com");
        clock.set(WINDOW_START.plus(Duration.ofMinutes(15)));   // 새 창
        limiter.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "a@example.com");
        limiter.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "a@example.com");

        assertThat(limiter.release(old.reservation())).isFalse();
        assertThat(limiter.currentCount(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "a@example.com")).isEqualTo(2);
    }

    @Test
    void failureLimitReservesBeforeTheExpensiveStepSoTheSixthAttemptIsRefused() {
        for (int i = 0; i < 5; i++) {
            assertThat(limiter.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "a@example.com").allowed()).isTrue();
        }
        assertThat(limiter.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "a@example.com").allowed()).isFalse();
        // 다른 이메일 키는 영향 없음
        assertThat(limiter.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "b@example.com").allowed()).isTrue();
    }

    @Test
    void endpointTotalIsKeylessAndKeyedPoliciesNeedAKey() {
        assertThatThrownBy(() -> limiter.tryAcquire(RateLimitPolicy.LOGIN_TOTAL, "x"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, ""))
                .isInstanceOf(IllegalArgumentException.class);
        for (int i = 0; i < 120; i++) {
            assertThat(limiter.tryAcquire(RateLimitPolicy.LOGIN_TOTAL, null).allowed()).isTrue();
        }
        RateLimitDecision denied = limiter.tryAcquire(RateLimitPolicy.LOGIN_TOTAL, null);
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterSeconds()).isEqualTo(60);
        // 전체 버킷은 개별 키 수에 들어가지 않는다
        assertThat(limiter.trackedKeyCount()).isZero();
        assertThat(limiter.keyedEntries()).isZero();
        // 다른 엔드포인트 전체 버킷은 따로 센다
        assertThat(limiter.tryAcquire(RateLimitPolicy.PASSWORD_CHANGE_TOTAL, null).allowed()).isTrue();
    }

    @Test
    void sharedConfirmIpCounterIsOnePolicyUnit() {
        // 재설정 확인·이메일 인증 확인은 TOKEN_CONFIRM_IP 하나를 함께 쓴다(SPEC §10.3)
        for (int i = 0; i < 10; i++) {
            assertThat(limiter.tryAcquire(RateLimitPolicy.TOKEN_CONFIRM_IP, "10.0.0.9").allowed()).isTrue();
        }
        assertThat(limiter.tryAcquire(RateLimitPolicy.TOKEN_CONFIRM_IP, "10.0.0.9").allowed()).isFalse();
    }

    @Test
    void sameKeyStringUnderDifferentPoliciesIsCountedSeparately() {
        for (int i = 0; i < 10; i++) {
            limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, "10.0.0.1");
        }
        assertThat(limiter.tryAcquire(RateLimitPolicy.PASSWORD_RESET_REQUEST_IP, "10.0.0.1").allowed()).isTrue();
        assertThat(limiter.trackedKeyCount()).isEqualTo(2);
    }

    @Test
    void saturationPurgesExpiredKeysFirstThenUsesThePolicyOverflowBucketWithoutAddingKeys() {
        FixedWindowRateLimiter small = new FixedWindowRateLimiter(clock, 3);
        small.tryAcquire(RateLimitPolicy.LOGIN_IP, "a");
        small.tryAcquire(RateLimitPolicy.LOGIN_IP, "b");
        small.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "c@example.com");
        assertThat(small.trackedKeyCount()).isEqualTo(3);

        // 포화 + 만료 키 없음 → 새 키는 overflow 버킷으로. 맵·키 수는 그대로
        RateLimitDecision overflow = small.tryAcquire(RateLimitPolicy.LOGIN_IP, "new-1");
        assertThat(overflow.allowed()).isTrue();
        assertThat(overflow.reservation().overflow()).isTrue();
        assertThat(small.hasKey(RateLimitPolicy.LOGIN_IP, "new-1")).isFalse();
        assertThat(small.trackedKeyCount()).isEqualTo(3);
        assertThat(small.keyedEntries()).isEqualTo(3);
        assertThat(small.currentCount(RateLimitPolicy.LOGIN_IP, null)).isEqualTo(1);

        // overflow 버킷도 같은 한도(10)·창: 새 키 여러 개가 합쳐 10을 넘지 못한다
        for (int i = 2; i <= 10; i++) {
            assertThat(small.tryAcquire(RateLimitPolicy.LOGIN_IP, "new-" + i).allowed()).isTrue();
        }
        assertThat(small.tryAcquire(RateLimitPolicy.LOGIN_IP, "new-11").allowed()).isFalse();
        assertThat(small.keyedEntries()).isEqualTo(3);

        // 이미 등록된 키는 포화 중에도 자기 카운트로 제한된다(overflow가 가득 차도 영향 없음)
        assertThat(small.tryAcquire(RateLimitPolicy.LOGIN_IP, "a").allowed()).isTrue();
        assertThat(small.currentCount(RateLimitPolicy.LOGIN_IP, "a")).isEqualTo(2);

        // 다른 정책은 자기 overflow 버킷을 쓴다
        assertThat(small.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "z@example.com").reservation().overflow())
                .isTrue();
        assertThat(small.currentCount(RateLimitPolicy.LOGIN_FAILURE_EMAIL, null)).isEqualTo(1);

        // 1분 뒤: LOGIN_IP 키 두 개는 만료, 15분 창 이메일 키는 유지 → 정리 후 새 일반 키 생성
        clock.set(WINDOW_START.plus(Duration.ofMinutes(1)));
        RateLimitDecision fresh = small.tryAcquire(RateLimitPolicy.LOGIN_IP, "new-12");
        assertThat(fresh.reservation().overflow()).isFalse();
        assertThat(small.hasKey(RateLimitPolicy.LOGIN_IP, "new-12")).isTrue();
        assertThat(small.hasKey(RateLimitPolicy.LOGIN_IP, "a")).isFalse();
        assertThat(small.hasKey(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "c@example.com")).isTrue();
        assertThat(small.trackedKeyCount()).isEqualTo(2).isEqualTo(small.keyedEntries());
    }

    @Test
    void overflowReservationIsReturnedToTheOverflowBucket() {
        FixedWindowRateLimiter small = new FixedWindowRateLimiter(clock, 1);
        small.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "a@example.com");
        RateLimitDecision o = small.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "b@example.com");
        assertThat(o.reservation().overflow()).isTrue();
        assertThat(small.currentCount(RateLimitPolicy.LOGIN_FAILURE_EMAIL, null)).isEqualTo(1);
        assertThat(small.release(o.reservation())).isTrue();
        assertThat(small.currentCount(RateLimitPolicy.LOGIN_FAILURE_EMAIL, null)).isZero();
        assertThat(small.currentCount(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "a@example.com")).isEqualTo(1);
    }

    @Test
    void endpointTotalAppliesRegardlessOfKeySaturation() {
        FixedWindowRateLimiter small = new FixedWindowRateLimiter(clock, 1);
        small.tryAcquire(RateLimitPolicy.LOGIN_IP, "a");
        for (int i = 0; i < 120; i++) {
            assertThat(small.tryAcquire(RateLimitPolicy.LOGIN_TOTAL, null).allowed()).isTrue();
        }
        assertThat(small.tryAcquire(RateLimitPolicy.LOGIN_TOTAL, null).allowed()).isFalse();
    }

    @Test
    void creationFailureRestoresTheReservedKeySlot() {
        FixedWindowRateLimiter small = new FixedWindowRateLimiter(clock, 2);
        small.beforeCreate(() -> {
            throw new IllegalStateException("injected");
        });
        assertThatThrownBy(() -> small.tryAcquire(RateLimitPolicy.LOGIN_IP, "a")).hasMessage("injected");
        assertThat(small.trackedKeyCount()).isZero();
        assertThat(small.keyedEntries()).isZero();

        small.beforeCreate(null);
        assertThat(small.tryAcquire(RateLimitPolicy.LOGIN_IP, "a").allowed()).isTrue();
        assertThat(small.tryAcquire(RateLimitPolicy.LOGIN_IP, "b").allowed()).isTrue();
        assertThat(small.trackedKeyCount()).isEqualTo(2);
    }

    @Test
    void purgeRemovesOnlyExpiredKeysAndDecrementsOncePerRemoval() {
        limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, "a");
        limiter.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "b@example.com");
        clock.set(WINDOW_START.plus(Duration.ofMinutes(1)));
        assertThat(limiter.purgeExpired()).isEqualTo(1);
        assertThat(limiter.purgeExpired()).as("이미 지운 항목을 다시 세지 않는다").isZero();
        assertThat(limiter.trackedKeyCount()).isEqualTo(1).isEqualTo(limiter.keyedEntries());
        clock.set(WINDOW_START.plus(Duration.ofMinutes(15)));
        assertThat(limiter.purgeExpired()).isEqualTo(1);
        assertThat(limiter.trackedKeyCount()).isZero();
    }

    @Test
    void expiredKeyIsReusedInPlaceWithoutChangingTheKeyCount() {
        limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, "a");
        clock.set(WINDOW_START.plus(Duration.ofMinutes(5)));
        assertThat(limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, "a").allowed()).isTrue();
        assertThat(limiter.trackedKeyCount()).isEqualTo(1);
        assertThat(limiter.currentCount(RateLimitPolicy.LOGIN_IP, "a")).isEqualTo(1);
    }

    @Test
    void clearRestoresTheInitialState() {
        for (int i = 0; i < 11; i++) {
            limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, "a");
            limiter.tryAcquire(RateLimitPolicy.LOGIN_TOTAL, null);
        }
        RateLimiterTestAccess.reset(limiter);
        assertThat(limiter.trackedKeyCount()).isZero();
        assertThat(limiter.keyedEntries()).isZero();
        assertThat(limiter.fixedEntries()).isEqualTo(16);   // PY Y2: 11 → 12, 2026-12-24: 12 → 13, 2026-12-26: 13 → 14, 2026-12-28: 14 → 16
        assertThat(limiter.currentCount(RateLimitPolicy.LOGIN_TOTAL, null)).isZero();
        assertThat(limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, "a").allowed()).isTrue();
    }

    @Test
    void reservationToStringDoesNotExposeTheKey() {
        RateLimitDecision d = limiter.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "secret@example.com");
        assertThat(d.reservation().toString()).doesNotContain("secret");
        assertThat(new FixedWindowRateLimiter.Key(RateLimitPolicy.LOGIN_IP, "203.0.113.7").toString())
                .doesNotContain("203.0.113.7");
    }
}
