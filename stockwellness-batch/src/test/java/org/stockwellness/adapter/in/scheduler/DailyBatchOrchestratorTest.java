package org.stockwellness.adapter.in.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.time.LocalDate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobInstance;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.launch.JobLauncher;
import org.stockwellness.batch.support.exception.BatchException;
import org.stockwellness.global.error.ErrorCode;

@ExtendWith(MockitoExtension.class)
class DailyBatchOrchestratorTest {

    @Mock private JobLauncher jobLauncher;
    @Mock private Job stockMasterSyncJob;
    @Mock private Job dailyStockPriceBatchJob;
    @Mock private Job stockInvestorTradeDetailJob;
    @Mock private Job sectorEodJob;
    @Mock private Job benchmarkPriceSyncJob;
    @Mock private MarketDataBatchOrchestrator marketDataBatchOrchestrator;

    private DailyBatchOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        orchestrator = new DailyBatchOrchestrator(
                jobLauncher,
                stockMasterSyncJob,
                dailyStockPriceBatchJob,
                stockInvestorTradeDetailJob,
                sectorEodJob,
                benchmarkPriceSyncJob,
                marketDataBatchOrchestrator
        );
    }

    @Test
    @DisplayName("runDailyMarketSync()는 canonical KR/US 시장 데이터 오케스트레이션을 순서대로 위임하고 실패를 전파한다")
    void runDailyMarketSync_delegatesToCanonicalMarketOrchestratorAndPropagatesFailure() {
        orchestrator.runDailyMarketSync();

        InOrder order = inOrder(marketDataBatchOrchestrator);
        order.verify(marketDataBatchOrchestrator).runScheduled("KR");
        order.verify(marketDataBatchOrchestrator).runScheduled("US");

        given(marketDataBatchOrchestrator.runScheduled("KR"))
                .willThrow(new BatchException(ErrorCode.BATCH_ORCHESTRATION_FAILED));

        assertThatThrownBy(() -> orchestrator.runDailyMarketSync())
                .isInstanceOf(BatchException.class);
    }

    @Test
    @DisplayName("명시적 기간의 runDailyMarketSync(start, end)는 유효한 날짜를 전달하고 실패 시 fail-closed 예외를 던진다")
    void runDailyMarketSyncWithRange_validatesDatesAndFailsClosed() throws Exception {
        LocalDate start = LocalDate.of(2026, 11, 12);
        LocalDate end = LocalDate.of(2026, 11, 13);

        JobExecution completed = new JobExecution(new JobInstance(1L, "benchmarkPriceSyncJob"), new JobParameters());
        completed.setStatus(BatchStatus.COMPLETED);
        given(jobLauncher.run(eq(benchmarkPriceSyncJob), any(JobParameters.class))).willReturn(completed);

        orchestrator.runDailyMarketSync(start, end);

        ArgumentCaptor<JobParameters> paramsCaptor = ArgumentCaptor.forClass(JobParameters.class);
        verify(jobLauncher).run(eq(benchmarkPriceSyncJob), paramsCaptor.capture());
        assertThat(paramsCaptor.getValue().getString("startDate")).isEqualTo("20261112");
        assertThat(paramsCaptor.getValue().getString("endDate")).isEqualTo("20261113");

        JobExecution failed = new JobExecution(new JobInstance(2L, "benchmarkPriceSyncJob"), new JobParameters());
        failed.setStatus(BatchStatus.FAILED);
        given(jobLauncher.run(eq(benchmarkPriceSyncJob), any(JobParameters.class))).willReturn(failed);

        assertThatThrownBy(() -> orchestrator.runDailyMarketSync(start, end))
                .isInstanceOfSatisfying(BatchException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(ErrorCode.BATCH_ORCHESTRATION_FAILED));
    }

    @Test
    @DisplayName("runDailyMarketSync(start, end)는 STOPPED나 null 실행 결과도 미완료로 간주해 fail-closed 예외를 던진다")
    void runDailyMarketSyncWithRange_treatsNonCompletedStatusAsFailure() throws Exception {
        LocalDate start = LocalDate.of(2026, 11, 12);
        LocalDate end = LocalDate.of(2026, 11, 13);

        JobExecution stopped = new JobExecution(new JobInstance(3L, "benchmarkPriceSyncJob"), new JobParameters());
        stopped.setStatus(BatchStatus.STOPPED);
        given(jobLauncher.run(eq(benchmarkPriceSyncJob), any(JobParameters.class))).willReturn(stopped);

        assertThatThrownBy(() -> orchestrator.runDailyMarketSync(start, end))
                .isInstanceOfSatisfying(BatchException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(ErrorCode.BATCH_ORCHESTRATION_FAILED));

        given(jobLauncher.run(eq(benchmarkPriceSyncJob), any(JobParameters.class))).willReturn(null);

        assertThatThrownBy(() -> orchestrator.runDailyMarketSync(start, end))
                .isInstanceOfSatisfying(BatchException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(ErrorCode.BATCH_ORCHESTRATION_FAILED));
    }

    @Test
    @DisplayName("runDailyMarketSync(start, end)는 null 또는 역전 날짜를 거부한다")
    void runDailyMarketSyncWithRange_rejectsInvalidDates() throws Exception {
        assertThatThrownBy(() -> orchestrator.runDailyMarketSync(null, LocalDate.of(2026, 11, 13)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> orchestrator.runDailyMarketSync(LocalDate.of(2026, 11, 13), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> orchestrator.runDailyMarketSync(
                LocalDate.of(2026, 11, 14), LocalDate.of(2026, 11, 13)))
                .isInstanceOf(IllegalArgumentException.class);

        verify(jobLauncher, never()).run(any(), any());
    }
}
