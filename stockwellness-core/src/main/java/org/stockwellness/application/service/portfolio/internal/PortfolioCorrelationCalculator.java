package org.stockwellness.application.service.portfolio.internal;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.springframework.stereotype.Component;
import org.stockwellness.domain.portfolio.math.FinancialMath;
import org.stockwellness.domain.portfolio.vo.ReturnSeries;

@Component
public class PortfolioCorrelationCalculator {

    private static final MathContext MC = MathContext.DECIMAL64;

    /**
     * 같은 날짜끼리 짝지은 일간 수익률 두 리스트의 피어슨 상관계수를 계산한다. 결과는 scale 4, HALF_UP이다.
     *
     * @return 상관계수. 입력이 null이거나 길이가 다르거나 {@link FinancialMath#MIN_PAIRED_OBSERVATIONS}개 미만이면
     *         null(계산 불가). 한쪽 분산이 0이면 0을 그대로 돌려준다(#362 소관).
     */
    public BigDecimal calculateCorrelation(List<BigDecimal> returnsA, List<BigDecimal> returnsB) {
        if (returnsA == null || returnsB == null || returnsA.size() != returnsB.size()
                || returnsA.size() < FinancialMath.MIN_PAIRED_OBSERVATIONS) {
            return null;
        }

        BigDecimal aMean = calculateMean(returnsA);
        BigDecimal bMean = calculateMean(returnsB);

        BigDecimal covariance = BigDecimal.ZERO;
        BigDecimal aVariance = BigDecimal.ZERO;
        BigDecimal bVariance = BigDecimal.ZERO;

        for (int i = 0; i < returnsA.size(); i++) {
            BigDecimal aDiff = returnsA.get(i).subtract(aMean);
            BigDecimal bDiff = returnsB.get(i).subtract(bMean);
            
            covariance = covariance.add(aDiff.multiply(bDiff, MC));
            aVariance = aVariance.add(aDiff.pow(2, MC));
            bVariance = bVariance.add(bDiff.pow(2, MC));
        }

        BigDecimal varianceProduct = aVariance.multiply(bVariance, MC);
        if (varianceProduct.compareTo(BigDecimal.ZERO) == 0) {
            return BigDecimal.ZERO;
        }

        BigDecimal denominator = varianceProduct.sqrt(MC);
        
        if (denominator.compareTo(BigDecimal.ZERO) == 0) {
            return BigDecimal.ZERO;
        }

        return covariance.divide(denominator, 4, RoundingMode.HALF_UP);
    }

    /**
     * 두 종목의 날짜별 종가로 일간 수익률 상관계수를 계산한다.
     *
     * <p>종가가 null이거나 0 이하인 날짜는 없는 날짜로 보고, 두 종목 모두 종가가 있는 날짜(가격 날짜 교집합)만 남긴 뒤
     * 수익률을 만든다. 수익률 교집합이 아니라 가격 날짜를 먼저 맞추는 이유: 한 종목만 하루가 빠졌을 때
     * 수익률 교집합을 쓰면 한쪽은 2일치, 다른 쪽은 1일치 수익률이 짝지어지기 때문이다.
     *
     * @return 상관계수. 짝지은 수익률이 3개 미만이면 null(계산 불가)
     */
    public BigDecimal calculateCorrelationFromClosePrices(
            Map<LocalDate, BigDecimal> closesA, Map<LocalDate, BigDecimal> closesB) {
        Set<LocalDate> commonDates = positiveCloseDates(closesA);
        commonDates.retainAll(positiveCloseDates(closesB));

        ReturnSeries seriesA = ReturnSeries.fromClosePrices(restrictTo(closesA, commonDates));
        ReturnSeries seriesB = ReturnSeries.fromClosePrices(restrictTo(closesB, commonDates));
        ReturnSeries.AlignedReturns aligned = seriesA.alignWith(seriesB);
        return calculateCorrelation(aligned.base(), aligned.other());
    }

    /**
     * 종목별 날짜 종가로 상관계수 행렬을 만든다. 대각은 1.0000이고 대칭이다.
     * 대각이 아닌 셀은 공통 거래일 수익률이 부족하면 null(계산 불가)일 수 있다.
     */
    public Map<String, Map<String, BigDecimal>> calculateMatrix(Map<String, Map<LocalDate, BigDecimal>> closePricesBySymbol) {
        Map<String, Map<String, BigDecimal>> matrix = new HashMap<>();
        List<String> symbols = closePricesBySymbol.keySet().stream().sorted().toList();

        for (String s1 : symbols) {
            matrix.put(s1, new HashMap<>());
            for (String s2 : symbols) {
                if (s1.equals(s2)) {
                    matrix.get(s1).put(s2, BigDecimal.ONE.setScale(4, RoundingMode.HALF_UP));
                } else if (matrix.containsKey(s2) && matrix.get(s2).containsKey(s1)) {
                    matrix.get(s1).put(s2, matrix.get(s2).get(s1));
                } else {
                    matrix.get(s1).put(s2, calculateCorrelationFromClosePrices(
                            closePricesBySymbol.get(s1), closePricesBySymbol.get(s2)));
                }
            }
        }

        return matrix;
    }

    private static Set<LocalDate> positiveCloseDates(Map<LocalDate, BigDecimal> closes) {
        Set<LocalDate> dates = new TreeSet<>();
        if (closes != null) {
            closes.forEach((date, close) -> {
                if (date != null && close != null && close.signum() > 0) {
                    dates.add(date);
                }
            });
        }
        return dates;
    }

    private static Map<LocalDate, BigDecimal> restrictTo(Map<LocalDate, BigDecimal> closes, Set<LocalDate> dates) {
        Map<LocalDate, BigDecimal> restricted = new TreeMap<>();
        if (closes != null) {
            dates.forEach(date -> restricted.put(date, closes.get(date)));
        }
        return restricted;
    }

    private BigDecimal calculateMean(List<BigDecimal> data) {
        BigDecimal sum = data.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        return sum.divide(BigDecimal.valueOf(data.size()), MC);
    }
}
