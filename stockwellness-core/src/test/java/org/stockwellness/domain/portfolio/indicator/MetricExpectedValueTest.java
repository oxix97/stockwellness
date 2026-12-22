package org.stockwellness.domain.portfolio.indicator;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.stockwellness.domain.portfolio.vo.ReturnSeries;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #369 Sharpe·Beta·Alpha·MDD 지표 계산기의 기댓값·경계값 테스트.
 *
 * <p>단위: 일간 수익률, CAGR, 무위험 수익률, 변동성, MDD는 모두 퍼센트(%) 값이다.
 * 예: 무위험 수익률 3.0 = 연 3%. 운영 경로(PortfolioPerformanceCalculator)는 3.0을 넘긴다.
 */
@DisplayName("지표 계산기 기댓값/경계값 (#369)")
class MetricExpectedValueTest {

    private static final Offset<BigDecimal> TOLERANCE = Offset.offset(new BigDecimal("1e-12"));
    private static final String KOSPI = "KOSPI";
    private static final LocalDate D1 = LocalDate.of(2026, 1, 5);
    private static final LocalDate D2 = LocalDate.of(2026, 1, 6);
    private static final LocalDate D4 = LocalDate.of(2026, 1, 8);

    @Nested
    @DisplayName("Sharpe = (연환산 CAGR - 무위험 수익률) / (일간 모표준편차 × sqrt(252))")
    class Sharpe {

        private final EfficiencyCalculator calculator = new EfficiencyCalculator();

        @Test
        @DisplayName("정상: CAGR 12%, 무위험 3%, 일간 표준편차 1% -> 9 / sqrt(252) = 0.5669467095138409")
        void expectedValue() {
            // 일간 수익률 [1, -1, 1, -1], mean 0, 모분산 = 4/4 = 1, 표준편차 1
            // 연환산 변동성 = 1 × sqrt(252) = 15.874507866387544
            // 초과수익 = 12 - 3 = 9 -> Sharpe = 9 / 15.874507866387544 = 0.5669467095138409
            // 결과 스케일 16, HALF_UP
            BigDecimal sharpe = calculator.calculate(context(series("1", "-1", "1", "-1"), "3.0", "12")).sharpeRatio();

            assertThat(sharpe).isCloseTo(new BigDecimal("0.5669467095138409"), TOLERANCE);
            assertThat(sharpe.scale()).isEqualTo(16);
        }

        @Test
        @DisplayName("정상: portfolioCagr가 없으면 initial/final/years로 CAGR를 계산한다")
        void cagrFallback() {
            // CAGR = (121 / 100)^(1/2) - 1 = 10%. 초과수익 = 10 - 3 = 7
            // Sharpe = 7 / sqrt(252) = 0.4409585518440984
            // pow는 double 연산을 거치므로 허용 오차 1e-10
            IndicatorCalculator.IndicatorContext context = new IndicatorCalculator.IndicatorContext(
                    series("1", "-1", "1", "-1"), List.of(), new BigDecimal("100"), new BigDecimal("121"), 2.0,
                    Map.of(), null, new BigDecimal("3.0"), null);

            assertThat(calculator.calculate(context).sharpeRatio())
                    .isCloseTo(new BigDecimal("0.4409585518440984"), Offset.offset(new BigDecimal("1e-10")));
        }

        @Test
        @DisplayName("정상: 무위험 수익률이 null이면 0%로 보고 CAGR 전체를 초과수익으로 쓴다")
        void nullRiskFreeRate() {
            // 12 / sqrt(252) = 0.7559289460184545
            BigDecimal sharpe = calculator.calculate(context(series("1", "-1", "1", "-1"), null, "12")).sharpeRatio();

            assertThat(sharpe).isCloseTo(new BigDecimal("0.7559289460184545"), TOLERANCE);
        }

        @Test
        @DisplayName("정상: 전 구간 음수 수익률이면 음수 Sharpe를 그대로 반환한다")
        void allNegativeReturns() {
            // 일간 [-1, -3, -1, -3], mean -2, 편차 ±1 -> 표준편차 1
            // CAGR -20, 무위험 3 -> 초과수익 -23 -> Sharpe = -23 / sqrt(252) = -1.448863813202037
            BigDecimal sharpe = calculator.calculate(context(series("-1", "-3", "-1", "-3"), "3.0", "-20")).sharpeRatio();

            assertThat(sharpe).isCloseTo(new BigDecimal("-1.448863813202037"), TOLERANCE);
        }

        @Test
        @DisplayName("경계: 분산 0(분모 0)이면 계산 불가(null)를 반환한다")
        void zeroVolatilityReturnsNull() {
            // 일간 [1, 1, 1] -> 표준편차 0 -> VOLATILITY_THRESHOLD(1e-8) 이하라 계산 불가(null)
            assertThat(calculator.calculate(context(series("1", "1", "1"), "3.0", "12")).sharpeRatio())
                    .isNull();
        }

        @Test
        @DisplayName("경계: 빈 기간·수익률 3개 미만이면 계산 불가(null)를 반환한다")
        void insufficientReturnsReturnNull() {
            assertThat(calculator.calculate(context(series(), "3.0", "12")).sharpeRatio()).isNull();
            assertThat(calculator.calculate(context(series("5"), "3.0", "12")).sharpeRatio()).isNull();
            assertThat(calculator.calculate(context(series("1", "-1"), "3.0", "12")).sharpeRatio()).isNull();
        }
    }

    @Nested
    @DisplayName("MarketCorrelationCalculator: Beta·indexReturn·단순 Alpha")
    class MarketCorrelation {

        private final MarketCorrelationCalculator calculator = new MarketCorrelationCalculator();

        @Test
        @DisplayName("정상: 같은 날짜 4개면 Beta 1.4, indexReturn 1.9898%, Alpha 2.0196%p")
        void expectedValue() {
            // Rp = [2, -1, 3, 0], Rm = [1, -1, 2, 0]  (FinancialMathRiskMetricsTest와 같은 입력)
            // Beta = Cov 1.75 / Var(Rm) 1.25 = 1.4
            // 포트폴리오 누적 = 1.02 × 0.99 × 1.03 × 1.00 - 1 = 0.040094 -> 4.0094%
            // 지수 누적     = 1.01 × 0.99 × 1.02 × 1.00 - 1 = 0.019898 -> 1.9898%
            // Alpha(단순)   = 4.0094 - 1.9898 = 2.0196 %p
            Map<String, MarketCorrelationCalculator.CorrelationMetrics> result = calculator.calculate(
                    context(series("2", "-1", "3", "0"), Map.of(KOSPI, series("1", "-1", "2", "0"))));

            MarketCorrelationCalculator.CorrelationMetrics metrics = result.get(KOSPI);
            assertThat(metrics.beta()).isCloseTo(new BigDecimal("1.4"), TOLERANCE);
            assertThat(metrics.indexReturn()).isCloseTo(new BigDecimal("1.9898"), TOLERANCE);
            assertThat(metrics.alpha()).isCloseTo(new BigDecimal("2.0196"), TOLERANCE);
        }

        @Test
        @DisplayName("경계: 벤치마크 하루 가격 누락이면 공통 날짜(D1, D2, D4)로 Beta 1.5, indexReturn은 남은 날짜로 계산한다")
        void benchmarkMissingDay() {
            // 벤치마크 D3 가격이 없어 수익률이 3개(D1, D2, D4)뿐이다.
            // BacktestEngine은 가격이 null인 날을 건너뛰므로 이 상황이 실제로 생긴다.
            // 날짜 교집합 D1, D2, D4로 Rp=[2,-1,0], Rm=[1,-1,0], Beta = 1.5
            // (Rp 평균 1/3, Rm 평균 0 → Cov = 1, Var(Rm) = 2/3).
            // indexReturn = 1.01 × 0.99 × 1.00 - 1 = -0.0001 -> -0.01%
            // Alpha = 4.0094 - (-0.01) = 4.0194
            Map<LocalDate, BigDecimal> benchmark = new LinkedHashMap<>();
            benchmark.put(D1, new BigDecimal("1"));
            benchmark.put(D2, new BigDecimal("-1"));
            benchmark.put(D4, new BigDecimal("0"));

            MarketCorrelationCalculator.CorrelationMetrics metrics = calculator.calculate(
                    context(series("2", "-1", "3", "0"), Map.of(KOSPI, new ReturnSeries(benchmark)))).get(KOSPI);

            assertThat(metrics.beta()).isCloseTo(new BigDecimal("1.5"), TOLERANCE);
            assertThat(metrics.indexReturn()).isCloseTo(new BigDecimal("-0.01"), TOLERANCE);
            assertThat(metrics.alpha()).isCloseTo(new BigDecimal("4.0194"), TOLERANCE);
        }

        @Test
        @DisplayName("경계: 빈 기간이면 Beta는 계산 불가(null), indexReturn 0, Alpha 0")
        void emptyPeriod() {
            MarketCorrelationCalculator.CorrelationMetrics metrics = calculator.calculate(
                    context(series(), Map.of(KOSPI, series()))).get(KOSPI);

            assertThat(metrics.beta()).isNull();
            assertThat(metrics.indexReturn()).isEqualByComparingTo("0");
            assertThat(metrics.alpha()).isEqualByComparingTo("0");
        }

        @Test
        @DisplayName("경계: 벤치마크 분산 0이면 Beta는 계산 불가(null)다")
        void zeroBenchmarkVariance() {
            MarketCorrelationCalculator.CorrelationMetrics metrics = calculator.calculate(
                    context(series("2", "-1", "3"), Map.of(KOSPI, series("1", "1", "1")))).get(KOSPI);

            assertThat(metrics.beta()).isNull();
        }

        @Test
        @DisplayName("경계: 벤치마크가 없으면 결과 맵이 비어 있다")
        void noBenchmark() {
            assertThat(calculator.calculate(context(series("1", "2"), Map.of()))).isEmpty();
        }
    }

    @Nested
    @DisplayName("RiskCalculator: 포트폴리오 MDD·상대 MDD")
    class Risk {

        private final RiskCalculator calculator = new RiskCalculator();

        @Test
        @DisplayName("정상: 포트폴리오 MDD 50%, 벤치마크 MDD 27.1% -> 상대 MDD 22.9%p")
        void expectedValue() {
            // 포트폴리오 NAV: 100, 120, 90, 130, 65, 100 -> MDD = (130 - 65) / 130 = 50%
            // 벤치마크 수익률 [-10, -10, -10] -> 100, 90, 81, 72.9 -> MDD 27.1%
            // 상대 MDD = 50 - 27.1 = 22.9 (양수 = 시장보다 더 하락)
            RiskCalculator.RiskMetrics metrics = calculator.calculate(new IndicatorCalculator.IndicatorContext(
                    series("1", "-1"), decimals("100", "120", "90", "130", "65", "100"),
                    BigDecimal.ONE, BigDecimal.ONE, 1.0,
                    Map.of(KOSPI, series("-10", "-10", "-10")), KOSPI, BigDecimal.ZERO, BigDecimal.ZERO));

            assertThat(metrics.mdd()).isEqualByComparingTo("50");
            assertThat(metrics.relativeMdd()).isCloseTo(new BigDecimal("22.9"), TOLERANCE);
        }

        @Test
        @DisplayName("경계: 주 벤치마크가 없거나 null이면 상대 MDD는 0, 빈 NAV면 MDD 0")
        void missingBenchmarkOrEmptyValues() {
            RiskCalculator.RiskMetrics noTicker = calculator.calculate(new IndicatorCalculator.IndicatorContext(
                    series(), List.of(), BigDecimal.ONE, BigDecimal.ONE, 1.0,
                    Map.of(KOSPI, series("-10")), null, BigDecimal.ZERO, BigDecimal.ZERO));
            RiskCalculator.RiskMetrics unknownTicker = calculator.calculate(new IndicatorCalculator.IndicatorContext(
                    series(), decimals("100", "50"), BigDecimal.ONE, BigDecimal.ONE, 1.0,
                    Map.of(KOSPI, series("-10")), "SPY", BigDecimal.ZERO, BigDecimal.ZERO));

            assertThat(noTicker.mdd()).isEqualByComparingTo("0");
            assertThat(noTicker.relativeMdd()).isEqualByComparingTo("0");
            assertThat(unknownTicker.mdd()).isEqualByComparingTo("50");
            assertThat(unknownTicker.relativeMdd()).isEqualByComparingTo("0");
        }
    }

    private static IndicatorCalculator.IndicatorContext context(ReturnSeries portfolio, String riskFreeRate, String cagr) {
        return new IndicatorCalculator.IndicatorContext(
                portfolio, List.of(), BigDecimal.ONE, BigDecimal.ONE, 1.0, Map.of(), null,
                riskFreeRate == null ? null : new BigDecimal(riskFreeRate), new BigDecimal(cagr));
    }

    private static IndicatorCalculator.IndicatorContext context(ReturnSeries portfolio, Map<String, ReturnSeries> benchmarks) {
        return new IndicatorCalculator.IndicatorContext(
                portfolio, List.of(), BigDecimal.ONE, BigDecimal.ONE, 1.0, benchmarks, KOSPI,
                BigDecimal.ZERO, BigDecimal.ZERO);
    }

    /** D1부터 연속 날짜(D1..D4, 이후 하루씩)에 수익률(%)을 배치한다. */
    private static ReturnSeries series(String... returns) {
        Map<LocalDate, BigDecimal> map = new LinkedHashMap<>();
        for (int i = 0; i < returns.length; i++) {
            map.put(D1.plusDays(i), new BigDecimal(returns[i]));
        }
        return new ReturnSeries(map);
    }

    private static List<BigDecimal> decimals(String... values) {
        return Arrays.stream(values).map(BigDecimal::new).toList();
    }
}
