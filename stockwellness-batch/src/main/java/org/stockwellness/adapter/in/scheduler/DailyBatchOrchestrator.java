package org.stockwellness.adapter.in.scheduler;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.stereotype.Component;
import org.stockwellness.batch.support.exception.BatchException;
import org.stockwellness.global.error.ErrorCode;
import org.stockwellness.global.util.DateUtil;

@Slf4j
@Component
@RequiredArgsConstructor
public class DailyBatchOrchestrator {

    private final JobLauncher jobLauncher;
    private final Job stockMasterSyncJob;
    private final Job dailyStockPriceBatchJob;
    private final Job stockInvestorTradeDetailJob;
    private final Job sectorEodJob;
    private final Job benchmarkPriceSyncJob;
    private final MarketDataBatchOrchestrator marketDataBatchOrchestrator;
    private final DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyyMMdd");

    /**
     * 1. 주식 종목 동기화 <br>
     * 2. 기관, 외인 거래 내역 동기화 <br>
     * 3. 주식 가격 정보 및 기술 지표 동기화 <br>
     */
    public void runDailyStockSync() {
        runDailyStockSync(DateUtil.today());
    }

    public void runDailyStockSync(LocalDate targetDate) {
        try {
            JobExecution stockSync = executeJob(stockMasterSyncJob, targetDate);
            if (isFailed(stockSync)) return;

            JobExecution stockPriceSync = executeJob(dailyStockPriceBatchJob, targetDate);
            if (isFailed(stockPriceSync)) return;

            JobExecution stockInvestorTradeDetailSync = executeJob(stockInvestorTradeDetailJob, targetDate);
            if (isFailed(stockInvestorTradeDetailSync)) return;
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    /**
     * 1. 종목 기술지표 동기화 <br>
     * 2. 시장/업종 기술지표와 날씨 동기화
     */
    public void runDailySectorInsightSync() {
        try {
            JobExecution sectorSync = executeJob(sectorEodJob);
            if (isFailed(sectorSync)) return;
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    /**
     * 벤치마크 정보 동기화: canonical KR/US 시장 데이터 오케스트레이션으로 위임한다.
     */
    public void runDailyMarketSync() {
        marketDataBatchOrchestrator.runScheduled("KR");
        marketDataBatchOrchestrator.runScheduled("US");
    }

    /**
     * 명시적 기간의 벤치마크 동기화 실행 (fail-closed)
     */
    public void runDailyMarketSync(LocalDate startDate, LocalDate endDate) {
        if (startDate == null || endDate == null || startDate.isAfter(endDate)) {
            throw new IllegalArgumentException("A valid benchmark sync date range is required");
        }
        try {
            JobParameters params = new JobParametersBuilder()
                    .addLocalDateTime("runTime", LocalDateTime.now())
                    .addString("startDate", startDate.format(formatter))
                    .addString("endDate", endDate.format(formatter))
                    .toJobParameters();
            JobExecution benchmarkSync = jobLauncher.run(benchmarkPriceSyncJob, params);
            if (benchmarkSync == null || benchmarkSync.getStatus() != BatchStatus.COMPLETED) {
                log.error("Benchmark sync did not complete. startDate={}, endDate={}, status={}",
                        startDate, endDate, benchmarkSync != null ? benchmarkSync.getStatus() : null);
                throw new BatchException(ErrorCode.BATCH_ORCHESTRATION_FAILED);
            }
        } catch (BatchException e) {
            throw e;
        } catch (Exception e) {
            log.error("Benchmark sync execution failed. startDate={}, endDate={}", startDate, endDate, e);
            throw new BatchException(ErrorCode.BATCH_ORCHESTRATION_FAILED);
        }
    }

    private JobExecution executeJob(Job job) throws Exception {
        return executeJob(job, DateUtil.today());
    }

    private JobExecution executeJob(Job job, LocalDate targetDate) throws Exception {
        JobParameters params = new JobParametersBuilder()
                .addLocalDateTime("runTime", LocalDateTime.now()) // 매번 새로운 JobInstance 생성을 위함
                .addString("publishEvent", "true")
                .addString("startDate", targetDate.minusDays(7).format(formatter))
                .addString("endDate", targetDate.format(formatter))
                .addString("targetDate", targetDate.format(formatter))
                .toJobParameters();

        return jobLauncher.run(job, params);
    }

    private boolean isFailed(JobExecution execution) {
        if (execution.getStatus().isUnsuccessful()) {
            log.error("Job {} failed. Stopping workflow. Status: {}",
                    execution.getJobInstance().getJobName(), execution.getStatus());
            return true;
        }
        return false;
    }
}
