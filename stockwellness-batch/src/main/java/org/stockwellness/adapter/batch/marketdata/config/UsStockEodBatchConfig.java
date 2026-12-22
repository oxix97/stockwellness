package org.stockwellness.adapter.batch.marketdata.config;

import java.time.LocalDate;

import lombok.RequiredArgsConstructor;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.Step;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.stockwellness.application.service.batch.UsStockEodSyncService;

@Configuration
@RequiredArgsConstructor
public class UsStockEodBatchConfig {
    private final JobRepository jobRepository;
    private final PlatformTransactionManager transactionManager;

    @Bean
    public Job kisEodUsStockPriceSyncJob(@Qualifier("kisEodUsStockPriceStep") Step kisEodUsStockPriceStep) {
        return new JobBuilder("kisEodUsStockPriceSyncJob", jobRepository).start(kisEodUsStockPriceStep).build();
    }

    @Bean
    public Step kisEodUsStockPriceStep(@Qualifier("kisEodUsStockPriceTasklet") Tasklet kisEodUsStockPriceTasklet) {
        return new StepBuilder("kisEodUsStockPriceStep", jobRepository)
                .tasklet(kisEodUsStockPriceTasklet, transactionManager).build();
    }

    @Bean
    @StepScope
    public Tasklet kisEodUsStockPriceTasklet(UsStockEodSyncService sync,
            @Value("#{jobParameters['startDate']}") String startDate,
            @Value("#{jobParameters['endDate']}") String endDate) {
        LocalDate from = LocalDate.parse(startDate);
        LocalDate to = LocalDate.parse(endDate);
        return (contribution, context) -> {
            sync.syncPrices(from, to);
            return RepeatStatus.FINISHED;
        };
    }
}
