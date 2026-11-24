package com.soloproject.backend.profile;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.outbox.OutboxEventRecorder;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.profile.dto.ProfileRequest;
import com.soloproject.backend.profile.dto.ProfileResponse;
import com.soloproject.backend.user.UserRepository;

/**
 * 재무 프로필 (API §3, SPEC §3.0). 트랜잭션 순서: ① users FOR SHARE → ② financial_profiles INSERT/UPDATE(@Version)
 * → ④ 값이 바뀌었으면 ForecastRequested. 모든 값이 같은 PUT은 버전·ETag·이벤트를 바꾸지 않는다.
 */
@Service
public class ProfileService {

    /** balanceAsOf가 오늘(KST)보다 이 일수를 넘게 지났으면 staleBalance (SPEC §3.0) */
    static final long STALE_BALANCE_DAYS = 35;

    public record Result(ProfileResponse body, long version, boolean created) {
    }

    private final FinancialProfileRepository profiles;
    private final UserRepository users;
    private final OutboxEventRecorder outbox;
    private final Clock clock;

    public ProfileService(FinancialProfileRepository profiles, UserRepository users, OutboxEventRecorder outbox,
                          Clock clock) {
        this.profiles = profiles;
        this.users = users;
        this.outbox = outbox;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Result get(long userId) {
        FinancialProfile p = profiles.findById(userId).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        return new Result(toResponse(p), p.getVersion(), false);
    }

    /**
     * @param ifMatchVersion If-Match 버전 (없으면 null)
     */
    @Transactional
    public Result put(long userId, ProfileRequest request, Long ifMatchVersion) {
        ProfileValues values = validate(request);
        users.lockForShare(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));   // ①
        Instant now = clock.instant();

        FinancialProfile existing = profiles.findById(userId).orElse(null);                           // ②
        if (existing == null) {
            if (ifMatchVersion != null) {
                // 클라이언트는 있는 프로필의 버전을 안다고 보냈지만 프로필이 없다 → 버전 불일치
                throw new ApiException(ErrorCode.CONCURRENT_MODIFICATION);
            }
            int inserted = profiles.insertIfAbsent(userId, values.currentBalance(), values.balanceAsOf(),
                    values.payCycle().name(), values.payAmount(), values.payday(), values.payAnchorDate(),
                    values.targetSavings(), now);
            if (inserted == 0) {
                throw new ApiException(ErrorCode.CONCURRENT_MODIFICATION); // 다른 탭이 먼저 생성
            }
            FinancialProfile created = profiles.findById(userId).orElseThrow();
            recordForecast(userId, created.getVersion(), "PROFILE_CREATED");                         // ④
            return new Result(toResponse(created), created.getVersion(), true);
        }

        if (ifMatchVersion == null) {
            throw ApiException.invalid("If-Match", "required header is missing");
        }
        if (existing.getVersion() != ifMatchVersion) {
            throw new ApiException(ErrorCode.CONCURRENT_MODIFICATION);
        }
        if (existing.sameValues(values)) {
            return new Result(toResponse(existing), existing.getVersion(), false);
        }
        existing.apply(values, now);
        profiles.saveAndFlush(existing); // UPDATE ... WHERE version = ? (0건이면 409)
        recordForecast(userId, existing.getVersion(), "PROFILE_UPDATED");                             // ④
        return new Result(toResponse(existing), existing.getVersion(), false);
    }

    private void recordForecast(long userId, long profileVersion, String trigger) {
        outbox.record(userId, "FINANCIAL_PROFILE", userId, OutboxEventType.ForecastRequested,
                Map.of("trigger", trigger, "profile_version", profileVersion));
    }

    private ProfileValues validate(ProfileRequest r) {
        List<FieldErrorDetail> errors = new ArrayList<>();
        PayCycle cycle = PayCycle.valueOf(r.payCycle());
        if (cycle == PayCycle.MONTHLY) {
            if (r.payday() == null) {
                errors.add(new FieldErrorDetail("payday", "must not be null when payCycle is MONTHLY"));
            }
            if (r.payAnchorDate() != null) {
                errors.add(new FieldErrorDetail("payAnchorDate", "must be null when payCycle is MONTHLY"));
            }
        } else {
            if (r.payAnchorDate() == null) {
                errors.add(new FieldErrorDetail("payAnchorDate", "must not be null when payCycle is BIWEEKLY"));
            }
            if (r.payday() != null) {
                errors.add(new FieldErrorDetail("payday", "must be null when payCycle is BIWEEKLY"));
            }
        }
        if (r.balanceAsOf().isAfter(today())) {
            errors.add(new FieldErrorDetail("balanceAsOf", "must not be in the future"));
        }
        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }
        return new ProfileValues(r.currentBalance(), r.balanceAsOf(), cycle, r.payAmount(), r.payday(),
                r.payAnchorDate(), r.targetSavings() == null ? 0L : r.targetSavings());
    }

    private LocalDate today() {
        return LocalDate.now(clock.withZone(TimeConfig.BUSINESS_ZONE));
    }

    private ProfileResponse toResponse(FinancialProfile p) {
        boolean stale = ChronoUnit.DAYS.between(p.getBalanceAsOf(), today()) > STALE_BALANCE_DAYS;
        return new ProfileResponse(p.getCurrentBalance(), p.getBalanceAsOf(), p.getPayCycle().name(), p.getPayAmount(),
                p.getPayday(), p.getPayAnchorDate(), p.getTargetSavings(), p.getPayCycle().monthlyIncome(p.getPayAmount()),
                stale, p.getUpdatedAt().truncatedTo(ChronoUnit.SECONDS).atZone(TimeConfig.BUSINESS_ZONE).toOffsetDateTime());
    }
}
