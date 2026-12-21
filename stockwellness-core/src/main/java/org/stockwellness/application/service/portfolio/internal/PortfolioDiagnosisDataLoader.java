package org.stockwellness.application.service.portfolio.internal;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.stockwellness.application.port.out.stock.StockPort;
import org.stockwellness.application.port.out.stock.StockPricePort;
import org.stockwellness.domain.portfolio.AssetType;
import org.stockwellness.domain.portfolio.Portfolio;
import org.stockwellness.domain.portfolio.PortfolioItem;
import org.stockwellness.domain.stock.Stock;
import org.stockwellness.domain.stock.price.StockPrice;
import org.stockwellness.global.util.DateUtil;

@Component
@RequiredArgsConstructor
public class PortfolioDiagnosisDataLoader {

    private final StockPort stockPort;
    private final StockPricePort stockPricePort;
    private final PortfolioPerformanceCalculator performanceCalculator;

    public DiagnosisContext load(Portfolio portfolio) {
        List<String> symbols = portfolio.getItems().stream()
                .filter(item -> item.getAssetType() == AssetType.STOCK)
                .map(PortfolioItem::getSymbol)
                .toList();

        Map<String, Stock> stockMap = stockPort.loadStocksByTickers(symbols).stream()
                .collect(Collectors.toMap(Stock::getTicker, stock -> stock));

        Map<String, List<StockPrice>> stockPriceMap = stockPricePort.loadRecentHistoriesBatch(symbols, 5);

        // 최근 12개월(EOD) 성과. 어느 한 종목이라도 최신 EOD 종가가 누락되면 summary와 동일하게 null을 유지한다.
        BacktestResult backtestResult = null;
        if (hasCompleteLatestPrices(symbols, stockPriceMap)) {
            LocalDate endDate = DateUtil.today();
            backtestResult = performanceCalculator.calculate(portfolio, endDate.minusMonths(12), endDate);
        }

        return new DiagnosisContext(portfolio, stockMap, stockPriceMap, backtestResult, Map.of());
    }

    private boolean hasCompleteLatestPrices(List<String> symbols, Map<String, List<StockPrice>> stockPriceMap) {
        LocalDate today = DateUtil.today();
        return symbols.stream().allMatch(symbol ->
                stockPriceMap.getOrDefault(symbol, List.of()).stream()
                        .anyMatch(price -> price != null
                                && price.getClosePrice() != null
                                && (price.getId() == null || price.getId().getBaseDate() == null
                                || !price.getId().getBaseDate().isAfter(today)))
        );
    }
}
