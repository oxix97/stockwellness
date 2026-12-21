package org.stockwellness.application.service.portfolio;

import org.springframework.beans.factory.annotation.Value;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.stockwellness.application.port.in.portfolio.DiagnosePortfolioUseCase;
import org.stockwellness.application.port.in.portfolio.result.PortfolioAiResult;
import org.stockwellness.application.port.in.portfolio.result.PortfolioHealthResult;
import org.stockwellness.application.port.out.portfolio.LoadPortfolioAiPort;
import org.stockwellness.application.port.out.portfolio.PortfolioAiContext;
import org.stockwellness.application.port.out.portfolio.PortfolioPort;
import org.stockwellness.application.service.portfolio.internal.*;
import org.stockwellness.domain.portfolio.exception.PortfolioAccessDeniedException;
import org.stockwellness.domain.portfolio.exception.PortfolioNotFoundException;
import org.stockwellness.domain.stock.price.StockPrice;
import org.stockwellness.global.logging.LogExecution;

/**
 * 포트폴리오 진단 서비스
 * 포트폴리오의 건강 상태를 다각도로 분석하고, AI 인사이트를 포함한 종합 진단 결과를 생성합니다.
 */
@Service
@Slf4j
@LogExecution
@RequiredArgsConstructor
public class PortfolioDiagnosisService implements DiagnosePortfolioUseCase {

    @Value("${app.ai.enabled:false}")
    private boolean aiEnabled;


    private final PortfolioPort portfolioPort;
    private final PortfolioDiagnosisDataLoader dataLoader;
    private final PortfolioHealthCalculator healthCalculator;
    private final LoadPortfolioAiPort loadPortfolioAiPort;
    private final PortfolioCorrelationCalculator correlationCalculator;

    /**
     * 특정 포트폴리오에 대한 종합 진단을 수행합니다.
     * 권한 확인부터 통계적 분석, AI 기반 전략 제안까지의 전 과정을 조율합니다.
     *
     * @param memberId 사용자 ID
     * @param portfolioId 진단할 포트폴리오 ID
     * @return 종합 건강 점수, 카테고리별 점수, AI 분석 리포트 등이 포함된 진단 결과
     */
    @Override
    public PortfolioHealthResult diagnosePortfolio(Long memberId, Long portfolioId) {
        // 1. 권한 확인 (사용자가 해당 포트폴리오의 소유자인지 체크)
        var portfolio = portfolioPort.loadPortfolio(portfolioId, memberId)
                .orElseThrow(() -> {
                    if (portfolioPort.findById(portfolioId).isPresent()) {
                        throw new PortfolioAccessDeniedException();
                    }
                    return new PortfolioNotFoundException();
                });

        // 2. 진단에 필요한 데이터 로딩 (포트폴리오 구성, 종목 정보, 과거 시세 등)
        DiagnosisContext context = dataLoader.load(portfolio);

        // 3. 종목 간 상관관계 행렬 산출 (분산 효과 분석용)
        // 상관계수는 일간 수익률로 계산해야 하므로 날짜별 종가를 넘기고, 수익률 변환과 날짜 정렬은 계산기가 맡는다.
        Map<String, Map<LocalDate, BigDecimal>> closePricesBySymbol = new HashMap<>();
        context.stockPriceMap().forEach((symbol, prices) ->
                closePricesBySymbol.put(symbol, toClosePriceByDate(prices)));
        Map<String, Map<String, BigDecimal>> correlationMatrix = correlationCalculator.calculateMatrix(closePricesBySymbol);
        
        DiagnosisContext updatedContext = new DiagnosisContext(
                context.portfolio(), context.stockMap(), context.stockPriceMap(), 
                context.backtestResult(), correlationMatrix
        );

        // 4. 건강 점수 계산 (오각형 지표 산출 엔진 호출)
        CalculatedHealth health = healthCalculator.calculate(updatedContext);

        // 5. AI 인사이트 생성 (계산된 점수와 지표를 바탕으로 AI 어드바이저 호출)
        PortfolioAiContext aiContext = new PortfolioAiContext(health.overallScore(), health.categories());
        PortfolioAiResult aiResult = generateInsightSafely(aiContext, portfolioId);

        // 6. 결과 조합 및 최종 리포트 반환
        BacktestResult backtest = updatedContext.backtestResult();
        return new PortfolioHealthResult(
                health.overallScore(),
                health.categories(),
                health.stockContributions(),
                (backtest != null) ? backtest.mdd() : null,
                (backtest != null) ? backtest.relativeMdd() : null,
                (backtest != null) ? backtest.sharpeRatio() : null,
                (backtest != null) ? backtest.alpha() : null,
                aiResult.summary(),
                aiResult.insight(),
                aiResult.nextSteps()
        );
    }

    /**
     * 시세 리스트(운영은 최신일 우선)를 날짜 오름차순 종가 맵으로 바꾼다.
     * 시세·날짜·종가가 null이면 건너뛰고, 같은 날짜가 중복되면 처음 값을 남긴다.
     */
    private static Map<LocalDate, BigDecimal> toClosePriceByDate(List<StockPrice> prices) {
        Map<LocalDate, BigDecimal> closes = new TreeMap<>();
        if (prices == null) {
            return closes;
        }
        for (StockPrice price : prices) {
            if (price == null || price.getId() == null
                    || price.getId().getBaseDate() == null || price.getClosePrice() == null) {
                continue;
            }
            closes.putIfAbsent(price.getId().getBaseDate(), price.getClosePrice());
        }
        return closes;
    }

    private PortfolioAiResult generateInsightSafely(PortfolioAiContext aiContext, Long portfolioId) {
        if (!aiEnabled) {
            return PortfolioAiResult.unavailable();
        }
        try {
            return loadPortfolioAiPort.generatePortfolioInsight(aiContext);
        } catch (Exception e) {
            log.error("포트폴리오 진단 AI 인사이트 생성 실패. fallback 응답으로 대체합니다. portfolioId={}", portfolioId, e);
            return PortfolioAiResult.fallback();
        }
    }
}
