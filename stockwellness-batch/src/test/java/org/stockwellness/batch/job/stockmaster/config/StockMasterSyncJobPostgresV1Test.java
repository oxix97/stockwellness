package org.stockwellness.batch.job.stockmaster.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.ArgumentMatchers.any;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.stockwellness.adapter.out.external.kis.dto.KisDailyPriceDetail;
import org.stockwellness.adapter.out.external.kis.dto.KisDailySectorDetail;
import org.stockwellness.adapter.out.external.kis.client.KisMasterClient;
import org.stockwellness.batch.job.stockmaster.support.StockMasterArchiveFixture;
import org.stockwellness.adapter.out.external.kis.adapter.KisDailyPriceAdapter;
import org.stockwellness.adapter.out.persistence.stock.repository.StockRepository;
import org.stockwellness.adapter.out.persistence.stock.repository.MarketIndexRepository;
import org.stockwellness.domain.stock.Currency;
import org.stockwellness.domain.stock.MarketType;
import org.stockwellness.domain.stock.Stock;
import org.stockwellness.domain.stock.StockStatus;
import org.stockwellness.domain.stock.insight.MarketIndex;
import org.stockwellness.support.BatchIntegrationTestSupport;

@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "TEST_POSTGRES_URL", matches = "jdbc:postgresql://.+")
@TestPropertySource(properties = {
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.batch.jdbc.initialize-schema=never",
        "spring.batch.job.enabled=false"
})
class StockMasterSyncJobPostgresV1Test extends BatchIntegrationTestSupport {

    @Autowired
    private JobLauncher jobLauncher;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private KisMasterClient kisMasterClient;

    @MockitoBean
    private KisDailyPriceAdapter kisDailyPriceAdapter;

    @Autowired
    private StockRepository stockRepository;

    @Autowired
    private MarketIndexRepository marketIndexRepository;

    @Autowired
    @Qualifier("stockMasterSyncJob")
    private Job stockMasterSyncJob;

    @Autowired
    @Qualifier("kisEodStockPriceSyncJob")
    private Job kisEodStockPriceSyncJob;

    @Autowired
    @Qualifier("kisEodIndexPriceSyncJob")
    private Job kisEodIndexPriceSyncJob;

    @DynamicPropertySource
    static void configurePostgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> requiredEnvironment("TEST_POSTGRES_URL"));
        registry.add("spring.datasource.username", () -> requiredEnvironment("TEST_POSTGRES_USERNAME"));
        registry.add("spring.datasource.password", () -> requiredEnvironment("TEST_POSTGRES_PASSWORD"));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @Test
    void runsStockMasterJobAgainstTheV1BatchSchema() throws Exception {
        insertMarkets();
        given(kisMasterClient.downloadKospiMasterArchive()).willReturn(StockMasterArchiveFixture.kospi(List.of(
                new StockMasterArchiveFixture.Row("005930", "KR7005930003", "삼성전자"))));
        given(kisMasterClient.downloadKosdaqMasterArchive()).willReturn(StockMasterArchiveFixture.kosdaq(List.of(
                new StockMasterArchiveFixture.Row("035900", "KR7035900000", "JYP Ent."))));

        JobExecution execution = jobLauncher.run(stockMasterSyncJob,
                new JobParametersBuilder().addString("testRunId", UUID.randomUUID().toString()).toJobParameters());

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM batch_job_execution", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM batch_step_execution", Integer.class)).isPositive();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM stock WHERE ticker IN ('005930', '035900')", Integer.class))
                .isEqualTo(2);
    }

    @Test
    void persistsMockedEodPricesThroughTheV1Schema() throws Exception {
        insertMarkets();
        Stock stock = stockRepository.saveAndFlush(Stock.of("005930", "KR7005930003", "삼성전자",
                MarketType.KOSPI, Currency.KRW, null, StockStatus.ACTIVE));
        var tradeDate = java.time.LocalDate.of(2026, 10, 2);
        var missingQuoteDate = tradeDate.plusDays(3);
        jdbc.update("""
                INSERT INTO trading_calendar (market_code, trade_date, is_trading_day, source) VALUES
                    (?, ?, true, ?), (?, ?, false, ?), (?, ?, false, ?), (?, ?, true, ?)
                """, "KOSPI", tradeDate, "V1-test", "KOSPI", tradeDate.plusDays(1), "V1-test",
                "KOSPI", tradeDate.plusDays(2), "V1-test", "KOSPI", missingQuoteDate, "V1-test");
        given(kisDailyPriceAdapter.fetchDailyPrices(any(), any(), any())).willReturn(List.of(new KisDailyPriceDetail(
                tradeDate, new java.math.BigDecimal("100"), new java.math.BigDecimal("110"),
                new java.math.BigDecimal("90"), new java.math.BigDecimal("105"), 1000L,
                new java.math.BigDecimal("105000"), null, null, "N", null, null, null)));

        JobExecution execution = jobLauncher.run(kisEodStockPriceSyncJob, eodParameters(tradeDate, missingQuoteDate));

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(jdbc.queryForObject("SELECT close_price FROM stock_price_eod WHERE stock_id = ? AND trade_date = ?",
                java.math.BigDecimal.class, stock.getId(), tradeDate)).isEqualByComparingTo("105.0000");
        assertThat(jdbc.queryForObject("SELECT data_status FROM stock_price_eod WHERE stock_id = ? AND trade_date = ?",
                String.class, stock.getId(), tradeDate)).isEqualTo("PROVISIONAL");
        assertThat(jdbc.queryForObject("SELECT data_status FROM stock_price_eod WHERE stock_id = ? AND trade_date = ?",
                String.class, stock.getId(), missingQuoteDate)).isEqualTo("INCOMPLETE");

        JobExecution replay = jobLauncher.run(kisEodStockPriceSyncJob, eodParameters(tradeDate, missingQuoteDate));

        assertThat(replay.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(jdbc.queryForObject("SELECT data_revision FROM stock_price_eod WHERE stock_id = ? AND trade_date = ?",
                Integer.class, stock.getId(), tradeDate)).isEqualTo(1);
    }

    @Test
    void persistsMockedEodIndexPricesThroughTheV1Schema() throws Exception {
        insertMarkets();
        MarketIndex index = marketIndexRepository.saveAndFlush(MarketIndex.of("0001", "KOSPI", "0"));
        var tradeDate = java.time.LocalDate.of(2026, 10, 2);
        jdbc.update("INSERT INTO trading_calendar (market_code, trade_date, is_trading_day, source) VALUES (?, ?, true, ?)",
                "KOSPI", tradeDate, "V1-test");
        given(kisDailyPriceAdapter.fetchRawIndexDailyPrices(any(), any(), any())).willReturn(List.of(
                new KisDailySectorDetail("20261002", "105.00", "0", "3", "0", "1000", "105000",
                        "100.00", "110.00", "90.00")));

        JobExecution execution = jobLauncher.run(kisEodIndexPriceSyncJob, eodParameters(tradeDate, tradeDate));

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(jdbc.queryForObject("SELECT close_price FROM index_daily WHERE index_id = ? AND trade_date = ?",
                java.math.BigDecimal.class, index.getId(), tradeDate)).isEqualByComparingTo("105.0000");
        assertThat(jdbc.queryForObject("SELECT price_status FROM index_daily WHERE index_id = ? AND trade_date = ?",
                String.class, index.getId(), tradeDate)).isEqualTo("PROVISIONAL");
    }

    private static org.springframework.batch.core.JobParameters eodParameters(
            java.time.LocalDate startDate, java.time.LocalDate endDate) {
        return new JobParametersBuilder()
                .addString("startDate", startDate.toString())
                .addString("endDate", endDate.toString())
                .addString("testRunId", UUID.randomUUID().toString())
                .toJobParameters();
    }

    private void insertMarkets() {
        jdbc.update("""
                INSERT INTO market (code, name, country_code, currency, timezone) VALUES
                    ('KOSPI', '코스피', 'KR', 'KRW', 'Asia/Seoul'),
                    ('KOSDAQ', '코스닥', 'KR', 'KRW', 'Asia/Seoul'),
                    ('NASDAQ', 'NASDAQ', 'US', 'USD', 'America/New_York'),
                    ('NYSE', 'NYSE', 'US', 'USD', 'America/New_York'),
                    ('AMEX', 'AMEX', 'US', 'USD', 'America/New_York')
                ON CONFLICT (code) DO NOTHING
                """);
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " must point to a disposable PostgreSQL database migrated with V1");
        }
        return value;
    }
}
