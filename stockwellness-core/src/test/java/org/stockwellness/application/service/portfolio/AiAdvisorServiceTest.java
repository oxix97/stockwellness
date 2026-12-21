package org.stockwellness.application.service.portfolio;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.stockwellness.global.error.exception.GlobalException;
import org.stockwellness.global.error.ErrorCode;
import org.springframework.test.util.ReflectionTestUtils;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.stockwellness.application.port.in.portfolio.result.AdviceResponse;
import org.stockwellness.application.port.out.portfolio.AdvisorAiContext;
import org.stockwellness.application.port.out.portfolio.AiAdviceProviderPort;
import org.stockwellness.application.port.out.portfolio.PortfolioPort;
import org.stockwellness.application.service.portfolio.internal.AdvisorAiDataLoader;
import org.stockwellness.application.service.portfolio.internal.BacktestResult;
import org.stockwellness.domain.portfolio.Portfolio;
import org.stockwellness.domain.portfolio.advisor.AdviceAction;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@DisplayName("AiAdvisorService 단위 테스트")
class AiAdvisorServiceTest {

    @InjectMocks
    private AiAdvisorService aiAdvisorService;

    @Mock
    private PortfolioPort portfolioPort;

    @Mock
    private AdvisorAiDataLoader dataLoader;

    @Mock
    private AiAdviceProviderPort aiAdviceProviderPort;

    @Test
    void disabledAdviceChecksOwnershipBeforeReturningUnavailable() {
        given(portfolioPort.loadPortfolio(100L, 1L)).willReturn(Optional.of(Portfolio.create(1L, "test", "")));
        assertThatThrownBy(() -> aiAdvisorService.getNewAdvice(1L, 100L))
                .isInstanceOfSatisfying(GlobalException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.AI_SERVICE_DISABLED));
        verify(portfolioPort).loadPortfolio(100L, 1L);
        verifyNoInteractions(dataLoader, aiAdviceProviderPort);
    }

    @Test
    @DisplayName("AI 리밸런싱 조언을 성공적으로 생성한다")
    void getNewAdvice_success() {
        ReflectionTestUtils.setField(aiAdvisorService, "aiEnabled", true);
        // given
        Long memberId = 1L;
        Long portfolioId = 100L;
        Portfolio portfolio = Portfolio.create(memberId, "테스트 포트폴리오", "");
        
        given(portfolioPort.loadPortfolio(portfolioId, memberId)).willReturn(Optional.of(portfolio));
        
        AdvisorAiContext context = new AdvisorAiContext(portfolio.getName(), List.of(), List.of());
        given(dataLoader.loadContext(portfolioId)).willReturn(context);
        
        AiAdviceProviderPort.AdvisorAiResult aiResult = new AiAdviceProviderPort.AdvisorAiResult(
                "Target OK", "Technical Good", "Low Risk", "조언 내용", AdviceAction.REBALANCE
        );
        given(aiAdviceProviderPort.getRebalancingAdvice(context)).willReturn(aiResult);

        // when
        AdviceResponse response = aiAdvisorService.getNewAdvice(memberId, portfolioId);

        // then
        assertThat(response.content()).isEqualTo("조언 내용");
        assertThat(response.action()).isEqualTo(AdviceAction.REBALANCE);
        assertThat(response.createdAt().getOffset()).isEqualTo(java.time.ZoneOffset.ofHours(9));
    }

    @Test
    @DisplayName("AI 제공자 호출이 실패해도 fallback 조언을 반환한다")
    void getNewAdvice_returnsFallback_whenAiProviderFails() {
        ReflectionTestUtils.setField(aiAdvisorService, "aiEnabled", true);
        Long memberId = 1L;
        Long portfolioId = 100L;
        Portfolio portfolio = Portfolio.create(memberId, "테스트 포트폴리오", "");

        given(portfolioPort.loadPortfolio(portfolioId, memberId)).willReturn(Optional.of(portfolio));

        AdvisorAiContext context = new AdvisorAiContext(portfolio.getName(), List.of(), List.of());
        given(dataLoader.loadContext(portfolioId)).willReturn(context);
        given(aiAdviceProviderPort.getRebalancingAdvice(context)).willThrow(new IllegalStateException("AI down"));

        AdviceResponse response = aiAdvisorService.getNewAdvice(memberId, portfolioId);

        assertThat(response.content()).contains("리밸런싱 조언을 생성하지 못했습니다");
        assertThat(response.action()).isEqualTo(AdviceAction.REBALANCE);
        verify(aiAdviceProviderPort).getRebalancingAdvice(context);
    }

    @Test
    @DisplayName("DCA 백테스트 조언은 null CAGR 대신 XIRR을 사용한다")
    void generateBacktestAdvice_dcaUsesXirrWhenCagrIsNull() {
        BacktestResult dcaResult = new BacktestResult(
                Collections.emptyList(),
                null,
                BigDecimal.valueOf(-8),
                BigDecimal.valueOf(-3),
                BigDecimal.valueOf(1.2),
                BigDecimal.valueOf(10),
                BigDecimal.valueOf(10),
                BigDecimal.valueOf(2),
                BigDecimal.valueOf(0.9),
                BigDecimal.valueOf(15),
                BigDecimal.valueOf(-4),
                Collections.emptyMap(),
                Collections.emptyList(),
                null,
                BigDecimal.valueOf(12),
                BigDecimal.valueOf(10),
                "DCA_XIRR_TWR",
                BigDecimal.valueOf(1.4),
                20L
        );

        String advice = aiAdvisorService.generateBacktestAdvice(dcaResult, "DCA", "SPX");

        assertThat(advice).contains("XIRR");
        assertThat(advice).contains("12.00%");
    }

    @Test
    @DisplayName("거치식 백테스트 조언은 CAGR을 백분율 포인트로 표시한다")
    void generateBacktestAdvice_lumpSumUsesCagrWithoutRescaling() {
        BacktestResult lumpSumResult = new BacktestResult(
                Collections.emptyList(),
                BigDecimal.valueOf(15),
                BigDecimal.valueOf(-8),
                BigDecimal.valueOf(-3),
                BigDecimal.valueOf(1.2),
                BigDecimal.valueOf(20),
                BigDecimal.valueOf(10),
                BigDecimal.valueOf(2),
                BigDecimal.valueOf(0.9),
                BigDecimal.valueOf(25),
                BigDecimal.valueOf(-4),
                Collections.emptyMap(),
                Collections.emptyList(),
                null,
                null,
                BigDecimal.valueOf(20),
                "LUMP_SUM_CAGR_TWR",
                BigDecimal.valueOf(1.4),
                20L
        );

        String advice = aiAdvisorService.generateBacktestAdvice(lumpSumResult, "LUMP_SUM", "SPX");

        assertThat(advice).contains("CAGR");
        assertThat(advice).contains("15.00%");
        assertThat(advice).doesNotContain("1500.00%");
    }

    @Test
    @DisplayName("거치식 전략 문구는 대소문자와 무관하게 '거치식(Lump-sum)'을 사용한다")
    void generateBacktestAdvice_usesLumpSumLabelCaseInsensitively() {
        BacktestResult result = backtestResult(BigDecimal.valueOf(5), BigDecimal.valueOf(1.0), BigDecimal.valueOf(1.0));

        for (String strategy : List.of("LUMP_SUM", "lump_sum")) {
            String advice = aiAdvisorService.generateBacktestAdvice(result, strategy, "0001");
            assertThat(advice).contains("거치식(Lump-sum)").doesNotContain("거액 적립");
        }
        assertThat(aiAdvisorService.generateBacktestAdvice(result, "dca", "0001"))
                .contains("정기 적립(DCA)").doesNotContain("거치식");
    }

    @Test
    @DisplayName("벤치마크 내부 티커 대신 표시용 라벨을 문구에 사용한다")
    void generateBacktestAdvice_resolvesBenchmarkLabels() {
        BacktestResult positiveAlpha = backtestResult(BigDecimal.valueOf(5), BigDecimal.valueOf(1.0), BigDecimal.valueOf(1.0));
        BacktestResult negativeAlphaHighBeta = backtestResult(BigDecimal.valueOf(-5), BigDecimal.valueOf(1.0), BigDecimal.valueOf(1.5));

        for (String raw : List.of("0001", "KOSPI")) {
            assertThat(aiAdvisorService.generateBacktestAdvice(positiveAlpha, "LUMP_SUM", raw))
                    .contains("벤치마크(KOSPI)").doesNotContain("(0001)");
            assertThat(aiAdvisorService.generateBacktestAdvice(negativeAlphaHighBeta, "LUMP_SUM", raw))
                    .contains("시장 지수(KOSPI)", "시장(KOSPI)").doesNotContain("(0001)");
        }
        for (String raw : List.of("1001", "KOSDAQ")) {
            assertThat(aiAdvisorService.generateBacktestAdvice(positiveAlpha, "LUMP_SUM", raw))
                    .contains("벤치마크(KOSDAQ)").doesNotContain("(1001)");
        }
        for (String raw : List.of("SPX", "SP500", "S&P500", "S&P 500")) {
            assertThat(aiAdvisorService.generateBacktestAdvice(positiveAlpha, "LUMP_SUM", raw))
                    .contains("벤치마크(S&P 500)").doesNotContain("(SPX)");
            assertThat(aiAdvisorService.generateBacktestAdvice(negativeAlphaHighBeta, "DCA", raw))
                    .contains("시장 지수(S&P 500)", "시장(S&P 500)").doesNotContain("(SPX)");
        }
    }

    @Test
    @DisplayName("Beta가 계산 불가(null)이면 시장 민감도 문장을 생략하고 예외 없이 리포트를 만든다")
    void generateBacktestAdvice_nullBeta_omitsMarketSensitivitySentence() {
        BacktestResult result = backtestResult(BigDecimal.valueOf(5), BigDecimal.valueOf(1.0), null);

        String advice = aiAdvisorService.generateBacktestAdvice(result, "LUMP_SUM", "KOSPI");

        assertThat(advice).doesNotContain("공격적 성장형", "저변동 방어형", "시장 추종형");
    }

    @Test
    @DisplayName("Sharpe Ratio가 계산 불가(null)이면 NPE 없이 효율성 문장을 생략하고 리포트를 만든다")
    void generateBacktestAdvice_nullSharpe_omitsEfficiencySentenceWithoutNpe() {
        BacktestResult result = backtestResult(BigDecimal.valueOf(5), null, BigDecimal.valueOf(1.0));

        String advice = aiAdvisorService.generateBacktestAdvice(result, "LUMP_SUM", "KOSPI");

        assertThat(advice).doesNotContain("고효율 포트폴리오", "위험 대비 수익률이 양호");
    }

    private static BacktestResult backtestResult(BigDecimal alpha, BigDecimal sharpe, BigDecimal beta) {
        return new BacktestResult(
                Collections.emptyList(), BigDecimal.valueOf(15), BigDecimal.valueOf(-8), BigDecimal.valueOf(-3),
                sharpe, BigDecimal.valueOf(20), BigDecimal.valueOf(10), alpha, beta,
                BigDecimal.valueOf(15), BigDecimal.valueOf(-4), Collections.emptyMap(), Collections.emptyList(),
                null, BigDecimal.valueOf(12), BigDecimal.valueOf(20), "LUMP_SUM_CAGR_TWR", BigDecimal.valueOf(1.4), 20L);
    }
}
