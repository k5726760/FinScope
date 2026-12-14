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

import com.soloproject.backend.global.error.InputErrorMessages;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.analysis.forecast.AnomalyAlertBackfill;
import com.soloproject.backend.analysis.forecast.PendingAnalysis;
import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.outbox.OutboxEventRecorder;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.profile.domain.WorkDays;
import com.soloproject.backend.profile.dto.ProfileRequest;
import com.soloproject.backend.profile.dto.ProfileResponse;
import com.soloproject.backend.user.UserRepository;

/**
 * 재무 프로필 (API §3, SPEC §3.0). 트랜잭션 순서: ① users FOR SHARE → ② financial_profiles INSERT/UPDATE(@Version)
 * → ④ 값이 바뀌었으면 ForecastRequested. 모든 값이 같은 PUT은 버전·ETag·이벤트를 바꾸지 않는다.
 * <p>
 * 최초 등록과 기준일({@code balanceAsOf}) 변경 때는 같은 트랜잭션 ④에서 [기준일 − 6일, 기준일]의 기존 이상 지출 중 알림이
 * 없는 것을 보강한다(P5 5-6 F8·F10). 끝나지 않은 분석 단계가 있으면 오래된 판정일 수 있어 하지 않고, 그 파이프라인의 FORECAST가
 * 보강한다. 외부 HTTP는 부르지 않으며 프로필 저장이 실패하면 함께 롤백된다.
 */
@Service
public class ProfileService {

    /**
     * 본인 재무 프로필이 아직 없을 때의 404 문구 (2026-12-04 P6-7d 개선 F4). 상태·코드는 RESOURCE_NOT_FOUND 그대로이고,
     * 다른 리소스의 404(거래·알림·업로드·권한 없음)는 공통 문구를 쓴다. 프로필은 본인 것만 조회하므로 다른 사용자 정보를 드러내지 않는다.
     */
    public static final String PROFILE_NOT_FOUND_MESSAGE = "등록된 재무 프로필이 없습니다.";

    /** balanceAsOf가 오늘(KST)보다 이 일수를 넘게 지났으면 staleBalance (SPEC §3.0) */
    static final long STALE_BALANCE_DAYS = 35;

    public record Result(ProfileResponse body, long version, boolean created) {
    }

    private final FinancialProfileRepository profiles;
    private final UserRepository users;
    private final OutboxEventRecorder outbox;
    private final Clock clock;
    private final PendingAnalysis pendingAnalysis;
    private final AnomalyAlertBackfill alertBackfill;

    public ProfileService(FinancialProfileRepository profiles, UserRepository users, OutboxEventRecorder outbox,
                          Clock clock, PendingAnalysis pendingAnalysis, AnomalyAlertBackfill alertBackfill) {
        this.profiles = profiles;
        this.users = users;
        this.outbox = outbox;
        this.clock = clock;
        this.pendingAnalysis = pendingAnalysis;
        this.alertBackfill = alertBackfill;
    }

    @Transactional(readOnly = true)
    public Result get(long userId) {
        FinancialProfile p = profiles.findById(userId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND, PROFILE_NOT_FOUND_MESSAGE));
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
                    values.workDays() == null ? null : values.workDays().mask(), values.expectedMonthlyIncome(),
                    values.targetSavings(), now);
            if (inserted == 0) {
                throw new ApiException(ErrorCode.CONCURRENT_MODIFICATION); // 다른 탭이 먼저 생성
            }
            FinancialProfile created = profiles.findById(userId).orElseThrow();
            backfillAnomalyAlerts(userId, created.getBalanceAsOf(), now);                               // ④ F8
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
        LocalDate asOfBefore = existing.getBalanceAsOf();
        existing.apply(values, now);
        profiles.saveAndFlush(existing); // UPDATE ... WHERE version = ? (0건이면 409)
        if (!existing.getBalanceAsOf().equals(asOfBefore)) {
            backfillAnomalyAlerts(userId, existing.getBalanceAsOf(), now);                            // ④ F10
        }
        recordForecast(userId, existing.getVersion(), "PROFILE_UPDATED");                             // ④
        return new Result(toResponse(existing), existing.getVersion(), false);
    }

    /** 끝나지 않은 분석 단계가 없을 때만 (users FOR SHARE를 쥔 상태라 그동안 새 분석 이벤트가 생기지 않는다) */
    private void backfillAnomalyAlerts(long userId, LocalDate asOf, Instant now) {
        if (!pendingAnalysis.exists(userId)) {
            alertBackfill.fill(userId, asOf, now);
        }
    }

    private void recordForecast(long userId, long profileVersion, String trigger) {
        outbox.record(userId, "FINANCIAL_PROFILE", userId, OutboxEventType.ForecastRequested,
                Map.of("trigger", trigger, "profile_version", profileVersion));
    }

    private ProfileValues validate(ProfileRequest r) {
        List<FieldErrorDetail> errors = new ArrayList<>();
        PayCycle cycle = PayCycle.valueOf(r.payCycle());
        // 주기별 필드 조합 (default 없는 switch 식: 주기를 추가하면 컴파일 오류, X10). 오류 순서(U7, X11·X12): 필수 필드(DAILY는 근무
        // 요일 값 검증 포함) → 비워야 할 필드(payday → payAnchorDate → workDays → expectedMonthlyIncome) → NONE·IRREGULAR의 payAmount
        // → balanceAsOf 미래
        errors.addAll(switch (cycle) {
            case MONTHLY -> cycleFieldErrors(cycle, r, "payday", List.of("payAnchorDate", "workDays", EXPECTED));
            case BIWEEKLY, WEEKLY -> cycleFieldErrors(cycle, r, "payAnchorDate", List.of("payday", "workDays", EXPECTED));
            case DAILY -> cycleFieldErrors(cycle, r, "workDays", List.of("payday", "payAnchorDate", EXPECTED));
            case NONE -> cycleFieldErrors(cycle, r, null, List.of("payday", "payAnchorDate", "workDays", EXPECTED));
            case IRREGULAR -> cycleFieldErrors(cycle, r, null, List.of("payday", "payAnchorDate", "workDays"));
        });
        if ((cycle == PayCycle.NONE || cycle == PayCycle.IRREGULAR) && r.payAmount() != 0) {
            errors.add(FieldErrorDetail.of("payAmount", "must be 0 when payCycle is " + cycle.name(),
                    InputErrorKind.UNSUPPORTED_VALUE,
                    InputErrorMessages.mustBeZeroForCycle(InputErrorMessages.label("payAmount"), cycle.name())));
        }
        if (r.balanceAsOf().isAfter(today())) {
            errors.add(FieldErrorDetail.of("balanceAsOf", "must not be in the future", InputErrorKind.RANGE,
                    InputErrorMessages.notFuture(InputErrorMessages.label("balanceAsOf"))));
        }
        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }
        WorkDays workDays = cycle == PayCycle.DAILY ? WorkDays.fromCodes(r.workDays()) : null;
        return new ProfileValues(r.currentBalance(), r.balanceAsOf(), cycle, r.payAmount(), r.payday(),
                r.payAnchorDate(), r.targetSavings() == null ? 0L : r.targetSavings(), workDays,
                cycle == PayCycle.IRREGULAR ? r.expectedMonthlyIncome() : null);
    }

    /**
     * 이 주기에 필요한 필드가 없으면 필수 오류(근무 요일은 값이 규칙에 맞지 않으면 지원하지 않는 값 오류), 그 뒤 넣을 수 없는 필드에
     * 값이 있으면 주어진 순서대로 지원하지 않는 값 오류.
     *
     * @param requiredField 필수 필드 (NONE은 없음)
     */
    private static List<FieldErrorDetail> cycleFieldErrors(PayCycle cycle, ProfileRequest r, String requiredField,
                                                           List<String> forbiddenFields) {
        String name = cycle.name();
        List<FieldErrorDetail> errors = new ArrayList<>(4);
        if (requiredField != null) {
            if (!present(r, requiredField)) {
                errors.add(FieldErrorDetail.of(requiredField, "must not be null when payCycle is " + name,
                        InputErrorKind.REQUIRED, InputErrorMessages.requiredForCycle(InputErrorMessages.label(requiredField), name)));
            } else if ("workDays".equals(requiredField) && !WorkDays.isValidCodes(r.workDays())) {
                errors.add(FieldErrorDetail.of("workDays", WORK_DAYS_REASON, InputErrorKind.UNSUPPORTED_VALUE,
                        InputErrorMessages.workDaysValues()));
            }
        }
        for (String forbidden : forbiddenFields) {
            if (present(r, forbidden)) {
                errors.add(FieldErrorDetail.of(forbidden, "must be null when payCycle is " + name,
                        InputErrorKind.UNSUPPORTED_VALUE,
                        InputErrorMessages.mustBeEmptyForCycle(InputErrorMessages.label(forbidden), name)));
            }
        }
        return errors;
    }

    /** 예상 월 소득 필드 이름 (IRREGULAR만, PX X12) */
    private static final String EXPECTED = "expectedMonthlyIncome";

    /** 근무 요일 값 오류의 기계 판독용 사유 (런웨이 가정 시뮬레이션과 같다) */
    public static final String WORK_DAYS_REASON = "must be 1 to 7 distinct values of MON, TUE, WED, THU, FRI, SAT, SUN";

    /** 지급 일정 필드(X12: 예상 월 소득 포함)에 null이 아닌 값이 있는지 */
    private static boolean present(ProfileRequest r, String field) {
        return switch (field) {
            case "payday" -> r.payday() != null;
            case "payAnchorDate" -> r.payAnchorDate() != null;
            case "workDays" -> r.workDays() != null;
            case EXPECTED -> r.expectedMonthlyIncome() != null;
            default -> throw new IllegalArgumentException("not a pay schedule field");
        };
    }

    private LocalDate today() {
        return LocalDate.now(clock.withZone(TimeConfig.BUSINESS_ZONE));
    }

    private ProfileResponse toResponse(FinancialProfile p) {
        boolean stale = ChronoUnit.DAYS.between(p.getBalanceAsOf(), today()) > STALE_BALANCE_DAYS;
        return new ProfileResponse(p.getCurrentBalance(), p.getBalanceAsOf(), p.getPayCycle().name(), p.getPayAmount(),
                p.getPayday(), p.getPayAnchorDate(), p.getTargetSavings(),
                p.getPayCycle().monthlyIncome(p.getPayAmount(), p.getWorkDays()), stale,
                p.getUpdatedAt().truncatedTo(ChronoUnit.SECONDS).atZone(TimeConfig.BUSINESS_ZONE).toOffsetDateTime(),
                p.getWorkDays() == null ? null : p.getWorkDays().codes(), p.getExpectedMonthlyIncome());
    }
}
