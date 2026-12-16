package org.stockwellness.application.service.portfolio.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.stockwellness.domain.portfolio.AssetType;
import org.stockwellness.domain.portfolio.Portfolio;
import org.stockwellness.domain.portfolio.PortfolioItem;
import org.stockwellness.domain.portfolio.RebalancingPeriod;
import org.stockwellness.domain.stock.BenchmarkType;
import org.stockwellness.global.error.ErrorCode;
import org.stockwellness.global.error.exception.GlobalException;

/**
 * 포트폴리오 기간 성과(거치식, EOD 종가 기준)를 계산하는 공용 컴포넌트입니다.
 * 분석 요약({@code /analysis/summary})과 진단({@code /health})이 동일한 윈도우 성과 지표를 사용하도록 보장합니다.
 *
 * <p>계산할 수 없는 경우(매입금액 0 이하, 목표 비중이 있는 주식 없음, 시세 없음)에는
 * 0으로 대체하지 않고 {@code null}을 반환합니다.
 */
@Component
@RequiredArgsConstructor
public class PortfolioPerformanceCalculator {

    private static final BigDecimal RISK_FREE_RATE = BigDecimal.valueOf(3.0);

    private final SimulationDataProvider simulationDataProvider;
    private final BacktestEngine backtestEngine;

    public BacktestResult calculate(Portfolio portfolio, LocalDate startDate, LocalDate endDate) {
        BigDecimal totalPurchaseAmount = portfolio.calculateTotalPurchaseAmount();
        if (totalPurchaseAmount.compareTo(BigDecimal.ZERO) <= 0) {
            return null;
        }

        List<PortfolioItem> stockItems = portfolio.getItems().stream()
                .filter(item -> item.getAssetType() == AssetType.STOCK)
                .filter(item -> item.getTargetWeight() != null && item.getTargetWeight().compareTo(BigDecimal.ZERO) > 0)
                .toList();
        if (stockItems.isEmpty()) {
            return null;
        }

        Map<String, BigDecimal> weights = normalizeWeights(stockItems.stream()
                .collect(Collectors.toMap(
                        PortfolioItem::getSymbol,
                        PortfolioItem::getTargetWeight,
                        BigDecimal::add,
                        LinkedHashMap::new
                )));
        BigDecimal totalWeight = weights.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        if (totalWeight.compareTo(BigDecimal.ZERO) <= 0) {
            return null;
        }

        List<String> symbols = new ArrayList<>(weights.keySet());
        List<String> benchmarkTickers = BenchmarkType.defaultSimulationBenchmarkTickers();
        try {
            SimulationData data = simulationDataProvider.loadData(symbols, benchmarkTickers, startDate, endDate);
            return backtestEngine.runLumpSum(
                    data,
                    weights,
                    totalPurchaseAmount,
                    RebalancingPeriod.NONE,
                    benchmarkTickers.getFirst(),
                    RISK_FREE_RATE,
                    false
            );
        } catch (GlobalException exception) {
            if (exception.getErrorCode() == ErrorCode.PRICE_DATA_NOT_FOUND) {
                return null;
            }
            throw exception;
        }
    }

    /**
     * 가중치 합계가 100%가 아니면 상대 비율을 유지하며 합이 100%가 되도록 정규화합니다.
     */
    private Map<String, BigDecimal> normalizeWeights(Map<String, BigDecimal> weights) {
        BigDecimal totalWeight = weights.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal hundred = BigDecimal.valueOf(100);
        if (totalWeight.signum() == 0 || totalWeight.compareTo(hundred) == 0) {
            return weights;
        }

        Map<String, BigDecimal> normalized = new LinkedHashMap<>();
        BigDecimal allocated = BigDecimal.ZERO;
        for (Map.Entry<String, BigDecimal> entry : weights.entrySet()) {
            BigDecimal percentage = entry.getValue().multiply(hundred).divide(totalWeight, 8, RoundingMode.HALF_UP);
            normalized.put(entry.getKey(), percentage);
            allocated = allocated.add(percentage);
        }
        // 엔진은 합계 오차를 0.000001%p까지만 허용한다. 반올림 잔차는 최대 비중에 배분한다.
        String largest = weights.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow().getKey();
        normalized.merge(largest, hundred.subtract(allocated), BigDecimal::add);
        return normalized;
    }
}
