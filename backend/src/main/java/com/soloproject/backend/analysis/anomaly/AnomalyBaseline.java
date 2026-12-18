package com.soloproject.backend.analysis.anomaly;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.sql.Array;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.soloproject.backend.global.money.MoneyRounding;

/**
 * 이상 지출의 기준 분포 재계산 (SPEC §3.G "평소 대비 증가 금액", P7-B A2, 2026-12-18 사용자 승인). 조회 전용이며 쓰기·잠금이 없다.
 * <p>
 * 탐지 때의 기준 평균은 저장하지 않으므로({@code AnomalyWriter}는 판정·점수·사유만 저장), 탐지와 <b>같은 정의</b>로 지금 원장에서 다시 센다:
 * 같은 사용자·같은 카테고리, 판정 적격({@link AnomalyInputReader#ELIGIBLE}), 거래일이 [{@link AnomalyInputReader#windowStart}(X),
 * X − 1일]. 새 표본 규칙을 만들지 않는다. SPEC §3.C의 재판정 영향 범위 규칙상, 분석 파이프라인이 끝났고 미해결 실패가 없으면 이 표본은
 * 마지막 판정 때의 표본과 같다. 그래도 같은지 직접 확인한다: 다시 센 표본으로 Analytics와 같은 방법(소수 50자리 제곱근, 표본표준편차 n − 1,
 * 점수 소수 셋째 자리 HALF_UP)으로 점수를 계산해 <b>저장된 점수와 정확히 같을 때만</b> 기준값을 준다. 다르면 기준이 바뀐 것이라
 * 추정값을 주지 않는다({@link Status#BASELINE_CHANGED}).
 * <p>
 * 증가액 = 금액 − 기준 평균(정확한 분수). 표시값은 {@link MoneyRounding#ANOMALY_EXCESS_DISPLAY}(0 방향 버림)로 원 단위,
 * 평균 표시값은 {@link MoneyRounding#DECIMAL_DISPLAY}로 소수 둘째 자리(Analytics {@code sample_mean} 출력 규칙과 같음).
 */
@Component
public class AnomalyBaseline {

    /** Analytics {@code MIN_SAMPLES} (SPEC §3.C) */
    static final int MIN_SAMPLES = 10;
    /**
     * Analytics {@code _SQRT_PRECISION} (유효 숫자 50자리). 50번째 자리의 중간 반올림 방식 차이는 소수 셋째 자리 점수를 바꾸지 못하고,
     * 정확히 경계에 걸리는 드문 경우에도 불일치는 {@link Status#BASELINE_CHANGED}(기준값 없음)로 끝나 잘못된 값을 주지 않는다.
     */
    private static final MathContext PRECISION = new MathContext(50);
    private static final BigInteger Z_THRESHOLD_SQUARED_NUM = BigInteger.valueOf(25);   // 2.5² = 25/4
    private static final BigInteger Z_THRESHOLD_SQUARED_DEN = BigInteger.valueOf(4);

    /** 기준값을 줄 수 있는가 */
    public enum Status {
        /** 기준값과 증가액을 준다 */
        AVAILABLE,
        /** 분류·이상 판정이 진행 중 */
        ANALYSIS_PENDING,
        /** 해결되지 않은 분석 실패가 있음 */
        ANALYSIS_UNRESOLVED,
        /** 지금 표본이 판정 조건(10건 이상, 분산 0 초과)을 만족하지 않음 */
        INSUFFICIENT_BASELINE,
        /** 지금 표본으로 계산한 점수가 저장된 판정과 다름 (탐지 기준과 재계산 기준 불일치) */
        BASELINE_CHANGED
    }

    /** 대상 이상 지출 한 건 */
    public record Target(long transactionId, LocalDate transactedOn, String category, long amount, String reason,
                         BigDecimal storedScore) {
    }

    /**
     * @param average 기준 평균 표시값 (소수 둘째 자리), AVAILABLE이 아니면 null
     * @param excess  증가액 표시값 (원, 0 방향 버림), AVAILABLE이 아니면 null
     * @param size    지금 기준 분포 건수, AVAILABLE이 아니면 null
     */
    public record Result(Status status, BigDecimal average, Long excess, Integer size) {

        static Result unavailable(Status status) {
            return new Result(status, null, null, null);
        }
    }

    /** 기준 분포 집계 (n, Σx, Σx²): 정확한 정수 */
    record Sums(long count, BigInteger sum, BigInteger sumOfSquares) {
    }

    private final JdbcTemplate jdbc;

    public AnomalyBaseline(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 대상들의 기준값. 호출자의 읽기 트랜잭션(한 스냅샷) 안에서 부른다. 대상 수와 관계없이 쿼리 1회.
     * 분석 대기·미해결이면 SQL 없이 모두 그 상태다.
     */
    public Map<Long, Result> compute(long userId, List<Target> targets, boolean analysisPending, boolean analysisUnresolved) {
        Map<Long, Result> out = new HashMap<>();
        if (targets.isEmpty()) {
            return out;
        }
        if (analysisPending || analysisUnresolved) {
            Status s = analysisPending ? Status.ANALYSIS_PENDING : Status.ANALYSIS_UNRESOLVED;
            targets.forEach(t -> out.put(t.transactionId(), Result.unavailable(s)));
            return out;
        }
        Map<Long, Sums> sums = sums(userId, targets);
        for (Target t : targets) {
            out.put(t.transactionId(), evaluate(t, sums.getOrDefault(t.transactionId(), new Sums(0, BigInteger.ZERO,
                    BigInteger.ZERO))));
        }
        return out;
    }

    /** 순수 계산 (단위 테스트 대상) */
    static Result evaluate(Target t, Sums s) {
        if (!"Z_SCORE".equals(t.reason()) || t.storedScore() == null) {
            return Result.unavailable(Status.BASELINE_CHANGED);
        }
        long n = s.count();
        if (n < MIN_SAMPLES) {
            return Result.unavailable(Status.INSUFFICIENT_BASELINE);
        }
        BigInteger bn = BigInteger.valueOf(n);
        // 분산 = (nΣx² − (Σx)²) / (n(n − 1)), 편차 = x − Σx/n = (nx − Σx)/n  (모두 정확한 정수 분자·분모)
        BigInteger varNum = bn.multiply(s.sumOfSquares()).subtract(s.sum().multiply(s.sum()));
        BigInteger varDen = bn.multiply(bn.subtract(BigInteger.ONE));
        if (varNum.signum() <= 0) {
            return Result.unavailable(Status.INSUFFICIENT_BASELINE);   // 분산 0 (ZERO_VARIANCE)
        }
        BigInteger devNum = bn.multiply(BigInteger.valueOf(t.amount())).subtract(s.sum());
        // 판정 유지 확인: 편차 ≥ 0 이고 편차² ≥ 6.25 × 분산 (반올림 전 정확한 값, Analytics와 같은 식)
        //   devNum²/n² ≥ (25/4)·varNum/varDen  ⇔  4·devNum²·varDen ≥ 25·varNum·n²
        boolean stillAnomaly = devNum.signum() >= 0
                && Z_THRESHOLD_SQUARED_DEN.multiply(devNum.pow(2)).multiply(varDen)
                .compareTo(Z_THRESHOLD_SQUARED_NUM.multiply(varNum).multiply(bn.pow(2))) >= 0;
        if (!stillAnomaly || score(devNum, bn, varNum, varDen).compareTo(t.storedScore()) != 0) {
            return Result.unavailable(Status.BASELINE_CHANGED);
        }
        BigDecimal average = new BigDecimal(s.sum()).divide(new BigDecimal(bn), 2, MoneyRounding.DECIMAL_DISPLAY);
        long excess = new BigDecimal(devNum).divide(new BigDecimal(bn), 0, MoneyRounding.ANOMALY_EXCESS_DISPLAY)
                .longValueExact();
        return new Result(Status.AVAILABLE, average, excess, (int) n);
    }

    /** Analytics {@code _z_string}과 같은 계산: (편차 / sqrt(분산)) 소수 50자리, 표시 소수 셋째 자리 HALF_UP */
    static BigDecimal score(BigInteger devNum, BigInteger n, BigInteger varNum, BigInteger varDen) {
        BigDecimal deviation = new BigDecimal(devNum).divide(new BigDecimal(n), PRECISION);
        BigDecimal variance = new BigDecimal(varNum).divide(new BigDecimal(varDen), PRECISION);
        BigDecimal z = deviation.divide(variance.sqrt(PRECISION), PRECISION);
        return z.setScale(3, MoneyRounding.DECIMAL_DISPLAY);
    }

    private Map<Long, Sums> sums(long userId, List<Target> targets) {
        Long[] ids = new Long[targets.size()];
        String[] cats = new String[targets.size()];
        Date[] froms = new Date[targets.size()];
        Date[] tos = new Date[targets.size()];
        for (int i = 0; i < targets.size(); i++) {
            Target t = targets.get(i);
            ids[i] = t.transactionId();
            cats[i] = t.category();
            froms[i] = Date.valueOf(AnomalyInputReader.windowStart(t.transactedOn()));
            tos[i] = Date.valueOf(t.transactedOn().minusDays(1));
        }
        String sql = "SELECT r.id, count(p.amount_krw), COALESCE(sum(p.amount_krw), 0), "
                + "COALESCE(sum(p.amount_krw::numeric * p.amount_krw), 0) "
                + "FROM unnest(?::bigint[], ?::text[], ?::date[], ?::date[]) AS r(id, category, from_d, to_d) "
                + "LEFT JOIN LATERAL (SELECT t.amount_krw FROM transactions t WHERE t.user_id = ? "
                + "AND t.category = r.category AND t.transacted_on BETWEEN r.from_d AND r.to_d AND "
                + AnomalyInputReader.ELIGIBLE + ") p ON TRUE GROUP BY r.id";
        Map<Long, Sums> out = new HashMap<>();
        jdbc.query(con -> {
            PreparedStatement ps = con.prepareStatement(sql);
            Array a1 = con.createArrayOf("bigint", ids);
            Array a2 = con.createArrayOf("text", cats);
            Array a3 = con.createArrayOf("date", froms);
            Array a4 = con.createArrayOf("date", tos);
            ps.setArray(1, a1);
            ps.setArray(2, a2);
            ps.setArray(3, a3);
            ps.setArray(4, a4);
            ps.setLong(5, userId);
            return ps;
        }, rs -> {
            out.put(rs.getLong(1), new Sums(rs.getLong(2), rs.getBigDecimal(3).toBigIntegerExact(),
                    rs.getBigDecimal(4).toBigIntegerExact()));
        });
        return out;
    }
}
