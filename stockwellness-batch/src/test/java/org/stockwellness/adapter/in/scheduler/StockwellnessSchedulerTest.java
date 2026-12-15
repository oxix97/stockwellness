package org.stockwellness.adapter.in.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.stockwellness.application.service.portfolio.AdvisorOrchestrator;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class StockwellnessSchedulerTest {

    @Mock
    private MarketDataBatchOrchestrator marketDataBatchOrchestrator;

    @Mock
    private AdvisorOrchestrator advisorOrchestrator;

    @InjectMocks
    private StockwellnessScheduler stockwellnessScheduler;

    @Test
    @DisplayName("일일 전체 동기화 스케줄러는 오케스트레이션 서비스만 호출한다")
    void runDailyFullSync_delegates_to_the_canonical_kr_orchestrator() {
        stockwellnessScheduler.runDailyFullSync();

        verify(marketDataBatchOrchestrator).runScheduled("KR");
    }

    @Test
    void kr_market_schedule_runs_after_the_verified_late_close_session() throws Exception {
        Scheduled schedule = StockwellnessScheduler.class.getMethod("runDailyFullSync")
                .getAnnotation(Scheduled.class);

        assertThat(schedule.cron()).isEqualTo("0 45 16 * * MON-FRI");
        assertThat(schedule.zone()).isEqualTo("Asia/Seoul");

        CronExpression expression = CronExpression.parse(schedule.cron());
        ZoneId kst = ZoneId.of(schedule.zone());

        // 정규장 (2026-11-16 월요일 15:30 KST 종료)
        ZonedDateTime regularBeforeClose = ZonedDateTime.of(2026, 11, 16, 15, 30, 0, 0, kst);
        assertThat(expression.next(regularBeforeClose))
                .isEqualTo(ZonedDateTime.of(2026, 11, 16, 16, 45, 0, 0, kst));

        // 수능일 (2026-11-19 목요일 16:30 KST 종료) - 기존 16:00 충돌 없이 16:45에 단일 실행
        ZonedDateTime csatAtLegacy1600 = ZonedDateTime.of(2026, 11, 19, 16, 0, 0, 0, kst);
        assertThat(expression.next(csatAtLegacy1600))
                .isEqualTo(ZonedDateTime.of(2026, 11, 19, 16, 45, 0, 0, kst));
    }

    @Test
    @DisplayName("중복 충돌하던 16:00 KST 투자자 스케줄러는 제거되었다")
    void conflictingLegacyInvestorSchedulerIsRemoved() {
        assertThatThrownBy(() -> Class.forName(
                "org.stockwellness.adapter.in.scheduler.StockInvestorTradeDetailScheduler"))
                .isInstanceOf(ClassNotFoundException.class);
    }

    @Test
    @DisplayName("미국 시장 스케줄은 해외 지수 전용 오케스트레이션을 호출한다")
    void runDailyUsMarketSync_delegates_to_the_us_orchestrator() {
        stockwellnessScheduler.runDailyUsMarketSync();

        verify(marketDataBatchOrchestrator).runScheduled("US");
    }

    @Test
    void us_market_schedule_runs_at_1700_et_after_dji_publication_buffer() throws Exception {
        Scheduled schedule = StockwellnessScheduler.class.getMethod("runDailyUsMarketSync")
                .getAnnotation(Scheduled.class);

        assertThat(schedule.cron()).isEqualTo("0 0 17 * * MON-FRI");
        assertThat(schedule.zone()).isEqualTo("America/New_York");

        CronExpression expression = CronExpression.parse(schedule.cron());
        ZoneId et = ZoneId.of(schedule.zone());
        ZonedDateTime marketClose = ZonedDateTime.of(2026, 11, 16, 16, 0, 0, 0, et);
        assertThat(expression.next(marketClose))
                .isEqualTo(ZonedDateTime.of(2026, 11, 16, 17, 0, 0, 0, et));
    }

    @Test
    @DisplayName("주간 AI 리밸런싱은 오케스트레이터 실행 후 종료한다")
    void runAiAdvisorRebalancing_runsAdvisorOrchestrator() {
        stockwellnessScheduler.runAiAdvisorRebalancing();

        verify(advisorOrchestrator).runAllPortfolios();
    }

    @Test
    @DisplayName("주간 AI 리밸런싱 실패는 로그만 남기고 예외를 다시 던지지 않는다")
    void runAiAdvisorRebalancing_swallowsException() {
        doThrow(new IllegalStateException("boom"))
                .when(advisorOrchestrator)
                .runAllPortfolios();

        stockwellnessScheduler.runAiAdvisorRebalancing();

        verify(advisorOrchestrator).runAllPortfolios();
    }
}
