package org.stockwellness.adapter.batch.benchmarkprice.config;

import java.time.LocalDate;
import java.util.Locale;
import java.util.Map;

import jakarta.persistence.EntityManagerFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecutionListener;
import org.springframework.batch.core.Step;
import org.springframework.batch.core.StepExecution;
import org.springframework.batch.core.StepExecutionListener;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.item.ExecutionContext;
import org.springframework.batch.item.ItemProcessor;
import org.springframework.batch.item.ItemStreamException;
import org.springframework.batch.item.ItemStreamReader;
import org.springframework.batch.item.database.JpaPagingItemReader;
import org.springframework.batch.item.database.builder.JpaPagingItemReaderBuilder;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.stockwellness.application.port.in.batch.NewMarketDataSyncUseCase;
import org.stockwellness.domain.stock.insight.IndexSeries;
import org.stockwellness.domain.stock.insight.MarketIndexKind;
import org.stockwellness.global.util.DateUtil;

@Configuration
@RequiredArgsConstructor
public class BenchmarkPriceBatchConfig {

    private static final String KR_PREDICATE =
            "(s.providerNamespace in ('kis.idxcode.KOSPI','kis.idxcode.KOSDAQ') "
                    + "and s.currency = 'KRW' and s.calendarMarketCode in ('KOSPI','KOSDAQ') "
                    + "and s.providerSeriesCode in ('0001','1001','2001','3003'))";

    private static final String US_PREDICATE =
            "(s.providerNamespace = 'kis.ovrs.idxcode.N' "
                    + "and s.currency = 'USD' and s.calendarMarketCode in ('NASDAQ','NYSE') "
                    + "and s.providerSeriesCode in ('SPX','NDX','.DJI'))";

    private final JobRepository jobRepository;
    private final JobExecutionListener commonJobListener;
    private final PlatformTransactionManager transactionManager;
    private final EntityManagerFactory entityManagerFactory;

    @Bean
    public Job benchmarkPriceSyncJob(Step benchmarkPriceSyncStep) {
        return new JobBuilder("benchmarkPriceSyncJob", jobRepository)
                .listener(commonJobListener)
                .start(benchmarkPriceSyncStep)
                .build();
    }

    @Bean
    public Step benchmarkPriceSyncStep(
            @Qualifier("benchmarkPriceSeriesReader") ItemStreamReader<IndexSeries> benchmarkPriceSeriesReader,
            @Qualifier("benchmarkPriceSeriesProcessor") ItemProcessor<IndexSeries, IndexSeries> benchmarkPriceSeriesProcessor,
            @Qualifier("benchmarkPriceParameterValidator") StepExecutionListener benchmarkPriceParameterValidator
    ) {
        return new StepBuilder("benchmarkPriceSyncStep", jobRepository)
                .<IndexSeries, IndexSeries>chunk(1, transactionManager)
                .reader(benchmarkPriceSeriesReader)
                .processor(benchmarkPriceSeriesProcessor)
                .writer(chunk -> {})
                .listener(benchmarkPriceParameterValidator)
                .build();
    }

    @Bean
    @StepScope
    public StepExecutionListener benchmarkPriceParameterValidator(
            @Value("#{jobParameters['startDate']}") String startDateParam,
            @Value("#{jobParameters['endDate']}") String endDateParam,
            @Value("#{jobParameters['market']}") String marketParam
    ) {
        return new StepExecutionListener() {
            @Override
            public void beforeStep(StepExecution stepExecution) {
                LocalDate startDate = parseRequiredDate(startDateParam, "startDate");
                LocalDate endDate = parseRequiredDate(endDateParam, "endDate");
                if (startDate.isAfter(endDate)) {
                    throw new IllegalArgumentException("startDate must not be after endDate");
                }
                normalizeMarket(marketParam);
            }
        };
    }

    @Bean
    @StepScope
    public ItemStreamReader<IndexSeries> benchmarkPriceSeriesReader(
            @Value("#{jobParameters['market']}") String marketParam
    ) {
        String normalizedMarket = normalizeMarket(marketParam);
        String marketPredicate = switch (normalizedMarket) {
            case "KR" -> KR_PREDICATE;
            case "US" -> US_PREDICATE;
            case "ALL" -> "(" + KR_PREDICATE + " or " + US_PREDICATE + ")";
            default -> throw new IllegalArgumentException("market must be KR, US, or ALL");
        };

        JpaPagingItemReader<IndexSeries> delegate = new JpaPagingItemReaderBuilder<IndexSeries>()
                .name("benchmarkPriceSeriesReader")
                .entityManagerFactory(entityManagerFactory)
                .pageSize(20)
                .queryString("select s from IndexSeries s join s.marketIndex i where s.provider = 'KIS' "
                        + "and s.returnBasis = 'PRICE' and s.dividendBasis = 'NONE' "
                        + "and s.active = true and s.canonical = true and i.kind = :marketKind "
                        + "and " + marketPredicate + " order by s.id")
                .parameterValues(Map.of("marketKind", MarketIndexKind.MARKET))
                .build();

        return new FailClosedBenchmarkSeriesReader(delegate, normalizedMarket);
    }

    @Bean
    @StepScope
    public ItemProcessor<IndexSeries, IndexSeries> benchmarkPriceSeriesProcessor(
            NewMarketDataSyncUseCase sync,
            @Value("#{jobParameters['startDate']}") String startDateParam,
            @Value("#{jobParameters['endDate']}") String endDateParam
    ) {
        LocalDate from = parseRequiredDate(startDateParam, "startDate");
        LocalDate to = parseRequiredDate(endDateParam, "endDate");
        if (from.isAfter(to)) {
            throw new IllegalArgumentException("startDate must not be after endDate");
        }
        return series -> {
            sync.syncIndexPrices(series, from, to);
            return series;
        };
    }

    private static LocalDate parseRequiredDate(String rawDate, String parameterName) {
        LocalDate date = DateUtil.parseFlexible(rawDate);
        if (date == null) {
            throw new IllegalArgumentException(parameterName + " is required and must be a valid date");
        }
        return date;
    }

    private static String normalizeMarket(String marketParam) {
        if (marketParam == null || marketParam.isBlank()) {
            return "ALL";
        }
        String normalized = marketParam.trim().toUpperCase(Locale.ROOT);
        if (!"KR".equals(normalized) && !"US".equals(normalized) && !"ALL".equals(normalized)) {
            throw new IllegalArgumentException("market must be KR, US, or ALL");
        }
        return normalized;
    }

    private static final class FailClosedBenchmarkSeriesReader implements ItemStreamReader<IndexSeries> {

        private final JpaPagingItemReader<IndexSeries> delegate;
        private final String market;
        private boolean hasReadAny;

        private FailClosedBenchmarkSeriesReader(JpaPagingItemReader<IndexSeries> delegate, String market) {
            this.delegate = delegate;
            this.market = market;
        }

        @Override
        public IndexSeries read() throws Exception {
            IndexSeries next = delegate.read();
            if (next != null) {
                hasReadAny = true;
                return next;
            }
            if (!hasReadAny) {
                throw new IllegalStateException("동기화 대상 canonical 벤치마크 IndexSeries가 없습니다. market=" + market);
            }
            return null;
        }

        @Override
        public void open(ExecutionContext executionContext) throws ItemStreamException {
            delegate.open(executionContext);
        }

        @Override
        public void update(ExecutionContext executionContext) throws ItemStreamException {
            delegate.update(executionContext);
        }

        @Override
        public void close() throws ItemStreamException {
            delegate.close();
        }
    }
}
