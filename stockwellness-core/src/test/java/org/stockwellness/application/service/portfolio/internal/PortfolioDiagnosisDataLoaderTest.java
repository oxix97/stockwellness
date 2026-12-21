package org.stockwellness.application.service.portfolio.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.BDDMockito.given;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.stockwellness.application.port.out.stock.StockPort;
import org.stockwellness.application.port.out.stock.StockPricePort;
import org.stockwellness.domain.portfolio.Portfolio;
import org.stockwellness.domain.portfolio.PortfolioItem;
import org.stockwellness.global.util.DateUtil;

@ExtendWith(MockitoExtension.class)
@DisplayName("PortfolioDiagnosisDataLoader 단위 테스트")
class PortfolioDiagnosisDataLoaderTest {

    @InjectMocks
    private PortfolioDiagnosisDataLoader dataLoader;

    @Mock
    private StockPort stockPort;

    @Mock
    private StockPricePort stockPricePort;

    @Mock
    private PortfolioPerformanceCalculator performanceCalculator;

    @Test
    @DisplayName("최근 12개월 윈도우의 실제 BacktestResult를 진단 컨텍스트에 채운다")
    void load_populatesTwelveMonthBacktestResult() {
        Portfolio portfolio = portfolio();
        LocalDate end = DateUtil.today();
        BacktestResult backtest = backtestResult();
        stubPorts();
        given(performanceCalculator.calculate(portfolio, end.minusMonths(12), end)).willReturn(backtest);

        DiagnosisContext context = dataLoader.load(portfolio);

        assertThat(context.backtestResult()).isSameAs(backtest);
    }

    @Test
    @DisplayName("성과를 계산할 수 없으면(시세 없음 등) backtestResult는 null이다")
    void load_returnsNullBacktestResult_whenPerformanceCannotBeComputed() {
        Portfolio portfolio = portfolio();
        LocalDate end = DateUtil.today();
        stubPorts();
        given(performanceCalculator.calculate(portfolio, end.minusMonths(12), end)).willReturn(null);

        DiagnosisContext context = dataLoader.load(portfolio);

        assertThat(context.backtestResult()).isNull();
    }

    private void stubPorts() {
        given(stockPort.loadStocksByTickers(anyList())).willReturn(List.of());
        given(stockPricePort.loadRecentHistoriesBatch(anyList(), anyInt())).willReturn(Map.of());
    }

    private static Portfolio portfolio() {
        Portfolio portfolio = Portfolio.create(1L, "진단", "");
        portfolio.updateItems(List.of(
                PortfolioItem.createStock("005930", BigDecimal.TEN, BigDecimal.valueOf(50000), "KRW",
                        BigDecimal.valueOf(100), LocalDate.now())));
        return portfolio;
    }

    private static BacktestResult backtestResult() {
        return new BacktestResult(List.of(), BigDecimal.ONE, BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO,
                Map.of(), List.of(), null);
    }
}
