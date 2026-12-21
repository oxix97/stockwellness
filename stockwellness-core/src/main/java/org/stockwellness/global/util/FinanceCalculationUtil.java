package org.stockwellness.global.util;

import java.math.BigDecimal;
import java.math.MathContext;

/**
 * 순수 금융 수치 계산을 위한 유틸리티
 */
public class FinanceCalculationUtil {

    /**
     * 두 수의 비율(%)을 고정밀(16자리)로 계산합니다.
     */
    public static BigDecimal calculateRate(BigDecimal numerator, BigDecimal denominator) {
        if (denominator == null || denominator.compareTo(BigDecimal.ZERO) == 0) {
            return BigDecimal.ZERO;
        }
        return numerator.divide(denominator, new MathContext(16))
                .multiply(BigDecimal.valueOf(100));
    }
}
