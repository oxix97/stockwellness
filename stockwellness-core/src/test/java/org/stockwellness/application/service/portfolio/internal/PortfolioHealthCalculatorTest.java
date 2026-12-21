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
    // 안정 점수 = max(0, 100 - int(relativeMdd × 3))   (상한 없음)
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
    @DisplayName("#369 경계: 시장보다 덜 하락(relativeMdd 음수)하면 안정 점수가 100을 넘는다")
    void negativeRelativeMddExceedsHundred() {
        // 결함: 주석은 "0 이하면 100점"이지만 상한이 없어 100 - (-10 × 3) = 130점이 된다.
        // 다른 카테고리는 0~100으로 제한되므로 종합 점수 평균도 왜곡된다.
        BacktestResult backtestResult = mock(BacktestResult.class);
        when(backtestResult.alpha()).thenReturn(BigDecimal.ZERO);
        when(backtestResult.relativeMdd()).thenReturn(BigDecimal.valueOf(-10));
        DiagnosisContext context = new DiagnosisContext(twoEqualStocks(), Map.of(), Map.of(), backtestResult, Map.of());

        CalculatedHealth health = calculator.calculate(context);

        assertThat(health.categories().get(DiagnosisCategory.STABILITY.getKey())).isEqualTo(130);
    }

    @Test
    @DisplayName("#369 경계: 상관계수 0(길이 불일치로 계산 불가 포함)이면 분산 점수에 +10, 0.9면 -10")
    void correlationAdjustment() {
        // 두 종목 50:50, 현금 0 -> HHI = 0.25 + 0.25 = 0.5 -> 100 - int(0.5 × 80) = 60
        // 시장 보너스 0(stockMap 없음), 종목수 보너스 2 × 4 = 8 -> 기본 68
        // 평균 상관 0   (< 0.2) -> +10 -> 78
        // 평균 상관 0.9 (> 0.7) -> -10 -> 58
        // 결함 연관: PortfolioCorrelationCalculator는 길이 불일치에 0을 돌려주므로
        // 데이터 누락도 +10 보너스를 받는다.
        DiagnosisContext uncorrelated = new DiagnosisContext(
                twoEqualStocks(), Map.of(), Map.of(), null, pairMatrix(BigDecimal.ZERO));
        DiagnosisContext correlated = new DiagnosisContext(
                twoEqualStocks(), Map.of(), Map.of(), null, pairMatrix(new BigDecimal("0.9")));

        assertThat(calculator.calculate(uncorrelated).categories().get(DiagnosisCategory.DIVERSIFICATION.getKey()))
                .isEqualTo(78);
        assertThat(calculator.calculate(correlated).categories().get(DiagnosisCategory.DIVERSIFICATION.getKey()))
                .isEqualTo(58);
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

    private static Map<String, Map<String, BigDecimal>> pairMatrix(BigDecimal correlation) {
        return Map.of(
                "A", Map.of("A", BigDecimal.ONE, "B", correlation),
                "B", Map.of("B", BigDecimal.ONE, "A", correlation));
    }
}
