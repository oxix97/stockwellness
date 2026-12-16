package org.stockwellness.application.service.portfolio.concurrency;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.stockwellness.application.port.out.portfolio.AdvisorAiContext;
import org.stockwellness.application.port.out.portfolio.AiAdviceProviderPort;
import org.stockwellness.application.port.out.portfolio.PortfolioPort;
import org.stockwellness.application.service.portfolio.AiAdvisorService;
import org.stockwellness.application.service.portfolio.internal.AdvisorAiDataLoader;
import org.stockwellness.domain.portfolio.Portfolio;
import org.stockwellness.domain.portfolio.advisor.AdviceAction;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

@ExtendWith(MockitoExtension.class)
@DisplayName("AiAdvisorService 동시성 테스트")
class AiAdvisorConcurrencyTest {

    @InjectMocks
    private AiAdvisorService aiAdvisorService;

    @Mock
    private PortfolioPort portfolioPort;

    @Mock
    private AdvisorAiDataLoader dataLoader;

    @Mock
    private AiAdviceProviderPort aiAdviceProviderPort;

    @Test
    @DisplayName("다수 사용자 요청 시 동시성 처리를 확인한다")
    void concurrent_advice_requests() throws InterruptedException {
        // given
        ReflectionTestUtils.setField(aiAdvisorService, "aiEnabled", true);
        int requestCount = 10;
        Long memberId = 1L;
        Long portfolioId = 100L;
        Portfolio portfolio = Portfolio.create(memberId, "테스트", "");

        given(portfolioPort.loadPortfolio(portfolioId, memberId)).willReturn(Optional.of(portfolio));
        given(dataLoader.loadContext(portfolioId)).willReturn(mock(AdvisorAiContext.class));

        // 응답을 허용하기 전에 모든 요청이 공급자에 진입했는지 확인한다.
        CountDownLatch entered = new CountDownLatch(requestCount);
        CountDownLatch release = new CountDownLatch(1);
        given(aiAdviceProviderPort.getRebalancingAdvice(any())).willAnswer(invocation -> {
            entered.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("조언 응답 대기 시간 초과");
            }
            return new AiAdviceProviderPort.AdvisorAiResult("", "", "", "조언", AdviceAction.REBALANCE);
        });

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = IntStream.range(0, requestCount)
                    .mapToObj(i -> CompletableFuture.supplyAsync(
                            () -> aiAdvisorService.getNewAdvice(memberId, portfolioId), executor))
                    .toList();
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                release.countDown();
            }
            for (var future : futures) {
                assertThat(future.join().content()).isEqualTo("조언");
            }
        }
    }
}
