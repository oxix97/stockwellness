package org.stockwellness.adapter.in.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobInstance;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.context.ApplicationContext;
import org.springframework.batch.core.repository.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.repository.JobExecutionAlreadyRunningException;
import org.stockwellness.application.port.in.batch.MarketWeatherEventPublishUseCase;
import org.stockwellness.batch.support.exception.BatchException;
import org.stockwellness.application.port.out.stock.StockPort;
import org.stockwellness.domain.stock.TradingCalendar;
import org.stockwellness.domain.stock.Currency;
import org.stockwellness.domain.stock.MarketType;
import org.stockwellness.domain.stock.Stock;
import org.stockwellness.domain.stock.StockSector;
import org.stockwellness.domain.stock.StockStatus;
import org.stockwellness.application.port.out.stock.TradingCalendarPort;
import org.stockwellness.application.service.marketdata.UsMarketCalendar;

@ExtendWith(MockitoExtension.class)
class MarketDataBatchOrchestratorTest {

    @Mock JobLauncher jobLauncher;
    @Mock ApplicationContext applicationContext;
    @Mock TradingCalendarPort calendarPort;
    @Mock StockPort stockPort;
    @Mock MarketWeatherEventPublishUseCase marketWeatherEventPublishUseCase;
    private MarketDataBatchOrchestrator orchestrator;

    @BeforeEach
    void setUp() throws Exception {
        orchestrator = orchestrator(false);
        for (String jobName : List.of("kisTradingCalendarSyncJob", "stockMasterSyncJob",
                "kisEodStockPriceSyncJob", "kisEodInvestorTradeSyncJob",
                "kisEodIndexPriceSyncJob", "marketDerivedDataJob", "kisEodUsStockPriceSyncJob")) {
            Job job = mock(Job.class);
            lenient().when(job.getName()).thenReturn(jobName);
            lenient().when(applicationContext.getBean(jobName, Job.class)).thenReturn(job);
        }
        lenient().when(jobLauncher.run(any(Job.class), any(JobParameters.class))).thenAnswer(invocation -> {
            Job job = invocation.getArgument(0);
            JobParameters parameters = invocation.getArgument(1);
            JobExecution execution = new JobExecution(new JobInstance(1L, job.getName()), parameters);
            execution.setStatus(BatchStatus.COMPLETED);
            return execution;
        });
    }

    @Test
    void us_manual_run_clamps_end_to_last_completed_early_close_and_runs_only_us_index_jobs() throws Exception {
        var result = orchestrator.runManual("US", LocalDate.of(2026, 11, 20), LocalDate.of(2026, 11, 27), null,
                Instant.parse("2026-11-27T17:59:59Z"));

        assertThat(result.effectiveEndDate()).isEqualTo(LocalDate.of(2026, 11, 25));
        assertThat(result.stages()).extracting(MarketDataBatchOrchestrator.StageResult::jobName)
                .containsExactly("officialUsMarketCalendar", "kisEodIndexPriceSyncJob", "marketDerivedDataJob");
        assertThat(result.stages()).allSatisfy(stage -> assertThat(stage.status()).isEqualTo("COMPLETED"));
        verify(applicationContext, never()).getBean(eq("stockMasterSyncJob"), eq(Job.class));
        verify(applicationContext, never()).getBean(eq("kisEodStockPriceSyncJob"), eq(Job.class));
        verify(applicationContext, never()).getBean(eq("kisEodInvestorTradeSyncJob"), eq(Job.class));
        verify(calendarPort).upsert(any());
        ArgumentCaptor<JobParameters> parameters = ArgumentCaptor.forClass(JobParameters.class);
        verify(jobLauncher, times(2)).run(any(Job.class), parameters.capture());
        assertThat(parameters.getAllValues()).allSatisfy(jobParameters -> {
            assertThat(jobParameters.getString("market")).isEqualTo("US");
            assertThat(jobParameters.getString("endDate")).isEqualTo("2026-11-25");
            assertThat(jobParameters.getString("sessionBasis")).isEqualTo("REGULAR");
        });
    }

    @Test
    void us_manual_run_does_not_move_end_date_past_the_last_completed_session() throws Exception {
        var result = orchestrator.runManual("US", LocalDate.of(2026, 11, 20), LocalDate.of(2026, 12, 1), null,
                Instant.parse("2026-11-27T18:00:00Z"));

        assertThat(result.effectiveEndDate()).isEqualTo(LocalDate.of(2026, 11, 27));
        verify(jobLauncher).run(eq(job("kisEodIndexPriceSyncJob")), any());
    }

    @Test
    void us_manual_run_moves_a_holiday_end_date_back_to_the_previous_trading_session() {
        var result = orchestrator.runManual("US", LocalDate.of(2026, 11, 20), LocalDate.of(2026, 11, 26), null,
                Instant.parse("2026-11-30T22:00:00Z"));

        assertThat(result.effectiveEndDate()).isEqualTo(LocalDate.of(2026, 11, 25));
    }

    @Test
    void scheduled_us_run_uses_market_local_run_id_and_the_completed_regular_session() throws Exception {
        var result = orchestrator.runScheduled("US", Instant.parse("2026-01-05T21:15:00Z"));

        assertThat(result.effectiveEndDate()).isEqualTo(LocalDate.of(2026, 1, 5));
        assertThat(result.runId()).isEqualTo("US-daily-2026-01-05");
        assertThat(result.stages()).extracting(MarketDataBatchOrchestrator.StageResult::jobName)
                .containsExactly("officialUsMarketCalendar", "kisEodIndexPriceSyncJob", "marketDerivedDataJob");
        ArgumentCaptor<JobParameters> parameters = ArgumentCaptor.forClass(JobParameters.class);
        verify(jobLauncher, times(2)).run(any(Job.class), parameters.capture());
        assertThat(parameters.getAllValues()).allSatisfy(jobParameters -> {
            assertThat(jobParameters.getString("market")).isEqualTo("US");
            assertThat(jobParameters.getString("runId")).isEqualTo("US-daily-2026-01-05");
            assertThat(jobParameters.getString("sessionBasis")).isEqualTo("REGULAR");
        });
    }

    @Test
    void scheduled_us_calendar_range_starts_at_january_first_when_lookback_crosses_year_boundary() {
        var result = orchestrator.runScheduled("US", Instant.parse("2026-01-05T21:15:00Z"));

        assertThat(result.stages()).extracting(MarketDataBatchOrchestrator.StageResult::stage)
                .contains("calendar-2026-01-01-2026-01-05");
    }

    @Test
    @SuppressWarnings("unchecked")
    void scheduled_us_run_at_2027_year_boundary_prepares_prior_year_completed_session_calendar() {
        var result = orchestrator.runScheduled("US", Instant.parse("2027-01-04T20:59:59Z"));

        assertThat(result.effectiveEndDate()).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(result.stages()).extracting(MarketDataBatchOrchestrator.StageResult::stage)
                .contains("calendar-2026-12-31-2027-01-04");
        ArgumentCaptor<List<TradingCalendar>> upserted = ArgumentCaptor.forClass(List.class);
        verify(calendarPort).upsert(upserted.capture());
        assertThat(upserted.getValue())
                .anySatisfy(day -> {
                    assertThat(day.getMarketCode()).isEqualTo("NYSE");
                    assertThat(day.getTradeDate()).isEqualTo(LocalDate.of(2026, 12, 31));
                    assertThat(day.isTradingDay()).isTrue();
                })
                .anySatisfy(day -> {
                    assertThat(day.getMarketCode()).isEqualTo("NASDAQ");
                    assertThat(day.getTradeDate()).isEqualTo(LocalDate.of(2026, 12, 31));
                    assertThat(day.isTradingDay()).isTrue();
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    void scheduled_us_new_years_day_and_manual_year_boundary_use_2026_12_31_and_prepare_calendar() throws Exception {
        var scheduledHoliday = orchestrator.runScheduled("US", Instant.parse("2027-01-01T21:15:00Z"));
        assertThat(scheduledHoliday.effectiveEndDate()).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(scheduledHoliday.runId()).isEqualTo("US-daily-2027-01-01");
        assertThat(scheduledHoliday.stages()).extracting(MarketDataBatchOrchestrator.StageResult::stage)
                .contains("calendar-2026-12-31-2027-01-01");

        var manualBoundary = orchestrator.runManual("US", LocalDate.of(2026, 12, 31),
                LocalDate.of(2027, 1, 4), "us-year-boundary", Instant.parse("2027-01-04T20:59:59Z"));
        assertThat(manualBoundary.effectiveEndDate()).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(manualBoundary.stages()).extracting(MarketDataBatchOrchestrator.StageResult::stage)
                .contains("calendar-2026-12-31-2027-01-04");

        ArgumentCaptor<List<TradingCalendar>> upserted = ArgumentCaptor.forClass(List.class);
        verify(calendarPort, times(2)).upsert(upserted.capture());
        assertThat(upserted.getAllValues().get(0)).anySatisfy(day -> {
            assertThat(day.getMarketCode()).isEqualTo("NYSE");
            assertThat(day.getTradeDate()).isEqualTo(LocalDate.of(2027, 1, 1));
            assertThat(day.isTradingDay()).isFalse();
        });
    }

    @Test
    void kr_run_orders_calendar_master_price_investor_index_and_derived_jobs() {
        LocalDate today = LocalDate.of(2026, 11, 15);
        LocalDate previousSession = LocalDate.of(2026, 11, 13);
        given(calendarPort.find(eq("KOSPI"), any(LocalDate.class))).willAnswer(invocation ->
                java.util.Optional.of(calendarDay("KOSPI", invocation.getArgument(1))));
        given(calendarPort.find(eq("KOSDAQ"), any(LocalDate.class))).willAnswer(invocation ->
                java.util.Optional.of(calendarDay("KOSDAQ", invocation.getArgument(1))));
        given(calendarPort.latestTradingDayOnOrBefore("KOSPI", today.minusDays(1)))
                .willReturn(java.util.Optional.of(previousSession));
        given(calendarPort.latestTradingDayOnOrBefore("KOSPI", previousSession))
                .willReturn(java.util.Optional.of(previousSession));

        var result = orchestrator.runManual("KR", previousSession, today,
                null, Instant.parse("2026-11-15T03:00:00Z"));

        assertThat(result.effectiveEndDate()).isEqualTo(previousSession);
        assertThat(result.stages()).extracting(MarketDataBatchOrchestrator.StageResult::jobName)
                .containsExactly("stockMasterSyncJob", "kisEodStockPriceSyncJob", "kisEodInvestorTradeSyncJob",
                        "kisEodIndexPriceSyncJob", "marketDerivedDataJob");
    }

    @Test
    void targeted_kr_manual_run_passes_ticker_and_skips_unscoped_master_and_derived_jobs() throws Exception {
        LocalDate today = LocalDate.of(2026, 11, 15);
        LocalDate previousSession = LocalDate.of(2026, 11, 13);
        given(calendarPort.find(eq("KOSPI"), any(LocalDate.class))).willAnswer(invocation ->
                java.util.Optional.of(calendarDay("KOSPI", invocation.getArgument(1))));
        given(calendarPort.find(eq("KOSDAQ"), any(LocalDate.class))).willAnswer(invocation ->
                java.util.Optional.of(calendarDay("KOSDAQ", invocation.getArgument(1))));
        given(calendarPort.latestTradingDayOnOrBefore("KOSPI", today.minusDays(1)))
                .willReturn(java.util.Optional.of(previousSession));
        given(calendarPort.latestTradingDayOnOrBefore("KOSPI", previousSession))
                .willReturn(java.util.Optional.of(previousSession));
        given(stockPort.loadStocksByTickers(List.of("005930"))).willReturn(List.of(
                Stock.of("005930", "KR7005930003", "삼성전자", MarketType.KOSPI, Currency.KRW,
                        StockSector.empty(), StockStatus.ACTIVE)));

        var result = orchestrator.runManual("KR", previousSession, today, "kis-252-sample", "005930",
                Instant.parse("2026-11-15T03:00:00Z"));

        assertThat(result.stages()).extracting(MarketDataBatchOrchestrator.StageResult::jobName)
                .containsExactly("kisEodStockPriceSyncJob", "kisEodInvestorTradeSyncJob", "kisEodIndexPriceSyncJob");
        verify(applicationContext, never()).getBean(eq("stockMasterSyncJob"), eq(Job.class));
        verify(applicationContext, never()).getBean(eq("marketDerivedDataJob"), eq(Job.class));
        ArgumentCaptor<Job> jobs = ArgumentCaptor.forClass(Job.class);
        ArgumentCaptor<JobParameters> parameters = ArgumentCaptor.forClass(JobParameters.class);
        verify(jobLauncher, times(3)).run(jobs.capture(), parameters.capture());
        for (int i = 0; i < jobs.getAllValues().size(); i++) {
            String jobName = jobs.getAllValues().get(i).getName();
            String ticker = parameters.getAllValues().get(i).getString("ticker");
            if (jobName.equals("kisEodStockPriceSyncJob") || jobName.equals("kisEodInvestorTradeSyncJob")) {
                assertThat(ticker).isEqualTo("005930");
            } else {
                assertThat(jobName).isEqualTo("kisEodIndexPriceSyncJob");
                assertThat(ticker).isNull();
            }
        }
    }

    @Test
    void ticker_filter_is_rejected_for_us_manual_runs() {
        assertThatThrownBy(() -> orchestrator.runManual("US", LocalDate.of(2026, 11, 20),
                LocalDate.of(2026, 11, 27), "kis-252-sample", "005930",
                Instant.parse("2026-11-27T18:00:00Z")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("KRX");
    }

    @Test
    void targeted_kr_manual_run_rejects_a_ticker_missing_from_the_krx_master_before_side_effects() throws Exception {
        given(stockPort.loadStocksByTickers(List.of("999999"))).willReturn(List.of());

        assertThatThrownBy(() -> orchestrator.runManual("KR", LocalDate.of(2026, 11, 13),
                LocalDate.of(2026, 11, 13), "kis-252-sample", "999999",
                Instant.parse("2026-11-15T03:00:00Z")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("stock master");

        verify(calendarPort, never()).find(any(), any());
        verify(jobLauncher, never()).run(any(Job.class), any(JobParameters.class));
    }

    @Test
    void scheduled_kr_run_fills_missing_weekdays_from_kis_and_marks_weekends_without_provider_calls() throws Exception {
        LocalDate today = LocalDate.of(2026, 11, 15);
        LocalDate previousSession = LocalDate.of(2026, 11, 13);
        given(calendarPort.find(any(), any(LocalDate.class))).willAnswer(invocation -> {
            String marketCode = invocation.getArgument(0);
            LocalDate date = invocation.getArgument(1);
            return today.equals(date)
                    ? java.util.Optional.of(TradingCalendar.of(marketCode, date, false, null, null, "test"))
                    : java.util.Optional.empty();
        });
        given(calendarPort.latestTradingDayOnOrBefore("KOSPI", today.minusDays(1)))
                .willReturn(java.util.Optional.of(previousSession));

        var result = orchestrator.runScheduled("KR", Instant.parse("2026-11-15T03:00:00Z"));

        assertThat(result.effectiveEndDate()).isEqualTo(previousSession);
        assertThat(result.runId()).isEqualTo("KR-daily-2026-11-15");
        assertThat(result.stages()).extracting(MarketDataBatchOrchestrator.StageResult::stage)
                .contains("calendar-2026-11-07", "calendar-2026-11-08");
        assertThat(result.stages().stream().filter(stage -> stage.jobName().equals("kisTradingCalendarSyncJob")))
                .hasSize(10);
        assertThat(result.stages()).extracting(MarketDataBatchOrchestrator.StageResult::jobName)
                .contains("stockMasterSyncJob", "kisEodStockPriceSyncJob", "kisEodInvestorTradeSyncJob");
    }

    @Test
    void scheduled_kr_run_fails_closed_when_today_is_open_but_session_close_is_unknown() {
        LocalDate today = LocalDate.of(2026, 11, 19);
        given(calendarPort.find(eq("KOSPI"), any(LocalDate.class))).willAnswer(invocation -> {
            LocalDate date = invocation.getArgument(1);
            return java.util.Optional.of(date.equals(today)
                    ? TradingCalendar.of("KOSPI", date, true, null, null, "test")
                    : calendarDay("KOSPI", date));
        });
        given(calendarPort.find(eq("KOSDAQ"), any(LocalDate.class))).willAnswer(invocation -> {
            LocalDate date = invocation.getArgument(1);
            return java.util.Optional.of(date.equals(today)
                    ? TradingCalendar.of("KOSDAQ", date, true, null, null, "test")
                    : calendarDay("KOSDAQ", date));
        });

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> orchestrator.runScheduled("KR",
                        Instant.parse("2026-11-19T07:00:00Z")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("session close time is unknown");
        verify(applicationContext, never()).getBean(eq("stockMasterSyncJob"), eq(Job.class));
    }

    @Test
    void failed_source_job_stops_before_derived_data_and_is_reported_as_batch_failure() throws Exception {
        Job indexJob = job("kisEodIndexPriceSyncJob");
        given(jobLauncher.run(eq(indexJob), any())).willAnswer(invocation -> {
            JobExecution failed = new JobExecution(new JobInstance(2L, indexJob.getName()), invocation.getArgument(1));
            failed.setStatus(BatchStatus.FAILED);
            return failed;
        });

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> orchestrator.runManual("US",
                        LocalDate.of(2026, 11, 20), LocalDate.of(2026, 11, 25), "failed-source",
                        Instant.parse("2026-11-27T18:00:00Z")))
                .isInstanceOf(BatchException.class);

        verify(applicationContext, never()).getBean(eq("marketDerivedDataJob"), eq(Job.class));
    }

    @Test
    void enabled_us_run_appends_the_stock_stage_after_index_and_derived_stages() throws Exception {
        var result = orchestrator(true).runManual("US", LocalDate.of(2026, 11, 20), LocalDate.of(2026, 11, 25), null,
                Instant.parse("2026-11-27T18:00:00Z"));

        assertThat(result.stages()).extracting(MarketDataBatchOrchestrator.StageResult::jobName)
                .containsExactly("officialUsMarketCalendar", "kisEodIndexPriceSyncJob", "marketDerivedDataJob",
                        "kisEodUsStockPriceSyncJob");
        Job stockJob = job("kisEodUsStockPriceSyncJob");
        ArgumentCaptor<JobParameters> parameters = ArgumentCaptor.forClass(JobParameters.class);
        verify(jobLauncher).run(eq(stockJob), parameters.capture());
        assertThat(parameters.getValue().getString("startDate")).isEqualTo("2026-11-20");
        assertThat(parameters.getValue().getString("endDate")).isEqualTo("2026-11-25");
    }

    @Test
    void us_stock_failure_is_reported_after_index_and_derived_stages_complete() throws Exception {
        Job indexJob = job("kisEodIndexPriceSyncJob");
        Job derivedJob = job("marketDerivedDataJob");
        Job stockJob = job("kisEodUsStockPriceSyncJob");
        given(jobLauncher.run(eq(stockJob), any())).willAnswer(invocation -> {
            JobExecution failed = new JobExecution(new JobInstance(3L, stockJob.getName()), invocation.getArgument(1));
            failed.setStatus(BatchStatus.FAILED);
            return failed;
        });
        MarketDataBatchOrchestrator enabled = orchestrator(true);

        assertThatThrownBy(() -> enabled.runScheduled("US", Instant.parse("2026-01-05T22:00:00Z")))
                .isInstanceOf(BatchException.class);

        InOrder order = inOrder(jobLauncher);
        order.verify(jobLauncher).run(eq(indexJob), any());
        order.verify(jobLauncher).run(eq(derivedJob), any());
        order.verify(jobLauncher).run(eq(stockJob), any());
    }

    @Test
    void enabled_flag_does_not_change_kr_stages() {
        LocalDate session = LocalDate.of(2026, 11, 13);
        given(calendarPort.find(any(), any(LocalDate.class))).willAnswer(invocation ->
                java.util.Optional.of(calendarDay(invocation.getArgument(0), invocation.getArgument(1))));
        given(calendarPort.latestTradingDayOnOrBefore(eq("KOSPI"), any(LocalDate.class)))
                .willReturn(java.util.Optional.of(session));

        var result = orchestrator(true).runManual("KR", session, session, null, Instant.parse("2026-11-15T03:00:00Z"));

        assertThat(result.stages()).extracting(MarketDataBatchOrchestrator.StageResult::jobName)
                .doesNotContain("kisEodUsStockPriceSyncJob").endsWith("marketDerivedDataJob");
    }

    @Test
    void already_completed_source_stage_is_reported_and_later_stages_continue() throws Exception {
        Job indexJob = job("kisEodIndexPriceSyncJob");
        given(jobLauncher.run(eq(indexJob), any()))
                .willThrow(new JobInstanceAlreadyCompleteException("same source window already completed"));

        var result = orchestrator.runManual("US", LocalDate.of(2026, 11, 20), LocalDate.of(2026, 11, 25),
                "same-window", Instant.parse("2026-11-27T18:00:00Z"));

        assertThat(result.stages()).extracting(MarketDataBatchOrchestrator.StageResult::status)
                .containsExactly("COMPLETED", "ALREADY_COMPLETED", "COMPLETED");
        verify(applicationContext).getBean("marketDerivedDataJob", Job.class);
    }

    @Test
    void scheduled_run_rejects_missing_current_instant_before_starting_jobs() throws Exception {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> orchestrator.runScheduled("KR", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Current instant is required");
        verify(jobLauncher, never()).run(any(Job.class), any(JobParameters.class));
        verify(calendarPort, never()).find(any(), any());
    }

    @Test
    void invalid_market_dates_and_run_ids_are_rejected_before_job_launch() throws Exception {
        Instant afterUsClose = Instant.parse("2026-11-27T21:15:00Z");
        assertThatThrownBy(() -> orchestrator.runManual("OTHER", LocalDate.of(2026, 11, 20),
                LocalDate.of(2026, 11, 27), null, afterUsClose))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("market must be KR or US");
        assertThatThrownBy(() -> orchestrator.runManual("US", null, LocalDate.of(2026, 11, 27), null, afterUsClose))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("valid start/end date range");
        assertThatThrownBy(() -> orchestrator.runManual("US", LocalDate.of(2026, 11, 28),
                LocalDate.of(2026, 11, 28), null, afterUsClose))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no completed market session");
        assertThatThrownBy(() -> orchestrator.runManual("US", LocalDate.of(2026, 11, 20),
                LocalDate.of(2026, 11, 27), "bad/run/id", afterUsClose))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("runId");
        verify(jobLauncher, never()).run(any(Job.class), any(JobParameters.class));
    }

    @Test
    void job_launcher_conflicts_are_reported_as_batch_orchestration_failure() throws Exception {
        Job indexJob = job("kisEodIndexPriceSyncJob");
        given(jobLauncher.run(eq(indexJob), any()))
                .willThrow(new JobExecutionAlreadyRunningException("index sync already running"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> orchestrator.runManual("US",
                        LocalDate.of(2026, 11, 20), LocalDate.of(2026, 11, 25), "conflicting-run",
                        Instant.parse("2026-11-27T21:15:00Z")))
                .isInstanceOf(BatchException.class);

        verify(applicationContext, never()).getBean(eq("marketDerivedDataJob"), eq(Job.class));
        verify(marketWeatherEventPublishUseCase, never()).publishIfCompleteAndCurrent(any());
    }

    @Test
    void scheduled_kr_trading_day_after_close_publishes_weather_insights() {
        LocalDate tradingDay = LocalDate.of(2026, 11, 16);
        given(calendarPort.find(eq("KOSPI"), any(LocalDate.class))).willAnswer(invocation ->
                java.util.Optional.of(calendarDay("KOSPI", invocation.getArgument(1))));
        given(calendarPort.find(eq("KOSDAQ"), any(LocalDate.class))).willAnswer(invocation ->
                java.util.Optional.of(calendarDay("KOSDAQ", invocation.getArgument(1))));

        var result = orchestrator.runScheduled("KR", Instant.parse("2026-11-16T07:45:00Z"));

        assertThat(result.effectiveEndDate()).isEqualTo(tradingDay);
        verify(marketWeatherEventPublishUseCase).publishIfCompleteAndCurrent(tradingDay);
    }

    @Test
    void scheduled_kr_holiday_us_manual_and_already_completed_runs_do_not_publish_weather_insights() throws Exception {
        LocalDate holiday = LocalDate.of(2026, 11, 18);
        LocalDate previousSession = LocalDate.of(2026, 11, 17);
        given(calendarPort.find(eq("KOSPI"), any(LocalDate.class))).willAnswer(invocation -> {
            LocalDate date = invocation.getArgument(1);
            if (date.equals(holiday)) {
                return java.util.Optional.of(TradingCalendar.of("KOSPI", date, false, null, null, "KRX:HOLIDAY"));
            }
            return java.util.Optional.of(calendarDay("KOSPI", date));
        });
        given(calendarPort.find(eq("KOSDAQ"), any(LocalDate.class))).willAnswer(invocation -> {
            LocalDate date = invocation.getArgument(1);
            if (date.equals(holiday)) {
                return java.util.Optional.of(TradingCalendar.of("KOSDAQ", date, false, null, null, "KRX:HOLIDAY"));
            }
            return java.util.Optional.of(calendarDay("KOSDAQ", date));
        });
        given(calendarPort.latestTradingDayOnOrBefore("KOSPI", holiday.minusDays(1)))
                .willReturn(java.util.Optional.of(previousSession));
        given(calendarPort.latestTradingDayOnOrBefore("KOSPI", previousSession))
                .willReturn(java.util.Optional.of(previousSession));

        // 1. KR holiday scheduled run
        orchestrator.runScheduled("KR", Instant.parse("2026-11-18T07:45:00Z"));
        // 2. US scheduled run
        orchestrator.runScheduled("US", Instant.parse("2026-01-05T21:15:00Z"));
        // 3. KR manual backfill run
        orchestrator.runManual("KR", LocalDate.of(2026, 11, 16), LocalDate.of(2026, 11, 17),
                "kr-backfill", Instant.parse("2026-11-18T07:45:00Z"));

        verify(marketWeatherEventPublishUseCase, never()).publishIfCompleteAndCurrent(any());

        // 4. KR scheduled trading day when marketDerivedDataJob was already completed still checks idempotent publish
        Job derivedJob = job("marketDerivedDataJob");
        given(jobLauncher.run(eq(derivedJob), any()))
                .willThrow(new JobInstanceAlreadyCompleteException("already completed"));
        orchestrator.runScheduled("KR", Instant.parse("2026-11-17T07:45:00Z"));

        verify(marketWeatherEventPublishUseCase).publishIfCompleteAndCurrent(previousSession);
    }

    @Test
    void scheduled_kr_regular_session_defers_before_1530_close_and_syncs_investor_trades_at_1645() throws Exception {
        LocalDate regularDay = LocalDate.of(2026, 11, 16);
        LocalDate previousSession = LocalDate.of(2026, 11, 13);
        given(calendarPort.find(eq("KOSPI"), any(LocalDate.class))).willAnswer(invocation ->
                java.util.Optional.of(calendarDay("KOSPI", invocation.getArgument(1))));
        given(calendarPort.find(eq("KOSDAQ"), any(LocalDate.class))).willAnswer(invocation ->
                java.util.Optional.of(calendarDay("KOSDAQ", invocation.getArgument(1))));
        given(calendarPort.latestTradingDayOnOrBefore("KOSPI", regularDay.minusDays(1)))
                .willReturn(java.util.Optional.of(previousSession));

        // 15:29 KST (정규장 종료 전)에는 전일 세션만 대상
        var beforeClose = orchestrator.runScheduled("KR", Instant.parse("2026-11-16T06:29:00Z"));
        assertThat(beforeClose.effectiveEndDate()).isEqualTo(previousSession);

        // 16:45 KST (정규장 15:30 종료 후 canonical 스케줄)에는 당일 투자자·시세·지수·파생 모두 당일 실행
        var at1645 = orchestrator.runScheduled("KR", Instant.parse("2026-11-16T07:45:00Z"));
        assertThat(at1645.effectiveEndDate()).isEqualTo(regularDay);
        ArgumentCaptor<JobParameters> params = ArgumentCaptor.forClass(JobParameters.class);
        verify(jobLauncher, times(2)).run(eq(job("kisEodInvestorTradeSyncJob")), params.capture());
        assertThat(params.getAllValues().get(0).getString("targetDate")).isEqualTo(previousSession.toString());
        assertThat(params.getAllValues().get(1).getString("startDate")).isEqualTo(regularDay.toString());
        assertThat(params.getAllValues().get(1).getString("endDate")).isEqualTo(regularDay.toString());
        assertThat(params.getAllValues().get(1).getString("targetDate")).isEqualTo(regularDay.toString());
    }

    @Test
    void scheduled_kr_csat_session_does_not_run_today_at_1600_and_succeeds_at_1645_after_1630_close()
            throws Exception {
        LocalDate csatDay = LocalDate.of(2026, 11, 19);
        LocalDate previousSession = LocalDate.of(2026, 11, 18);
        ZoneId kst = ZoneId.of("Asia/Seoul");
        given(calendarPort.find(eq("KOSPI"), any(LocalDate.class))).willAnswer(invocation -> {
            LocalDate date = invocation.getArgument(1);
            if (date.equals(csatDay)) {
                return java.util.Optional.of(TradingCalendar.of("KOSPI", date, true,
                        date.atTime(LocalTime.of(10, 0)).atZone(kst).toOffsetDateTime(),
                        date.atTime(LocalTime.of(16, 30)).atZone(kst).toOffsetDateTime(),
                        "KIS:CTCA0903R|KRX:OFFICIAL_OVERRIDE"));
            }
            return java.util.Optional.of(calendarDay("KOSPI", date));
        });
        given(calendarPort.find(eq("KOSDAQ"), any(LocalDate.class))).willAnswer(invocation -> {
            LocalDate date = invocation.getArgument(1);
            if (date.equals(csatDay)) {
                return java.util.Optional.of(TradingCalendar.of("KOSDAQ", date, true,
                        date.atTime(LocalTime.of(10, 0)).atZone(kst).toOffsetDateTime(),
                        date.atTime(LocalTime.of(16, 30)).atZone(kst).toOffsetDateTime(),
                        "KIS:CTCA0903R|KRX:OFFICIAL_OVERRIDE"));
            }
            return java.util.Optional.of(calendarDay("KOSDAQ", date));
        });
        given(calendarPort.latestTradingDayOnOrBefore("KOSPI", csatDay.minusDays(1)))
                .willReturn(java.util.Optional.of(previousSession));

        // 과거 충돌 시각 16:00 KST (수능일 16:30 종료 전)에는 당일이 완료되지 않아 전일 세션을 선택
        var atLegacy1600 = orchestrator.runScheduled("KR", Instant.parse("2026-11-19T07:00:00Z"));
        assertThat(atLegacy1600.effectiveEndDate()).isEqualTo(previousSession);
        verify(marketWeatherEventPublishUseCase, never()).publishIfCompleteAndCurrent(csatDay);

        // canonical 16:45 KST (수능일 16:30 종료 후)에는 당일 투자자·시세·지수·파생 동기화 및 날씨 발행 수행
        var at1645 = orchestrator.runScheduled("KR", Instant.parse("2026-11-19T07:45:00Z"));
        assertThat(at1645.effectiveEndDate()).isEqualTo(csatDay);
        assertThat(at1645.stages()).extracting(MarketDataBatchOrchestrator.StageResult::jobName)
                .contains("kisEodInvestorTradeSyncJob");
        ArgumentCaptor<JobParameters> investorParams = ArgumentCaptor.forClass(JobParameters.class);
        verify(jobLauncher, times(2)).run(eq(job("kisEodInvestorTradeSyncJob")), investorParams.capture());
        assertThat(investorParams.getAllValues().get(1).getString("targetDate")).isEqualTo(csatDay.toString());
        verify(marketWeatherEventPublishUseCase).publishIfCompleteAndCurrent(csatDay);
    }

    @Test
    void scheduled_kr_run_at_1645_selects_the_2027_delayed_opening_day_as_completed_session() throws Exception {
        LocalDate openingDay = LocalDate.of(2027, 1, 4);
        ZoneId kst = ZoneId.of("Asia/Seoul");
        for (String market : List.of("KOSPI", "KOSDAQ")) {
            given(calendarPort.find(eq(market), any(LocalDate.class))).willAnswer(invocation -> {
                LocalDate date = invocation.getArgument(1);
                if (date.equals(openingDay)) {
                    return java.util.Optional.of(TradingCalendar.of(market, date, true,
                            date.atTime(LocalTime.of(10, 0)).atZone(kst).toOffsetDateTime(),
                            date.atTime(LocalTime.of(15, 30)).atZone(kst).toOffsetDateTime(),
                            "KIS:CTCA0903R|KRX:OFFICIAL_OVERRIDE"));
                }
                return java.util.Optional.of(calendarDay(market, date));
            });
        }

        var result = orchestrator.runScheduled("KR", Instant.parse("2027-01-04T07:45:00Z"));

        assertThat(result.effectiveEndDate()).isEqualTo(openingDay);
        assertThat(result.stages()).allSatisfy(stage -> assertThat(stage.status()).isEqualTo("COMPLETED"));
        ArgumentCaptor<JobParameters> investorParams = ArgumentCaptor.forClass(JobParameters.class);
        verify(jobLauncher).run(eq(job("kisEodInvestorTradeSyncJob")), investorParams.capture());
        assertThat(investorParams.getValue().getString("targetDate")).isEqualTo(openingDay.toString());
    }

    private static TradingCalendar calendarDay(String marketCode, LocalDate date) {
        boolean open = date.getDayOfWeek().getValue() <= 5;
        if (!open) return TradingCalendar.of(marketCode, date, false, null, null, "test");
        var openAt = date.atTime(LocalTime.of(9, 0)).atZone(ZoneId.of("Asia/Seoul")).toOffsetDateTime();
        var closeAt = date.atTime(LocalTime.of(15, 30)).atZone(ZoneId.of("Asia/Seoul")).toOffsetDateTime();
        return TradingCalendar.of(marketCode, date, true, openAt, closeAt, "test");
    }

    private MarketDataBatchOrchestrator orchestrator(boolean usStockEodEnabled) {
        return new MarketDataBatchOrchestrator(
                jobLauncher, applicationContext, calendarPort, new UsMarketCalendar(), stockPort,
                marketWeatherEventPublishUseCase, usStockEodEnabled);
    }

    private Job job(String jobName) {
        return applicationContext.getBean(jobName, Job.class);
    }
}
