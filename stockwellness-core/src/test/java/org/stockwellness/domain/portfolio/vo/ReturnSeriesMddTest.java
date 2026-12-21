package org.stockwellness.domain.portfolio.vo;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #369 단독 MDD 기댓값·경계값 테스트.
 *
 * <p>공식(현재 구현 기준): MDD = max over t of (peak_t - value_t) / peak_t × 100.
 * 결과는 <b>양수 퍼센트</b>(예: 50 = -50% 하락)이며 하락이 없으면 0이다.
 * peak가 0 이하인 구간은 낙폭을 계산하지 않는다. 나눗셈은 MathContext(16)이다.
 * 아래 기댓값은 유한 소수로 떨어지도록 골라 정확히 비교한다.
 */
@DisplayName("ReturnSeries MDD 기댓값/경계값 (#369)")
class ReturnSeriesMddTest {

    @Test
    @DisplayName("정상: 가치 흐름에서 최대 낙폭은 고점 130 -> 저점 65 = 50%")
    void mddFromValues() {
        // 가치: 100 -> 120 -> 90 -> 130 -> 65 -> 100
        // 첫 낙폭: (120 - 90) / 120 = 25%
        // 둘째 낙폭: (130 - 65) / 130 = 50%  <- 최대
        List<BigDecimal> values = decimals("100", "120", "90", "130", "65", "100");

        assertThat(ReturnSeries.calculateMDD(values)).isEqualByComparingTo("50");
    }

    @Test
    @DisplayName("정상: 전 구간 음수 수익률 -10%×3 이면 100 -> 72.9, MDD = 27.1%")
    void mddFromAllNegativeReturns() {
        // 가치 복원: 100 × 0.9 = 90, × 0.9 = 81, × 0.9 = 72.9
        // MDD = (100 - 72.9) / 100 × 100 = 27.1
        ReturnSeries series = new ReturnSeries(Map.of(
                LocalDate.of(2026, 1, 5), new BigDecimal("-10"),
                LocalDate.of(2026, 1, 6), new BigDecimal("-10"),
                LocalDate.of(2026, 1, 7), new BigDecimal("-10")
        ));

        assertThat(series.calculateMDDFromReturns()).isEqualByComparingTo("27.1");
    }

    @Test
    @DisplayName("경계: 휴장일로 날짜가 비어도 관측된 수익률만 날짜순으로 이어 붙인다")
    void mddFromReturnsSkipsMissingDates() {
        // 1/9(금) 다음 1/12(월). 주말 날짜는 수익률이 없고 0으로 채우지 않는다.
        // 입력 순서와 무관하게 TreeMap 정렬: [+20 (1/8), -25 (1/9), +10 (1/12)]
        // 가치: 100 -> 120 -> 90 -> 99, MDD = (120 - 90) / 120 = 25%
        ReturnSeries series = new ReturnSeries(Map.of(
                LocalDate.of(2026, 1, 12), new BigDecimal("10"),
                LocalDate.of(2026, 1, 8), new BigDecimal("20"),
                LocalDate.of(2026, 1, 9), new BigDecimal("-25")
        ));

        assertThat(series.calculateMDDFromReturns()).isEqualByComparingTo("25");
    }

    @Test
    @DisplayName("경계: 계속 오르기만 하면 MDD는 0이다")
    void monotonicIncreaseIsZero() {
        assertThat(ReturnSeries.calculateMDD(decimals("100", "101", "105"))).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("경계: 빈 기간·null·가격 1개면 0을 반환한다 (null·예외 아님)")
    void emptyNullOrSingleIsZero() {
        assertThat(ReturnSeries.calculateMDD(List.of())).isEqualByComparingTo("0");
        assertThat(ReturnSeries.calculateMDD(null)).isEqualByComparingTo("0");
        assertThat(ReturnSeries.calculateMDD(decimals("100"))).isEqualByComparingTo("0");
        assertThat(new ReturnSeries(Map.of()).calculateMDDFromReturns()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("경계: 고점이 0 이하인 구간은 낙폭을 계산하지 않는다")
    void nonPositivePeakIsIgnored() {
        // peak 초기값 0. 0 구간은 건너뛰고 100이 고점이 된 뒤 50으로 하락 -> 50%
        assertThat(ReturnSeries.calculateMDD(decimals("0", "0", "100", "50"))).isEqualByComparingTo("50");
    }

    private static List<BigDecimal> decimals(String... values) {
        return Arrays.stream(values).map(BigDecimal::new).toList();
    }
}
