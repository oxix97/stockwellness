package org.stockwellness.domain.portfolio.vo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * #371 날짜 기준 수익률 변환({@code fromClosePrices})과 공통 날짜 정렬({@code alignWith}, {@code betaAgainst}) 테스트.
 *
 * <p>일간 수익률 정의: r_t = (P_t − P_prev) / P_prev × 100 (단위 %). 종가가 null이거나 0 이하인
 * 관측치는 없는 날짜로 본다.
 */
@DisplayName("ReturnSeries 날짜 정렬·수익률 변환 (#371)")
class ReturnSeriesAlignmentTest {

    private static final LocalDate D1 = LocalDate.of(2026, 1, 5);
    private static final LocalDate D2 = D1.plusDays(1);
    private static final LocalDate D3 = D1.plusDays(2);
    private static final LocalDate D4 = D1.plusDays(3);
    private static final LocalDate D5 = D1.plusDays(4);

    @Test
    @DisplayName("종가를 일간 수익률(%)로 바꾼다: 110/100-1=+10%, 99/110-1=-10%")
    void fromClosePrices_dailyReturnPercent() {
        ReturnSeries series = ReturnSeries.fromClosePrices(Map.of(
                D1, new BigDecimal("100"), D2, new BigDecimal("110"), D3, new BigDecimal("99")));

        assertThat(series.dailyReturns()).containsOnlyKeys(D2, D3);
        assertThat(series.dailyReturns().get(D2)).isEqualByComparingTo("10");
        assertThat(series.dailyReturns().get(D3)).isEqualByComparingTo("-10");
    }

    @Test
    @DisplayName("null·0 이하 종가는 없는 날짜로 보고 앞뒤 유효 관측치로 수익률을 만든다")
    void fromClosePrices_skipsNullAndNonPositivePrices() {
        Map<LocalDate, BigDecimal> closes = new HashMap<>();
        closes.put(D1, new BigDecimal("100"));
        closes.put(D2, null);
        closes.put(D3, BigDecimal.ZERO);
        closes.put(D4, new BigDecimal("110"));

        ReturnSeries series = ReturnSeries.fromClosePrices(closes);

        // d2, d3는 없는 날로 보고 d1 → d4 구간 수익률을 d4에 둔다.
        assertThat(series.dailyReturns()).containsOnlyKeys(D4);
        assertThat(series.dailyReturns().get(D4)).isEqualByComparingTo("10");
    }

    @Test
    @DisplayName("null·빈 입력·관측치 1개는 빈 시계열이다")
    void fromClosePrices_nullEmptyOrSingleIsEmpty() {
        assertThat(ReturnSeries.fromClosePrices(null).isEmpty()).isTrue();
        assertThat(ReturnSeries.fromClosePrices(Map.of()).isEmpty()).isTrue();
        assertThat(ReturnSeries.fromClosePrices(Map.of(D1, new BigDecimal("100"))).isEmpty()).isTrue();
    }

    @Test
    @DisplayName("공통 날짜만 오름차순으로 짝짓는다")
    void alignWith_keepsOnlyCommonDatesInOrder() {
        ReturnSeries portfolio = series(Map.of(D1, "2", D2, "-1", D3, "3", D4, "0"));
        ReturnSeries benchmark = series(Map.of(D1, "1", D2, "-1", D4, "0", D5, "2"));

        ReturnSeries.AlignedReturns aligned = portfolio.alignWith(benchmark);

        assertThat(aligned.dates()).containsExactly(D1, D2, D4);
        assertThat(aligned.base()).usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("2"), new BigDecimal("-1"), new BigDecimal("0"));
        assertThat(aligned.other()).usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("1"), new BigDecimal("-1"), new BigDecimal("0"));
    }

    @Test
    @DisplayName("Beta는 인덱스가 아니라 날짜로 짝지어 계산한다")
    void betaAgainst_pairsByDateNotByIndex() {
        // 공통 d1, d2, d4: Rp = [2, -1, 0] (평균 1/3, 편차 [5/3, -4/3, -1/3]),
        //                  Rm = [1, -1, 0] (평균 0, 편차 [1, -1, 0])
        // Cov = (5/3 + 4/3 + 0) / 3 = 1, Var(Rm) = 2/3 → Beta = 1.5
        // 인덱스로 짝지었다면 Rp [2,-1,3,0] vs Rm [1,-1,0,2]에서 Cov 0.25 / Var 1.25 = 0.2였다.
        ReturnSeries portfolio = series(Map.of(D1, "2", D2, "-1", D3, "3", D4, "0"));
        ReturnSeries benchmark = series(Map.of(D1, "1", D2, "-1", D4, "0", D5, "2"));

        assertThat(portfolio.betaAgainst(benchmark)).isCloseTo(new BigDecimal("1.5"), within(new BigDecimal("1e-12")));
    }

    @Test
    @DisplayName("공통 날짜가 2일뿐이면 Beta는 계산 불가(null)다")
    void betaAgainst_insufficientOverlapReturnsNull() {
        ReturnSeries portfolio = series(Map.of(D1, "2", D2, "-1", D3, "3"));
        ReturnSeries benchmark = series(Map.of(D2, "1", D3, "2", D5, "0"));

        assertThat(portfolio.betaAgainst(benchmark)).isNull();
    }

    @Test
    @DisplayName("벤치마크가 null이면 Beta는 계산 불가(null)다")
    void betaAgainst_nullBenchmarkReturnsNull() {
        ReturnSeries portfolio = series(Map.of(D1, "2", D2, "-1", D3, "3"));

        assertThat(portfolio.betaAgainst(null)).isNull();
    }

    private static ReturnSeries series(Map<LocalDate, String> returns) {
        Map<LocalDate, BigDecimal> map = new TreeMap<>();
        returns.forEach((date, value) -> map.put(date, new BigDecimal(value)));
        return new ReturnSeries(map);
    }
}
