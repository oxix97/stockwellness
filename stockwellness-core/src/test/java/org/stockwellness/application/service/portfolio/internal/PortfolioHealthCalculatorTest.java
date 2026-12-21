package org.stockwellness.application.service.portfolio.internal;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.stockwellness.domain.portfolio.AssetType;
import org.stockwellness.domain.portfolio.Portfolio;
import org.stockwellness.domain.portfolio.PortfolioItem;
import org.stockwellness.domain.portfolio.diagnosis.type.DiagnosisCategory;
import org.stockwellness.domain.stock.MarketType;
import org.stockwellness.domain.stock.Stock;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PortfolioHealthCalculatorTest {

    private PortfolioHealthCalculator calculator;

    @BeforeEach
    void setUp() {
        calculator = new PortfolioHealthCalculator();
    }

    @Test
    @DisplayName("포트폴리오 구성에 따라 5대 차원 점수가 정확히 산출되어야 한다")
    void calculateHealthScores() {
        // given: 분산이 잘 된 가상의 포트폴리오 구성
        Portfolio portfolio = mock(Portfolio.class);
        Stock stock1 = mock(Stock.class);
        Stock stock2 = mock(Stock.class);
        
        PortfolioItem item1 = mock(PortfolioItem.class);
        PortfolioItem item2 = mock(PortfolioItem.class);
        PortfolioItem cashItem = mock(PortfolioItem.class);

        when(item1.getSymbol()).thenReturn("005930");
        when(item1.getAssetType()).thenReturn(AssetType.STOCK);
        when(item1.calculatePurchaseAmount()).thenReturn(BigDecimal.valueOf(400000));
        
        when(item2.getSymbol()).thenReturn("AAPL");
        when(item2.getAssetType()).thenReturn(AssetType.STOCK);
        when(item2.calculatePurchaseAmount()).thenReturn(BigDecimal.valueOf(400000));
        
        when(cashItem.getAssetType()).thenReturn(AssetType.CASH);
        when(cashItem.calculatePurchaseAmount()).thenReturn(BigDecimal.valueOf(200000));

        when(portfolio.getItems()).thenReturn(List.of(item1, item2, cashItem));
        when(portfolio.calculateTotalPurchaseAmount()).thenReturn(BigDecimal.valueOf(1000000));

        Map<String, Stock> stockMap = new HashMap<>();
        when(stock1.getMarketType()).thenReturn(MarketType.KOSPI);
        when(stock2.getMarketType()).thenReturn(MarketType.NASDAQ);
        stockMap.put("005930", stock1);
        stockMap.put("AAPL", stock2);

        // 추가 컨텍스트 (백테스트 결과 등 정밀화에 필요한 데이터)
        BacktestResult backtestResult = mock(BacktestResult.class);
        when(backtestResult.alpha()).thenReturn(BigDecimal.valueOf(5.0)); // 5% 초과수익
        when(backtestResult.relativeMdd()).thenReturn(BigDecimal.valueOf(2.0)); // 2%p 더 하락
        
        DiagnosisContext context = new DiagnosisContext(portfolio, stockMap, Collections.emptyMap(), backtestResult, Collections.emptyMap());

        // when
        CalculatedHealth health = calculator.calculate(context);

        // then: 점수들이 0~100 사이여야 함
        assertThat(health.categories().get(DiagnosisCategory.RETURN.getKey())).isBetween(0, 100);
        assertThat(health.categories().get(DiagnosisCategory.STABILITY.getKey())).isBetween(0, 100);
        assertThat(health.categories().get(DiagnosisCategory.DIVERSIFICATION.getKey())).isBetween(0, 100);
        assertThat(health.categories().get(DiagnosisCategory.AGILITY.getKey())).isBetween(0, 100);
        assertThat(health.categories().get(DiagnosisCategory.CASH.getKey())).isBetween(0, 100);
        
        // 특정 값 검증 (Alpha 5% -> 5*3 + 70 = 85점)
        assertThat(health.categories().get(DiagnosisCategory.RETURN.getKey())).isEqualTo(85);
    }

    // ---- #369 지표 소비 경계값 ----
    // 수익 점수 = clamp(0..100, int(alpha × 3 + 70))
    // 안정 점수 = min(100, max(0, 100 - int(relativeMdd × 3)))
    // 분산 점수 = min(100, (100 - int(HHI × 80)) + 시장보너스 + min(5, 종목수) × 4 + 상관보정)

    @Test
    @DisplayName("#369 경계: 백테스트 결과가 없으면 alpha·relativeMdd를 0으로 보고 수익 70, 안정 100")
    void nullBacktestUsesZeroMetrics() {
        DiagnosisContext context = new DiagnosisContext(twoEqualStocks(), Map.of(), Map.of(), null, Map.of());

        CalculatedHealth health = calculator.calculate(context);

        assertThat(health.categories().get(DiagnosisCategory.RETURN.getKey())).isEqualTo(70);
        assertThat(health.categories().get(DiagnosisCategory.STABILITY.getKey())).isEqualTo(100);
    }

    @Test
    @DisplayName("#369 경계: 시장보다 덜 하락(relativeMdd 음수)해도 안정 점수는 100으로 제한된다")
    void negativeRelativeMddCapsAtHundred() {
        // 100 - (-10 × 3) = 130을 100으로 제한한다. 다른 카테고리처럼 0~100을 지켜 종합 평균이 왜곡되지 않는다.
        BacktestResult backtestResult = mock(BacktestResult.class);
        when(backtestResult.alpha()).thenReturn(BigDecimal.ZERO);
        when(backtestResult.relativeMdd()).thenReturn(BigDecimal.valueOf(-10));
        DiagnosisContext context = new DiagnosisContext(twoEqualStocks(), Map.of(), Map.of(), backtestResult, Map.of());

        CalculatedHealth health = calculator.calculate(context);

        assertThat(health.categories().get(DiagnosisCategory.STABILITY.getKey())).isEqualTo(100);
    }

    @Test
    @DisplayName("#371 경계: 안정 점수는 0~100 범위를 벗어나지 않는다")
    void stabilityScoreStaysWithinBounds() {
        // relativeMdd 40 → 100 - 120 = -20 → 0
        assertThat(stabilityFor(BigDecimal.valueOf(40))).isEqualTo(0);
        // relativeMdd -0.5 → 100 - int(-1.5) = 100 - (-1) = 101 → 100
        assertThat(stabilityFor(new BigDecimal("-0.5"))).isEqualTo(100);
    }

    @Test
    @DisplayName("#369 경계: 평균 상관 0이면 분산 점수에 +10, 0.9면 -10")
    void correlationAdjustment() {
        // 두 종목 50:50, 현금 0 -> HHI = 0.25 + 0.25 = 0.5 -> 100 - int(0.5 × 80) = 60
        // 시장 보너스 0(stockMap 없음), 종목수 보너스 2 × 4 = 8 -> 기본 68
        // 평균 상관 0   (< 0.2) -> +10 -> 78
        // 평균 상관 0.9 (> 0.7) -> -10 -> 58
        // 상관 0은 이제 실제로 계산된 무상관이라는 뜻이다. 계산 불가는 0이 아니라 null이다.
        DiagnosisContext uncorrelated = new DiagnosisContext(
                twoEqualStocks(), Map.of(), Map.of(), null, pairMatrix(BigDecimal.ZERO));
        DiagnosisContext correlated = new DiagnosisContext(
                twoEqualStocks(), Map.of(), Map.of(), null, pairMatrix(new BigDecimal("0.9")));

        assertThat(calculator.calculate(uncorrelated).categories().get(DiagnosisCategory.DIVERSIFICATION.getKey()))
                .isEqualTo(78);
        assertThat(calculator.calculate(correlated).categories().get(DiagnosisCategory.DIVERSIFICATION.getKey()))
                .isEqualTo(58);
    }

    @Test
    @DisplayName("#371 경계: 모든 쌍이 계산 불가(null)이면 상관 보정은 0이다")
    void correlationAdjustment_allPairsUncomputable_noAdjustment() {
        // 계산 가능한 쌍이 0개면 가점도 감점도 없다 -> 기본 68 + 0
        Map<String, Map<String, BigDecimal>> matrix = matrixOf(
                cell("A", "A", BigDecimal.ONE), cell("A", "B", null),
                cell("B", "A", null), cell("B", "B", BigDecimal.ONE));
        DiagnosisContext context = new DiagnosisContext(twoEqualStocks(), Map.of(), Map.of(), null, matrix);

        assertThat(calculator.calculate(context).categories().get(DiagnosisCategory.DIVERSIFICATION.getKey()))
                .isEqualTo(68);
    }

    @Test
    @DisplayName("#371 경계: 계산 불가(null) 쌍은 평균에서 제외하고 계산 가능한 쌍으로 보정한다")
    void correlationAdjustment_skipsUncomputablePairs() {
        // A-B 0.9, A-C·B-C null -> null을 빼면 평균 0.9 > 0.7 -> -10, 68 - 10 = 58
        // 조정 계산은 행렬만 보므로 C가 포트폴리오에 없어도 된다.
        Map<String, Map<String, BigDecimal>> matrix = matrixOf(
                cell("A", "A", BigDecimal.ONE), cell("A", "B", new BigDecimal("0.9")), cell("A", "C", null),
                cell("B", "A", new BigDecimal("0.9")), cell("B", "B", BigDecimal.ONE), cell("B", "C", null),
                cell("C", "A", null), cell("C", "B", null), cell("C", "C", BigDecimal.ONE));
        DiagnosisContext context = new DiagnosisContext(twoEqualStocks(), Map.of(), Map.of(), null, matrix);

        assertThat(calculator.calculate(context).categories().get(DiagnosisCategory.DIVERSIFICATION.getKey()))
                .isEqualTo(58);
    }

    @Test
    @DisplayName("#371 Beta 계산 불가(null)는 health 점수에 영향이 없다")
    void betaIsNotUsedByHealthScore() {
        // 수익 점수는 alpha, 안정 점수는 relativeMdd 기반이다. PortfolioHealthResult에도 beta가 없다.
        // BacktestResult.beta가 null이어도 점수가 같다.
        BacktestResult withBeta = new BacktestResult(
                List.of(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, new BigDecimal("2.5"), BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO,
                Map.of(), List.of(), null);
        BacktestResult withoutBeta = new BacktestResult(
                List.of(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, new BigDecimal("2.5"), null, BigDecimal.ZERO, BigDecimal.ZERO,
                Map.of(), List.of(), null);

        CalculatedHealth a = calculator.calculate(
                new DiagnosisContext(twoEqualStocks(), Map.of(), Map.of(), withBeta, Map.of()));
        CalculatedHealth b = calculator.calculate(
                new DiagnosisContext(twoEqualStocks(), Map.of(), Map.of(), withoutBeta, Map.of()));

        assertThat(b.categories()).isEqualTo(a.categories());
        assertThat(b.overallScore()).isEqualTo(a.overallScore());
    }

    private int stabilityFor(BigDecimal relativeMdd) {
        BacktestResult backtestResult = mock(BacktestResult.class);
        when(backtestResult.alpha()).thenReturn(BigDecimal.ZERO);
        when(backtestResult.relativeMdd()).thenReturn(relativeMdd);
        DiagnosisContext context = new DiagnosisContext(twoEqualStocks(), Map.of(), Map.of(), backtestResult, Map.of());
        return calculator.calculate(context).categories().get(DiagnosisCategory.STABILITY.getKey());
    }

    private static Portfolio twoEqualStocks() {
        Portfolio portfolio = mock(Portfolio.class);
        PortfolioItem a = mock(PortfolioItem.class);
        PortfolioItem b = mock(PortfolioItem.class);
        when(a.getSymbol()).thenReturn("A");
        when(a.getAssetType()).thenReturn(AssetType.STOCK);
        when(a.calculatePurchaseAmount()).thenReturn(BigDecimal.valueOf(500000));
        when(b.getSymbol()).thenReturn("B");
        when(b.getAssetType()).thenReturn(AssetType.STOCK);
        when(b.calculatePurchaseAmount()).thenReturn(BigDecimal.valueOf(500000));
        when(portfolio.getItems()).thenReturn(List.of(a, b));
        when(portfolio.calculateTotalPurchaseAmount()).thenReturn(BigDecimal.valueOf(1000000));
        return portfolio;
    }

    private record Cell(String row, String col, BigDecimal value) {}

    private static Cell cell(String row, String col, BigDecimal value) {
        return new Cell(row, col, value);
    }

    /** null 셀을 넣을 수 있도록 HashMap으로 행렬을 만든다(Map.of는 null을 허용하지 않는다). */
    private static Map<String, Map<String, BigDecimal>> matrixOf(Cell... cells) {
        Map<String, Map<String, BigDecimal>> matrix = new HashMap<>();
        for (Cell cell : cells) {
            matrix.computeIfAbsent(cell.row(), k -> new HashMap<>()).put(cell.col(), cell.value());
        }
        return matrix;
    }

    private static Map<String, Map<String, BigDecimal>> pairMatrix(BigDecimal correlation) {
        return Map.of(
                "A", Map.of("A", BigDecimal.ONE, "B", correlation),
                "B", Map.of("B", BigDecimal.ONE, "A", correlation));
    }
}
