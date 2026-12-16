package org.stockwellness.application.service.portfolio.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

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
import org.stockwellness.domain.portfolio.Portfolio;
import org.stockwellness.domain.portfolio.PortfolioItem;
import org.stockwellness.global.error.ErrorCode;
import org.stockwellness.global.error.exception.GlobalException;

@ExtendWith(MockitoExtension.class)
@DisplayName("PortfolioPerformanceCalculator 단위 테스트")
class PortfolioPerformanceCalculatorTest {

    private static final LocalDate END = LocalDate.of(2026, 12, 15);
    private static final LocalDate START = END.minusMonths(12);

    @InjectMocks
    private PortfolioPerformanceCalculator calculator;

    @Mock
    private SimulationDataProvider simulationDataProvider;

    @Mock
    private BacktestEngine backtestEngine;

    @Test
    @DisplayName("목표 비중이 있는 주식으로 12개월 거치식 성과를 계산한다")
    void calculate_runsLumpSumForWeightedStocks() {
        Portfolio portfolio = portfolio();
        SimulationData data = new SimulationData(Map.of(), Map.of());
        BacktestResult expected = new BacktestResult(List.of(), BigDecimal.ONE, BigDecimal.TEN, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO,
                BigDecimal.ZERO, Map.of(), List.of(), null);
        given(simulationDataProvider.loadData(anyList(), anyList(), eq(START),
                eq(END))).willReturn(data);
        given(backtestEngine.runLumpSum(any(), anyMap(), any(), any(), anyString(), any(), anyBoolean()))
                .willReturn(expected);

        assertThat(calculator.calculate(portfolio, START, END)).isSameAs(expected);
    }

    @Test
    @DisplayName("현금 제외 후 순환소수가 되거나 주식 합계가 100에 근접해도 엔진에 정확히 100%를 전달한다")
    void calculate_preservesExactWeightTotalAfterExcludingCash() {
        given(simulationDataProvider.loadData(anyList(), anyList(), eq(START), eq(END)))
                .willReturn(new SimulationData(Map.of(), Map.of()));
        given(backtestEngine.runLumpSum(any(), anyMap(), any(), any(), anyString(), any(), anyBoolean()))
                .willAnswer(call -> {
                    Map<String, BigDecimal> weights = call.getArgument(1);
                    assertThat(weights.keySet()).containsExactlyInAnyOrder("005930", "000660", "035420");
                    assertThat(weights.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add))
                            .isEqualByComparingTo("100");
                    assertThat(weights.values()).allSatisfy(value ->
                            assertThat(value).isBetween(new BigDecimal("33.3333"), new BigDecimal("33.3334")));
                    return BacktestResult.empty();
                });

        for (BigDecimal stockWeight : List.of(BigDecimal.valueOf(30), new BigDecimal("33.3333"))) {
            Portfolio portfolio = Portfolio.create(1L, "정규화", "");
            BigDecimal cashWeight = BigDecimal.valueOf(100).subtract(stockWeight.multiply(BigDecimal.valueOf(3)));
            portfolio.updateItems(List.of(
                    PortfolioItem.createStock("005930", BigDecimal.ONE, BigDecimal.TEN, "KRW", stockWeight, START),
                    PortfolioItem.createStock("000660", BigDecimal.ONE, BigDecimal.TEN, "KRW", stockWeight, START),
                    PortfolioItem.createStock("035420", BigDecimal.ONE, BigDecimal.TEN, "KRW", stockWeight, START),
                    PortfolioItem.createCash(BigDecimal.TEN, "KRW", cashWeight, START)));

            assertThat(calculator.calculate(portfolio, START, END)).isNotNull();
        }
    }

    @Test
    @DisplayName("시세가 없으면(PRICE_DATA_NOT_FOUND) 0이 아니라 null을 반환한다")
    void calculate_returnsNullWhenPriceDataMissing() {
        given(simulationDataProvider.loadData(anyList(), anyList(), any(), any()))
                .willReturn(new SimulationData(Map.of(), Map.of()));
        given(backtestEngine.runLumpSum(any(), anyMap(), any(), any(), anyString(), any(), anyBoolean()))
                .willThrow(new GlobalException(ErrorCode.PRICE_DATA_NOT_FOUND));

        assertThat(calculator.calculate(portfolio(), START, END)).isNull();
    }

    @Test
    @DisplayName("PRICE_DATA_NOT_FOUND 이외의 오류는 그대로 전파한다")
    void calculate_propagatesOtherErrors() {
        given(simulationDataProvider.loadData(anyList(), anyList(), any(), any()))
                .willThrow(new GlobalException(ErrorCode.INVALID_INPUT_VALUE));

        assertThatThrownBy(() -> calculator.calculate(portfolio(), START, END))
                .isInstanceOf(GlobalException.class);
    }

    @Test
    @DisplayName("목표 비중이 있는 주식이 없으면 시뮬레이션 없이 null을 반환한다")
    void calculate_returnsNullWithoutStockWeights() {
        Portfolio portfolio = Portfolio.create(1L, "현금", "");
        portfolio.updateItems(List.of(PortfolioItem.createCash(BigDecimal.valueOf(100000), "KRW",
                BigDecimal.valueOf(100), LocalDate.now())));

        assertThat(calculator.calculate(portfolio, START, END)).isNull();
        verify(simulationDataProvider, never()).loadData(anyList(), anyList(), any(), any());
    }

    private static Portfolio portfolio() {
        Portfolio portfolio = Portfolio.create(1L, "성과", "");
        portfolio.updateItems(List.of(
                PortfolioItem.createStock("005930", BigDecimal.TEN, BigDecimal.valueOf(50000), "KRW",
                        BigDecimal.valueOf(60), LocalDate.now()),
                PortfolioItem.createStock("000660", BigDecimal.TEN, BigDecimal.valueOf(50000), "KRW",
                        BigDecimal.valueOf(40), LocalDate.now())));
        return portfolio;
    }
}
