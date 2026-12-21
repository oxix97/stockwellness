package org.stockwellness.domain.portfolio.vo;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.stockwellness.domain.portfolio.math.FinancialMath;

/**
 * 수익률 시계열 데이터를 관리하는 일급 컬렉션
 */
public record ReturnSeries(Map<LocalDate, BigDecimal> dailyReturns) {

    public ReturnSeries {
        // 날짜순 정렬 보장을 위해 TreeMap 사용
        dailyReturns = Collections.unmodifiableMap(new TreeMap<>(dailyReturns));
    }

    /**
     * 날짜별 EOD 종가에서 일간 수익률(%) 시계열을 만든다.
     *
     * <p>키가 null이거나 값이 null 또는 0 이하인 관측치는 없는 날짜로 보고 버린다(예외 없음).
     * 남은 관측치를 날짜 오름차순으로 정렬해, 두 번째 관측치부터
     * {@code r_t = (P_t − P_prev) / P_prev × 100}을 해당 날짜에 둔다. 입력 맵의 순회 순서와 무관하다.
     * 중간 날짜가 빠지면 그다음 유효 날짜의 수익률이 여러 날에 걸친 값이 된다.
     * 관측치가 2개 미만이면 빈 시계열이다.
     */
    public static ReturnSeries fromClosePrices(Map<LocalDate, BigDecimal> closePrices) {
        if (closePrices == null || closePrices.isEmpty()) {
            return new ReturnSeries(Map.of());
        }

        Map<LocalDate, BigDecimal> validCloses = new TreeMap<>();
        closePrices.forEach((date, close) -> {
            if (date != null && close != null && close.signum() > 0) {
                validCloses.put(date, close);
            }
        });

        Map<LocalDate, BigDecimal> returns = new TreeMap<>();
        BigDecimal previous = null;
        for (Map.Entry<LocalDate, BigDecimal> entry : validCloses.entrySet()) {
            if (previous != null) {
                returns.put(entry.getKey(), FinancialMath.calculateReturnRate(previous, entry.getValue()));
            }
            previous = entry.getValue();
        }
        return new ReturnSeries(returns);
    }

    /**
     * 두 시계열에 모두 값이 있는 날짜만 오름차순으로 모아 같은 인덱스로 짝짓는다.
     * {@code other}가 null이면 빈 결과를 돌려준다.
     */
    public AlignedReturns alignWith(ReturnSeries other) {
        List<LocalDate> dates = new ArrayList<>();
        List<BigDecimal> base = new ArrayList<>();
        List<BigDecimal> paired = new ArrayList<>();
        if (other != null) {
            for (Map.Entry<LocalDate, BigDecimal> entry : dailyReturns.entrySet()) {
                BigDecimal otherValue = other.dailyReturns.get(entry.getKey());
                if (entry.getValue() != null && otherValue != null) {
                    dates.add(entry.getKey());
                    base.add(entry.getValue());
                    paired.add(otherValue);
                }
            }
        }
        return new AlignedReturns(List.copyOf(dates), List.copyOf(base), List.copyOf(paired));
    }

    /**
     * 벤치마크 대비 Beta를 공통 거래일 수익률로 계산한다.
     *
     * @return Beta. 공통 거래일 수익률이 {@link FinancialMath#MIN_PAIRED_OBSERVATIONS}개 미만이면 null(계산 불가)
     */
    public BigDecimal betaAgainst(ReturnSeries benchmark) {
        AlignedReturns aligned = alignWith(benchmark);
        return FinancialMath.calculateBeta(aligned.base(), aligned.other());
    }

    /** 날짜로 짝지은 수익률. 세 리스트의 길이는 같다. */
    public record AlignedReturns(List<LocalDate> dates, List<BigDecimal> base, List<BigDecimal> other) {}

    public boolean isEmpty() {
        return dailyReturns.isEmpty();
    }

    public int size() {
        return dailyReturns.size();
    }

    /**
     * 수익률 데이터 리스트만 추출합니다.
     */
    public List<BigDecimal> getReturnsOnly() {
        return dailyReturns.values().stream().toList();
    }

    /**
     * 표준편차(변동성)를 계산합니다.
     */
    public BigDecimal calculateVolatility() {
        return FinancialMath.calculateStandardDeviation(getReturnsOnly());
    }

    /**
     * 연환산 변동성을 계산합니다.
     */
    public BigDecimal calculateAnnualizedVolatility() {
        return FinancialMath.annualizeVolatility(calculateVolatility());
    }

    /**
     * 누적 수익률 흐름(가치 변화)으로부터 MDD를 계산합니다.
     * @param dailyValues 일일 자산 가치 흐름
     */
    public static BigDecimal calculateMDD(List<BigDecimal> dailyValues) {
        if (dailyValues == null || dailyValues.isEmpty()) return BigDecimal.ZERO;

        BigDecimal maxMDD = BigDecimal.ZERO;
        BigDecimal peak = BigDecimal.ZERO;

        for (BigDecimal value : dailyValues) {
            if (value.compareTo(peak) > 0) peak = value;
            if (peak.compareTo(BigDecimal.ZERO) > 0) {
                // (Peak - Value) / Peak * 100
                BigDecimal drawdown = peak.subtract(value)
                        .divide(peak, new MathContext(16))
                        .multiply(BigDecimal.valueOf(100));
                if (drawdown.compareTo(maxMDD) > 0) maxMDD = drawdown;
            }
        }
        return maxMDD;
    }
    
    /**
     * 수익률 시계열로부터 가치 흐름을 복원하여 MDD를 계산합니다.
     */
    public BigDecimal calculateMDDFromReturns() {
        if (dailyReturns.isEmpty()) return BigDecimal.ZERO;
        
        List<BigDecimal> values = new ArrayList<>();
        BigDecimal current = BigDecimal.valueOf(100);
        values.add(current);
        
        for (BigDecimal r : dailyReturns.values()) {
            BigDecimal multiplier = BigDecimal.ONE.add(r.divide(BigDecimal.valueOf(100), 16, RoundingMode.HALF_UP));
            current = current.multiply(multiplier);
            values.add(current);
        }
        
        return calculateMDD(values);
    }
    
    /**
     * CAGR을 계산합니다.
     */
    public static BigDecimal calculateCAGR(BigDecimal start, BigDecimal end, double years) {
        return FinancialMath.calculateCAGR(start, end, years);
    }
}
