package org.stockwellness.application.service.batch;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Function;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.stockwellness.adapter.out.external.kis.dto.KisOverseasStockDailyPrice;
import org.stockwellness.adapter.out.persistence.stock.EodStockPriceAdapter;
import org.stockwellness.adapter.out.persistence.stock.SectorLeadingStockAdapter;
import org.stockwellness.adapter.out.persistence.stock.StockAdapter;
import org.stockwellness.adapter.out.persistence.stock.StockPriceReadAdapter;
import org.stockwellness.adapter.out.persistence.stock.repository.StockRepository;
import org.stockwellness.application.port.out.external.kis.KisDailyPricePort;
import org.stockwellness.application.port.out.outbox.OutboxPort;
import org.stockwellness.application.service.marketdata.UsMarketCalendar;
import org.stockwellness.config.JpaConfig;
import org.stockwellness.config.QueryDslConfig;
import org.stockwellness.domain.outbox.OutboxEvent;
import org.stockwellness.domain.stock.Stock;
import org.stockwellness.domain.stock.TradingCalendar;
import org.stockwellness.support.ManualSqlTestSupport;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=validate")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers(disabledWithoutDocker = true)
@EntityScan(basePackageClasses = {Stock.class, OutboxEvent.class})
@EnableJpaRepositories(basePackageClasses = StockRepository.class)
@Import({EodStockPriceAdapter.class, StockAdapter.class, StockPriceReadAdapter.class, SectorLeadingStockAdapter.class,
        QueryDslConfig.class, JpaConfig.class, UsStockEodSyncPostgresTest.JacksonTestConfig.class})
class UsStockEodSyncPostgresTest {
    @TestConfiguration(proxyBeanMethods = false)
    static class JacksonTestConfig {
        @Bean ObjectMapper objectMapper() {
            return new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        }
    }

    private static final LocalDate END = LocalDate.of(2026, 12, 21);
    private static final UsMarketCalendar CALENDAR = new UsMarketCalendar();
    private static final List<LocalDate> SESSIONS = CALENDAR
            .calendarDays("NYSE", LocalDate.of(2025, 1, 1), END).stream()
            .filter(TradingCalendar::isTradingDay).map(TradingCalendar::getTradeDate).toList();

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        ManualSqlTestSupport.initializeRedesignedPostgres(
                new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @Autowired EodStockPriceAdapter eodStockPriceAdapter;
    @Autowired StockAdapter stockAdapter;
    @Autowired StockPriceReadAdapter stockPriceReadAdapter;
    @Autowired SectorLeadingStockAdapter sectorLeadingStockAdapter;
    @Autowired StockRepository stockRepository;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean OutboxPort outboxPort;
    @MockitoBean KisDailyPricePort kisDailyPricePort;

    private Function<LocalDate, List<KisOverseasStockDailyPrice>> aapl = baseDate -> page(baseDate, null);
    private UsStockEodSyncService service;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM stock_price_daily");
        jdbc.update("DELETE FROM stock");
        given(kisDailyPricePort.fetchOverseasStockDailyPrices(any(), any())).willAnswer(invocation -> {
            Stock stock = invocation.getArgument(0);
            LocalDate baseDate = invocation.getArgument(1);
            return "AAPL".equals(stock.getTicker()) ? aapl.apply(baseDate) : page(baseDate, null);
        });
        service = new UsStockEodSyncService(kisDailyPricePort, stockAdapter, eodStockPriceAdapter, CALENDAR,
                Clock.fixed(Instant.parse("2026-12-21T22:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    void loading_252_sessions_twice_keeps_one_row_per_session_and_revision_one() {
        LocalDate start = SESSIONS.get(SESSIONS.size() - 252);

        service.syncPrices(start, END);
        service.syncPrices(start, END);

        assertThat(count("SELECT count(*) FROM stock")).isEqualTo(30);
        assertThat(count("SELECT count(*) FROM stock_price_daily")).isEqualTo(30 * 252);
        assertThat(count("""
                SELECT count(*) FROM stock_price_daily
                WHERE revision = 1 AND data_status = 'FINAL' AND quote_scope = 'REGULAR' AND trading_amount IS NULL
                """)).isEqualTo(30 * 252);
        assertThat(count("SELECT count(*) FROM stock_price_adjustment")).isZero();
        verify(outboxPort, never()).save(any());
    }

    @Test
    void a_changed_close_raises_only_that_row_revision() {
        LocalDate corrected = LocalDate.of(2026, 12, 17);
        service.syncPrices(END, END);
        aapl = baseDate -> page(baseDate, corrected);

        service.syncPrices(END, END);

        assertThat(count("SELECT count(*) FROM stock_price_daily")).isEqualTo(30 * 5);
        assertThat(jdbc.queryForMap("""
                SELECT s.ticker, p.trade_date, p.close_price, p.revision
                FROM stock_price_daily p JOIN stock s ON s.id = p.stock_id WHERE p.revision <> 1
                """))
                .containsEntry("ticker", "AAPL").containsEntry("trade_date", Date.valueOf(corrected))
                .containsEntry("close_price", new BigDecimal("11.5000")).containsEntry("revision", 2);
        verify(outboxPort).save(any());
    }

    @Test
    void an_empty_recheck_keeps_stored_final_prices() {
        service.syncPrices(END, END);
        aapl = baseDate -> List.of();

        assertThatThrownBy(() -> service.syncPrices(END, END))
                .isInstanceOf(IllegalStateException.class).hasMessageEndingWith("for AAPL");

        assertThat(count("SELECT count(*) FROM stock_price_daily WHERE data_status = 'FINAL' AND revision = 1"))
                .isEqualTo(30 * 5);
    }

    @Test
    void registered_us_stocks_stay_out_of_domestic_reads() {
        service.syncPrices(END, END);
        Long appleId = stockRepository.findByTickerAndMarketCode("AAPL", "NASDAQ").orElseThrow().getId();

        assertThat(stockRepository.searchByCondition("AAPL", null, null, null, null, PageRequest.of(0, 20))).isEmpty();
        assertThat(stockRepository.findNewListings(LocalDate.of(2000, 1, 1))).isEmpty();
        assertThat(stockAdapter.existsByTicker("AAPL")).isFalse();
        assertThat(stockPriceReadAdapter.latestFinalDate("KRX", END)).isEmpty();
        assertThat(sectorLeadingStockAdapter.seriesIdsForStock(appleId)).isEmpty();
        assertThat(count("SELECT count(*) FROM stock_investor_trade_daily")).isZero();
    }

    private Integer count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    private static List<KisOverseasStockDailyPrice> page(LocalDate baseDate, LocalDate corrected) {
        return SESSIONS.reversed().stream().filter(date -> !date.isAfter(baseDate)).limit(100)
                .map(date -> new KisOverseasStockDailyPrice(date, new BigDecimal("10"), new BigDecimal("12"),
                        new BigDecimal("9"), new BigDecimal(date.equals(corrected) ? "11.5" : "11"), 100L))
                .toList();
    }
}
