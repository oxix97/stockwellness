package org.stockwellness.application.service.portfolio;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.stockwellness.application.port.in.portfolio.result.PortfolioHealthResult;
import org.stockwellness.application.port.out.portfolio.LoadPortfolioAiPort;
import org.stockwellness.application.port.out.portfolio.PortfolioPort;
import org.stockwellness.application.service.portfolio.internal.BacktestResult;
import org.stockwellness.application.service.portfolio.internal.DiagnosisContext;
import org.stockwellness.application.service.portfolio.internal.PortfolioCorrelationCalculator;
import org.stockwellness.application.service.portfolio.internal.PortfolioDiagnosisDataLoader;
import org.stockwellness.application.service.portfolio.internal.PortfolioHealthCalculator;
import org.stockwellness.domain.portfolio.AssetType;
import org.stockwellness.domain.portfolio.Portfolio;
import org.stockwellness.domain.portfolio.PortfolioItem;
import org.stockwellness.domain.portfolio.diagnosis.type.DiagnosisCategory;
import org.stockwellness.domain.stock.MarketType;
import org.stockwellness.domain.stock.Stock;
import org.stockwellness.domain.stock.price.StockPrice;

/**
 * #371 변경 전후 대표 포트폴리오 health 점수 비교 테스트.
 *
 * <p>진짜 {@link PortfolioCorrelationCalculator}와 {@link PortfolioHealthCalculator}를
 * {@link PortfolioDiagnosisService}로 묶어 실행한다. 저장소·AI 포트는 mock이다.
 *
 * <p>손 계산 근거(공통): HHI = 0.5² + 0.4² = 0.41 → 100 − int(32.8) = 68, 시장 보너스 7(KOSPI 1개),
 * 종목 수 2 × 4 = 8 → 분산 기본값 83. 여기에 상관 보정 ±10을 더한다.
 * 민첩은 현금 10%로 100, 현금은 int(10 × 3.33) = 33, 수익은 int(2.5 × 3 + 70) = 77이다.
 *
 * <p>변경 전(#371 이전, 기준 커밋 e5752c57에서 실행해 확인한 값)
 * <pre>
 * 픽스처 | 종합 | 수익 | 안정 | 분산 | 민첩 | 현금
 * F1     |  83  |  77  | 112  |  93  | 100  |  33
 * F2     |  79  |  77  | 112  |  73  | 100  |  33
 * </pre>
 *
 * <p>변경 후(이 테스트가 단언하는 값)와 근거
 * <pre>
 * 픽스처 | 종합 | 수익 | 안정 | 분산 | 민첩 | 현금 | 근거
 * F1     |  77  |  77  | 100  |  73  | 100  |  33  | 공통 날짜 수익률 상관 1.0000 > 0.7 → −10, 83−10=73. (77+100+73+100+33)/5=76.6→77
 * F2     |  81  |  77  | 100  |  93  | 100  |  33  | 수익률 상관 −1.0000 < 0.2 → +10, 93. (77+100+93+100+33)/5=80.6→81
 * </pre>
 * 안정 112 → 100은 D4(상한 100) 때문이다(relativeMdd −4 → 100 − int(−12) = 112를 100으로 제한).
 */
class PortfolioHealthScoreRegressionTest {

    private static final LocalDate D1 = LocalDate.of(2026, 12, 14);
    private static final LocalDate D2 = LocalDate.of(2026, 12, 15);
    private static final LocalDate D3 = LocalDate.of(2026, 12, 16);
    private static final LocalDate D4 = LocalDate.of(2026, 12, 17);
    private static final LocalDate D5 = LocalDate.of(2026, 12, 18);

    @Test
    @DisplayName("F1: B 종목에 하루 누락이 있어도 공통 날짜 수익률 기준으로 점수를 계산한다")
    void representativePortfolio_benchmarkMissingDay_F1() {
        // A 100, 102, 101, 104, 103 / B D1 50, D2 51, (D3 없음), D4 52, D5 51.5
        Map<String, List<StockPrice>> prices = Map.of(
                "A", descending(price(D1, "100"), price(D2, "102"), price(D3, "101"), price(D4, "104"), price(D5, "103")),
                "B", descending(price(D1, "50"), price(D2, "51"), price(D4, "52"), price(D5, "51.5")));

        PortfolioHealthResult result = diagnose(prices);

        assertScores(result, 77, 77, 100, 73, 100, 33);
    }

    @Test
    @DisplayName("F2: 가격은 같이 오르지만 일간 수익률은 역상관인 두 종목의 점수를 계산한다")
    void representativePortfolio_trendingPricesAntiCorrelatedReturns_F2() {
        // A 수익률 [10, 5, 10, 5], B 수익률 [5, 10, 5, 10]
        Map<String, List<StockPrice>> prices = Map.of(
                "A", descending(price(D1, "100"), price(D2, "110"), price(D3, "115.5"),
                        price(D4, "127.05"), price(D5, "133.4025")),
                "B", descending(price(D1, "100"), price(D2, "105"), price(D3, "115.5"),
                        price(D4, "121.275"), price(D5, "133.4025")));

        PortfolioHealthResult result = diagnose(prices);

        assertScores(result, 81, 77, 100, 93, 100, 33);
    }

    @Test
    @DisplayName("F3: 거래정지(가격 고정) 종목이 섞여도 상관 0 보상으로 분산 점수 +10점을 받지 않는다")
    void representativePortfolio_haltedStockDoesNotReceiveDiversificationBonus() {
        // A 정상 변동, B 5일 모두 종가 50원(수익률 0% 연속 -> 분산 0 -> 상관계수 null)
        // 변경 전(상관계수 0 반환): 분산 83+10=93, 종합 (77+100+93+100+33)/5=81
        // 변경 후(상관계수 null 반환): 분산 83, 종합 (77+100+83+100+33)/5=79
        Map<String, List<StockPrice>> prices = Map.of(
                "A", descending(price(D1, "100"), price(D2, "102"), price(D3, "101"), price(D4, "104"), price(D5, "103")),
                "B", descending(price(D1, "50"), price(D2, "50"), price(D3, "50"), price(D4, "50"), price(D5, "50")));

        PortfolioHealthResult result = diagnose(prices);

        assertScores(result, 79, 77, 100, 83, 100, 33);
    }

    private static void assertScores(
            PortfolioHealthResult result, int overall, int ret, int stability, int diversification, int agility, int cash) {
        assertThat(result.overallScore()).as("overall").isEqualTo(overall);
        Map<String, Integer> categories = result.categories();
        assertThat(categories.get(DiagnosisCategory.RETURN.getKey())).as("return").isEqualTo(ret);
        assertThat(categories.get(DiagnosisCategory.STABILITY.getKey())).as("stability").isEqualTo(stability);
        assertThat(categories.get(DiagnosisCategory.DIVERSIFICATION.getKey())).as("diversification").isEqualTo(diversification);
        assertThat(categories.get(DiagnosisCategory.AGILITY.getKey())).as("agility").isEqualTo(agility);
        assertThat(categories.get(DiagnosisCategory.CASH.getKey())).as("cash").isEqualTo(cash);
    }

    private PortfolioHealthResult diagnose(Map<String, List<StockPrice>> stockPriceMap) {
        PortfolioPort portfolioPort = mock(PortfolioPort.class);
        PortfolioDiagnosisDataLoader dataLoader = mock(PortfolioDiagnosisDataLoader.class);
        LoadPortfolioAiPort loadPortfolioAiPort = mock(LoadPortfolioAiPort.class);
        PortfolioDiagnosisService service = new PortfolioDiagnosisService(
                portfolioPort, dataLoader, new PortfolioHealthCalculator(), loadPortfolioAiPort,
                new PortfolioCorrelationCalculator());

        Portfolio portfolio = portfolio();
        Stock kospi = mock(Stock.class);
        given(kospi.getMarketType()).willReturn(MarketType.KOSPI);
        Map<String, Stock> stockMap = Map.of("A", kospi, "B", kospi);

        BacktestResult backtest = mock(BacktestResult.class);
        given(backtest.alpha()).willReturn(new BigDecimal("2.5"));
        given(backtest.relativeMdd()).willReturn(new BigDecimal("-4"));

        given(portfolioPort.loadPortfolio(1L, 1L)).willReturn(Optional.of(portfolio));
        given(dataLoader.load(portfolio))
                .willReturn(new DiagnosisContext(portfolio, stockMap, stockPriceMap, backtest, Map.of()));

        return service.diagnosePortfolio(1L, 1L);
    }

    private static Portfolio portfolio() {
        Portfolio portfolio = mock(Portfolio.class);
        PortfolioItem a = item("A", AssetType.STOCK, 500_000);
        PortfolioItem b = item("B", AssetType.STOCK, 400_000);
        PortfolioItem cash = item("CASH", AssetType.CASH, 100_000);
        given(portfolio.getItems()).willReturn(List.of(a, b, cash));
        given(portfolio.calculateTotalPurchaseAmount()).willReturn(BigDecimal.valueOf(1_000_000));
        return portfolio;
    }

    private static PortfolioItem item(String symbol, AssetType type, long amount) {
        PortfolioItem item = mock(PortfolioItem.class);
        given(item.getSymbol()).willReturn(symbol);
        given(item.getAssetType()).willReturn(type);
        given(item.calculatePurchaseAmount()).willReturn(BigDecimal.valueOf(amount));
        return item;
    }

    private static StockPrice price(LocalDate date, String close) {
        BigDecimal c = new BigDecimal(close);
        return StockPrice.of(mock(Stock.class), date, c, c, c, c, c, null, 100L, null, null);
    }

    /** 운영 입력(StockPriceReadAdapter.recent)과 같이 최신일 우선(DESC)으로 만든다. */
    private static List<StockPrice> descending(StockPrice... ascending) {
        List<StockPrice> list = new ArrayList<>(List.of(ascending));
        java.util.Collections.reverse(list);
        return list;
    }
}
