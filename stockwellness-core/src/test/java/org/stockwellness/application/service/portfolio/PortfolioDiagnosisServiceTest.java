package org.stockwellness.application.service.portfolio;

import org.springframework.test.util.ReflectionTestUtils;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.stockwellness.application.port.in.portfolio.result.PortfolioAiResult;
import org.stockwellness.application.port.in.portfolio.result.PortfolioHealthResult;
import org.stockwellness.application.port.out.portfolio.LoadPortfolioAiPort;
import org.stockwellness.application.port.out.portfolio.PortfolioAiContext;
import org.stockwellness.application.port.out.portfolio.PortfolioPort;
import org.stockwellness.application.service.portfolio.internal.*;
import org.stockwellness.domain.portfolio.Portfolio;
import org.stockwellness.domain.portfolio.diagnosis.type.DiagnosisCategory;
import org.stockwellness.domain.portfolio.exception.PortfolioAccessDeniedException;
import org.stockwellness.domain.portfolio.exception.PortfolioNotFoundException;
import org.stockwellness.domain.stock.price.StockPrice;
import org.stockwellness.fixture.PortfolioFixture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class PortfolioDiagnosisServiceTest {

    @InjectMocks
    private PortfolioDiagnosisService portfolioDiagnosisService;

    @Mock
    private PortfolioPort portfolioPort;

    @Mock
    private PortfolioDiagnosisDataLoader dataLoader;

    @Mock
    private PortfolioHealthCalculator healthCalculator;

    @Mock
    private LoadPortfolioAiPort loadPortfolioAiPort;

    @Mock
    private PortfolioCorrelationCalculator correlationCalculator;

    @Test
    @DisplayName("성공: 포트폴리오 진단 프로세스가 정상적으로 오케스트레이션 된다")
    void diagnose_success() {
        // Given
        Long portfolioId = 1L;
        Long memberId = 1L;
        Portfolio portfolio = Portfolio.create(memberId, "My Portfolio", "Description");
        
        given(portfolioPort.loadPortfolio(portfolioId, memberId)).willReturn(Optional.of(portfolio));
        
        DiagnosisContext diagnosisContext = new DiagnosisContext(portfolio, Map.of(), Map.of(), null, Map.of());
        given(dataLoader.load(portfolio)).willReturn(diagnosisContext);
        given(correlationCalculator.calculateMatrix(any())).willReturn(Map.of());

        Map<String, Integer> categories = new HashMap<>();
        categories.put(DiagnosisCategory.STABILITY.getKey(), 80);
        categories.put(DiagnosisCategory.RETURN.getKey(), 70);
        categories.put(DiagnosisCategory.AGILITY.getKey(), 90);
        categories.put(DiagnosisCategory.DIVERSIFICATION.getKey(), 85);
        categories.put(DiagnosisCategory.CASH.getKey(), 60);
        
        CalculatedHealth calculatedHealth = new CalculatedHealth(77, categories, List.of());
        given(healthCalculator.calculate(any(DiagnosisContext.class))).willReturn(calculatedHealth);

        ReflectionTestUtils.setField(portfolioDiagnosisService, "aiEnabled", true);
        given(loadPortfolioAiPort.generatePortfolioInsight(any(PortfolioAiContext.class)))
                .willReturn(new PortfolioAiResult("Summary", "Insight", List.of("Step 1")));

        // When
        PortfolioHealthResult result = portfolioDiagnosisService.diagnosePortfolio(memberId, portfolioId);

        // Then
        assertThat(result.overallScore()).isEqualTo(77);
        assertThat(result.categories().get(DiagnosisCategory.STABILITY.getKey())).isEqualTo(80);
        assertThat(result.summary()).isEqualTo("Summary");
    }

    @Test
    @DisplayName("AI 인사이트 생성이 실패해도 fallback 진단 결과를 반환한다")
    void diagnose_returnsFallback_whenAiInsightFails() {
        Long portfolioId = 1L;
        Long memberId = 1L;
        Portfolio portfolio = Portfolio.create(memberId, "My Portfolio", "Description");

        given(portfolioPort.loadPortfolio(portfolioId, memberId)).willReturn(Optional.of(portfolio));

        DiagnosisContext diagnosisContext = new DiagnosisContext(portfolio, Map.of(), Map.of(), null, Map.of());
        given(dataLoader.load(portfolio)).willReturn(diagnosisContext);
        given(correlationCalculator.calculateMatrix(any())).willReturn(Map.of());

        Map<String, Integer> categories = new HashMap<>();
        categories.put(DiagnosisCategory.STABILITY.getKey(), 80);
        CalculatedHealth calculatedHealth = new CalculatedHealth(77, categories, List.of());
        given(healthCalculator.calculate(any(DiagnosisContext.class))).willReturn(calculatedHealth);
        ReflectionTestUtils.setField(portfolioDiagnosisService, "aiEnabled", true);
        given(loadPortfolioAiPort.generatePortfolioInsight(any(PortfolioAiContext.class)))
                .willThrow(new IllegalStateException("AI down"));

        PortfolioHealthResult result = portfolioDiagnosisService.diagnosePortfolio(memberId, portfolioId);

        assertThat(result.overallScore()).isEqualTo(77);
        assertThat(result.summary()).isEqualTo("진단 일시 장애");
        assertThat(result.insight()).contains("AI 인사이트를 생성하는 중 오류");
    }

    @Test
    @DisplayName("백테스트 결과가 없으면 mdd/relativeMdd/sharpeRatio/alpha는 0이 아니라 null이다")
    void diagnose_returnsNullMetrics_whenBacktestResultIsAbsent() {
        Long portfolioId = 1L;
        Long memberId = 1L;
        Portfolio portfolio = Portfolio.create(memberId, "My Portfolio", "Description");
        stubDiagnosis(portfolio, memberId, portfolioId, null);

        PortfolioHealthResult result = portfolioDiagnosisService.diagnosePortfolio(memberId, portfolioId);

        assertThat(result.mdd()).isNull();
        assertThat(result.relativeMdd()).isNull();
        assertThat(result.sharpeRatio()).isNull();
        assertThat(result.alpha()).isNull();
    }

    @Test
    @DisplayName("백테스트 결과가 있으면 mdd/relativeMdd/sharpeRatio/alpha를 그대로 반환한다")
    void diagnose_returnsBacktestMetrics_whenBacktestResultIsPresent() {
        Long portfolioId = 1L;
        Long memberId = 1L;
        Portfolio portfolio = Portfolio.create(memberId, "My Portfolio", "Description");
        BacktestResult backtest = new BacktestResult(
                List.of(), new BigDecimal("15.5"), new BigDecimal("58.4196"), new BigDecimal("-3.1"),
                new BigDecimal("1.25"), new BigDecimal("20"), new BigDecimal("8.4"), new BigDecimal("50.0339"),
                new BigDecimal("1.0"), BigDecimal.ZERO, BigDecimal.ZERO, Map.of(), List.of(), null);
        stubDiagnosis(portfolio, memberId, portfolioId, backtest);

        PortfolioHealthResult result = portfolioDiagnosisService.diagnosePortfolio(memberId, portfolioId);

        assertThat(result.overallScore()).isEqualTo(77);
        assertThat(result.summary()).isEqualTo(PortfolioAiResult.unavailable().summary());
        org.mockito.Mockito.verifyNoInteractions(loadPortfolioAiPort);
        assertThat(result.mdd()).isEqualByComparingTo("58.4196");
        assertThat(result.relativeMdd()).isEqualByComparingTo("-3.1");
        assertThat(result.sharpeRatio()).isEqualByComparingTo("1.25");
        assertThat(result.alpha()).isEqualByComparingTo("50.0339");
    }

    @Test
    @DisplayName("#369 현재 동작: 상관계수 행렬 입력으로 일간 수익률이 아니라 종가 수준을 넘긴다")
    void diagnose_passesClosePricesNotReturnsToCorrelation() {
        // 결함: 상관계수는 수익률 시계열로 계산해야 하는데 종가(가격 수준)를 그대로 넘긴다.
        // 입력: A 종가 [100, 110, 99], B 종가 [50, 55, 60]
        // 수익률로 보면 A = [+10%, -10%], B = [+10%, +9.09%] (방향이 다름)
        // 가격 수준을 넘기면 추세만 반영된 값이 상관계수로 계산된다.
        Long portfolioId = 1L;
        Long memberId = 1L;
        Portfolio portfolio = Portfolio.create(memberId, "My Portfolio", "Description");
        Map<String, List<StockPrice>> priceMap = Map.of(
                "A", closePrices("100", "110", "99"),
                "B", closePrices("50", "55", "60"));
        given(portfolioPort.loadPortfolio(portfolioId, memberId)).willReturn(Optional.of(portfolio));
        given(dataLoader.load(portfolio)).willReturn(new DiagnosisContext(portfolio, Map.of(), priceMap, null, Map.of()));
        given(correlationCalculator.calculateMatrix(any())).willReturn(Map.of());
        given(healthCalculator.calculate(any(DiagnosisContext.class)))
                .willReturn(new CalculatedHealth(77, Map.of(DiagnosisCategory.STABILITY.getKey(), 80), List.of()));

        portfolioDiagnosisService.diagnosePortfolio(memberId, portfolioId);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, List<BigDecimal>>> captor = ArgumentCaptor.forClass(Map.class);
        verify(correlationCalculator).calculateMatrix(captor.capture());
        assertThat(captor.getValue().get("A"))
                .containsExactly(new BigDecimal("100"), new BigDecimal("110"), new BigDecimal("99"));
        assertThat(captor.getValue().get("B"))
                .containsExactly(new BigDecimal("50"), new BigDecimal("55"), new BigDecimal("60"));
    }

    private static List<StockPrice> closePrices(String... closes) {
        return Arrays.stream(closes).map(close -> {
            StockPrice price = mock(StockPrice.class);
            given(price.getClosePrice()).willReturn(new BigDecimal(close));
            return price;
        }).toList();
    }

    private void stubDiagnosis(Portfolio portfolio, Long memberId, Long portfolioId, BacktestResult backtest) {
        given(portfolioPort.loadPortfolio(portfolioId, memberId)).willReturn(Optional.of(portfolio));
        given(dataLoader.load(portfolio)).willReturn(new DiagnosisContext(portfolio, Map.of(), Map.of(), backtest, Map.of()));
        given(correlationCalculator.calculateMatrix(any())).willReturn(Map.of());
        given(healthCalculator.calculate(any(DiagnosisContext.class)))
                .willReturn(new CalculatedHealth(77, Map.of(DiagnosisCategory.STABILITY.getKey(), 80), List.of()));
    }

    @Test
    @DisplayName("실패: 다른 사용자의 포트폴리오를 진단하려고 하면 UNAUTHORIZED 예외가 발생한다")
    void fail_unauthorized() {
        // given
        Long portfolioId = 1L;
        Long otherMemberId = 999L;
        given(portfolioPort.loadPortfolio(portfolioId, otherMemberId)).willReturn(Optional.empty());
        given(portfolioPort.findById(portfolioId)).willReturn(Optional.of(PortfolioFixture.createEntity(portfolioId)));

        // when & then
        assertThatThrownBy(() -> portfolioDiagnosisService.diagnosePortfolio(otherMemberId, portfolioId))
                .isInstanceOf(PortfolioAccessDeniedException.class);
    }

    @Test
    @DisplayName("실패: 존재하지 않는 포트폴리오를 진단하면 PORTFOLIO_NOT_FOUND 예외가 발생한다")
    void fail_not_found() {
        // given
        Long portfolioId = 1L;
        Long memberId = 1L;
        given(portfolioPort.loadPortfolio(portfolioId, memberId)).willReturn(Optional.empty());
        given(portfolioPort.findById(portfolioId)).willReturn(Optional.empty());

        // when & then
        assertThatThrownBy(() -> portfolioDiagnosisService.diagnosePortfolio(memberId, portfolioId))
                .isInstanceOf(PortfolioNotFoundException.class);
    }
}
