package org.stockwellness.batch.job.stockmaster.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.RestTemplate;
import org.stockwellness.application.port.out.notification.NotificationPort;
import org.stockwellness.adapter.out.external.kis.dto.KisDailyPriceDetail;
import org.stockwellness.adapter.out.external.kis.dto.KisDailySectorDetail;
import org.stockwellness.adapter.out.external.kis.client.KisMasterClient;
import org.stockwellness.batch.job.stockmaster.support.StockMasterArchiveFixture;
import org.stockwellness.adapter.out.external.kis.adapter.KisDailyPriceAdapter;
import org.stockwellness.adapter.out.persistence.stock.repository.IndexSeriesRepository;
import org.stockwellness.adapter.out.persistence.stock.repository.StockRepository;
import org.stockwellness.adapter.out.persistence.stock.repository.MarketIndexRepository;
import org.stockwellness.domain.stock.Currency;
import org.stockwellness.domain.stock.MarketType;
import org.stockwellness.domain.stock.Stock;
import org.stockwellness.domain.stock.StockStatus;
import org.stockwellness.domain.stock.insight.IndexSeries;
import org.stockwellness.domain.stock.insight.MarketIndex;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

@EnabledIfEnvironmentVariable(named = "SW_ENABLE_STOCKMASTER_V1_TEST", matches = "true")
@SpringBootTest
@ActiveProfiles("test")
@Import(StockMasterSyncJobPostgresV1Test.DisposablePostgres.class)
@DirtiesContext
@TestPropertySource(properties = {
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.sql.init.mode=never",
        "spring.kafka.listener.auto-startup=false",
        "spring.batch.jdbc.initialize-schema=never",
        "spring.batch.job.enabled=false"
})
class StockMasterSyncJobPostgresV1Test {

    @Autowired
    private JobLauncher jobLauncher;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoBean
    private KisMasterClient kisMasterClient;

    @MockitoBean
    private NotificationPort notificationPort;

    @MockitoBean
    private RestTemplate restTemplate;

    @MockitoBean
    private KafkaTemplate<String, Object> kafkaTemplate;

    @MockitoBean
    private LettuceConnectionFactory redisConnectionFactory;

    @MockitoBean
    private KisDailyPriceAdapter kisDailyPriceAdapter;

    @Autowired
    private StockRepository stockRepository;

    @Autowired
    private MarketIndexRepository marketIndexRepository;

    @Autowired
    private IndexSeriesRepository indexSeriesRepository;

    @Autowired
    @Qualifier("stockMasterSyncJob")
    private Job stockMasterSyncJob;

    @Autowired
    @Qualifier("kisEodStockPriceSyncJob")
    private Job kisEodStockPriceSyncJob;

    @Autowired
    @Qualifier("kisEodIndexPriceSyncJob")
    private Job kisEodIndexPriceSyncJob;

    @Test
    void runsStockMasterJobAgainstTheV1BatchSchema() throws Exception {
        given(kisMasterClient.downloadKospiMasterArchive()).willReturn(StockMasterArchiveFixture.kospi(List.of(
                new StockMasterArchiveFixture.Row("005930", "KR7005930003", "삼성전자"))));
        given(kisMasterClient.downloadKosdaqMasterArchive()).willReturn(StockMasterArchiveFixture.kosdaq(List.of(
                new StockMasterArchiveFixture.Row("035900", "KR7035900000", "JYP Ent."))));

        JobExecution execution = jobLauncher.run(stockMasterSyncJob,
                new JobParametersBuilder().addString("testRunId", UUID.randomUUID().toString()).toJobParameters());

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM batch_job_execution WHERE job_execution_id = ?",
                Integer.class, execution.getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM batch_step_execution WHERE job_execution_id = ?",
                Integer.class, execution.getId())).isPositive();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM stock WHERE ticker IN ('005930', '035900')", Integer.class))
                .isEqualTo(2);
    }

    @Test
    void persistsMockedEodPricesThroughTheV1Schema() throws Exception {
        Stock stock = stockRepository.saveAndFlush(Stock.of("000660", "KR7000660001", "SK하이닉스",
                MarketType.KOSPI, Currency.KRW, null, StockStatus.ACTIVE));
        jdbc.update("UPDATE stock SET group_code = 'ST' WHERE id = ?", stock.getId());
        var tradeDate = LocalDate.of(2026, 10, 2);
        var missingQuoteDate = tradeDate.plusDays(3);
        insertTradingDay(tradeDate);
        jdbc.update("""
                INSERT INTO trading_calendar (market_code, trade_date, is_trading_day, source)
                VALUES ('KOSPI', ?, false, 'V1-test'), ('KOSPI', ?, false, 'V1-test')
                """, tradeDate.plusDays(1), tradeDate.plusDays(2));
        insertTradingDay(missingQuoteDate);
        var firstQuote = stockQuote(tradeDate);
        var recoveredQuote = stockQuote(missingQuoteDate);
        given(kisDailyPriceAdapter.fetchDailyPrices(any(), any(), any()))
                .willReturn(List.of(firstQuote), List.of(firstQuote, recoveredQuote));
        given(kisDailyPriceAdapter.fetchAdjustedDailyPrices(any(), any(), any())).willReturn(List.of());

        JobExecution execution = jobLauncher.run(kisEodStockPriceSyncJob,
                eodParameters(tradeDate, missingQuoteDate).addString("ticker", stock.getTicker()).toJobParameters());

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(jdbc.queryForObject("""
                SELECT close_price FROM stock_price_daily WHERE stock_id = ? AND trade_date = ? AND quote_scope = 'KRX'
                """, BigDecimal.class, stock.getId(), tradeDate)).isEqualByComparingTo("105.0000");
        assertThat(stockStatus(stock.getId(), tradeDate)).isEqualTo("FINAL");
        assertThat(stockStatus(stock.getId(), missingQuoteDate)).isEqualTo("INCOMPLETE");

        JobExecution replay = jobLauncher.run(kisEodStockPriceSyncJob,
                eodParameters(tradeDate, missingQuoteDate).addString("ticker", stock.getTicker()).toJobParameters());

        assertThat(replay.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(stockStatus(stock.getId(), missingQuoteDate)).isEqualTo("FINAL");
        assertThat(jdbc.queryForObject("""
                SELECT revision FROM stock_price_daily WHERE stock_id = ? AND trade_date = ? AND quote_scope = 'KRX'
                """, Integer.class, stock.getId(), tradeDate)).isEqualTo(1);
    }

    @Test
    void persistsMockedEodIndexPricesThroughTheV1Schema() throws Exception {
        MarketIndex index = marketIndexRepository.saveAndFlush(MarketIndex.of("0001", "KOSPI", "0"));
        IndexSeries series = indexSeriesRepository.saveAndFlush(new IndexSeries(index, "KIS", "kis.idxcode.KOSPI",
                "0001", "KOSPI", "PRICE", "NONE", "KRW", true));
        var tradeDate = LocalDate.of(2026, 10, 6);
        insertTradingDay(tradeDate);
        given(kisDailyPriceAdapter.fetchRawIndexDailyPrices(any(), any(), any())).willReturn(List.of(
                new KisDailySectorDetail("20261006", "105.00", "0", "3", "0", "1000", "105000",
                        "100.00", "110.00", "90.00")));

        JobExecution execution = jobLauncher.run(kisEodIndexPriceSyncJob,
                eodParameters(tradeDate, tradeDate).toJobParameters());

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(jdbc.queryForObject("SELECT close_value FROM index_daily WHERE series_id = ? AND trade_date = ?",
                BigDecimal.class, series.getId(), tradeDate)).isEqualByComparingTo("105.0000");
        assertThat(jdbc.queryForObject("SELECT price_status FROM index_daily WHERE series_id = ? AND trade_date = ?",
                String.class, series.getId(), tradeDate)).isEqualTo("FINAL");
    }

    private static JobParametersBuilder eodParameters(LocalDate startDate, LocalDate endDate) {
        return new JobParametersBuilder()
                .addString("startDate", startDate.toString())
                .addString("endDate", endDate.toString())
                .addString("testRunId", UUID.randomUUID().toString());
    }

    private static KisDailyPriceDetail stockQuote(LocalDate date) {
        return new KisDailyPriceDetail(date, new BigDecimal("100"), new BigDecimal("110"),
                new BigDecimal("90"), new BigDecimal("105"), 1000L,
                new BigDecimal("105000"), null, null, "N", null, null, null);
    }

    private String stockStatus(long id, LocalDate date) {
        return jdbc.queryForObject("""
                SELECT data_status FROM stock_price_daily WHERE stock_id = ? AND trade_date = ? AND quote_scope = 'KRX'
                """, String.class, id, date);
    }

    private void insertTradingDay(LocalDate date) {
        jdbc.update("""
                INSERT INTO trading_calendar (market_code, trade_date, is_trading_day, opens_at, closes_at, source)
                VALUES ('KOSPI', ?, true,
                    (CAST(? AS date) + TIME '09:00') AT TIME ZONE 'Asia/Seoul',
                    (CAST(? AS date) + TIME '15:30') AT TIME ZONE 'Asia/Seoul', 'V1-test')
                """, date, date, date);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class DisposablePostgres {
        private static final String V1 = "db/manual/2026-11-11-redesign/";

        @Bean
        Clock stockmasterTestClock() {
            return Clock.fixed(Instant.parse("2026-12-01T06:00:00Z"), ZoneOffset.UTC);
        }

        @Bean(initMethod = "start", destroyMethod = "stop")
        PostgreSQLContainer<?> stockmasterPostgres() {
            // The image runs these with psql in a new database, including the SQL DO blocks.
            return new PostgreSQLContainer<>("postgres:15-alpine")
                    .withDatabaseName("stockwellness_stockmaster_test")
                    .withUsername("stockmaster_test")
                    .withPassword("stockmaster-test-only")
                    .withCopyFileToContainer(MountableFile.forClasspathResource(V1 + "00-preflight.sql"),
                            "/docker-entrypoint-initdb.d/00-preflight.sql")
                    .withCopyFileToContainer(MountableFile.forClasspathResource(V1 + "02-schema.sql"),
                            "/docker-entrypoint-initdb.d/02-schema.sql")
                    .withCopyFileToContainer(MountableFile.forClasspathResource(V1 + "03-batch-metadata.sql"),
                            "/docker-entrypoint-initdb.d/03-batch-metadata.sql")
                    .withCopyFileToContainer(MountableFile.forClasspathResource(V1 + "04-reference-data.sql"),
                            "/docker-entrypoint-initdb.d/04-reference-data.sql")
                    .withCopyFileToContainer(MountableFile.forClasspathResource(V1 + "05-verify.sql"),
                            "/docker-entrypoint-initdb.d/05-verify.sql");
        }

        @Bean(destroyMethod = "close")
        HikariDataSource dataSource(PostgreSQLContainer<?> stockmasterPostgres) {
            // Never resolve external JDBC URLs, credentials or connection pools.
            HikariDataSource dataSource = new HikariDataSource();
            dataSource.setJdbcUrl(stockmasterPostgres.getJdbcUrl());
            dataSource.setUsername(stockmasterPostgres.getUsername());
            dataSource.setPassword(stockmasterPostgres.getPassword());
            return dataSource;
        }
    }
}
